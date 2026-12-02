package com.pim.app.notes

import android.content.Context
import com.pim.app.nativework.quicknotes.isLegacyQuickNoteHtml
import com.pim.core.contract.QuickNoteDetailDto
import com.pim.core.network.BoundUploadSession
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

data class NotesState(
    val loaded: Boolean = false,
    val binding: BoundUploadSession? = null,
    val ownerName: String = "",
    val unattributedLegacyCount: Int = 0,
    val entries: List<NoteEntry> = emptyList(),
    val documents: Map<String, NoteDocument> = emptyMap(),
    val savedRevisions: Map<String, Long> = emptyMap(),
    val editHistory: Map<String, NoteHistoryAvailability> = emptyMap(),
    val historyUnavailable: Map<String, NoteHistoryUnavailableReason> = emptyMap(),
    val importQuarantine: NoteImportQuarantineSummary = NoteImportQuarantineSummary(),
    val errors: Set<String> = emptySet(),
    val saveProblems: Map<String, String> = emptyMap(),
    val loadFailed: Boolean = false
)

data class NoteHistoryAvailability(
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val undoDepth: Int = 0,
    val redoDepth: Int = 0,
)

enum class NoteHistoryUnavailableReason {
    SnapshotTooLarge,
    DamagedJournal,
}

@Singleton
class NoteRepository @Inject constructor(@ApplicationContext context: Context) {
    private val notesRoot = File(context.noBackupFilesDir, "notes")
    private val store = NoteFileStore(notesRoot)
    private val uploadStore = NoteUploadStore.at(context.noBackupFilesDir)
    private val editHistory = NoteEditHistoryStore(File(notesRoot, ".edit-history"))
    private val migrationLinks = LegacyQuickNoteMigrationStore(File(context.noBackupFilesDir, "legacy-quicknote-migrations"))
    private val histories = mutableMapOf<String, NoteEditHistory>()
    private val mutableState = MutableStateFlow(NotesState())
    val state = mutableState.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = Channel<String>(Channel.UNLIMITED)
    private val initialization = Mutex()
    private val writes = Mutex()
    private var activeBinding: BoundUploadSession? = null
    private var activeOwnerName: String = ""
    private var identityEpoch = 0L
    private val detachedSaves = mutableMapOf<String, PendingNoteWrite>()
    private val detachedSaveProblems = mutableMapOf<String, String>()
    /** Deterministic JVM failure seam for note file writes; production leaves it null. */
    internal var saveFault: ((String) -> Unit)? = null
    /** Deterministic JVM failure seam for the fail-closed load path; production leaves it null. */
    internal var scopedLoadFault: (() -> Unit)? = null
    /** Deterministic interleaving seams for identity, reload and disk-read tests. */
    internal var identityCaptureGate: (suspend () -> Unit)? = null
    internal var reloadCaptureGate: (suspend () -> Unit)? = null
    internal var diskReadGate: (suspend () -> Unit)? = null

    private data class PendingNoteWrite(
        val binding: BoundUploadSession?,
        val ownerName: String,
        val document: NoteDocument,
    )

    init {
        // Saving belongs to the application, not the lifetime of an editor Activity.
        scope.launch {
            for (id in pending) {
                val detached = synchronized(this@NoteRepository) { detachedSaves[id] }
                if (detached != null) {
                    // The identity was cleared before this edit was checkpointed.
                    // Persist the captured original without attaching it to the new view.
                    // Keep the snapshot on failure so a later reload or explicit retry can
                    // settle it; never surface it to another identity.
                    try {
                        writes.withLock {
                            val current = synchronized(this@NoteRepository) { detachedSaves[id] }
                            if (current?.document?.revision == detached.document.revision) {
                                saveNote(detached.document)
                            }
                        }
                        synchronized(this@NoteRepository) {
                            val current = detachedSaves[id]
                            if (current == null || current.document.revision <= detached.document.revision) {
                                detachedSaves.remove(id)
                                detachedSaveProblems.remove(id)
                                if (activeBinding == detached.binding &&
                                    activeOwnerName == detached.ownerName
                                ) {
                                    val currentNote = state.value.documents[id]
                                    if (currentNote?.revision == detached.document.revision) {
                                        mutableState.value = state.value.copy(
                                            savedRevisions = state.value.savedRevisions +
                                                (id to detached.document.revision),
                                            errors = state.value.errors - id,
                                            saveProblems = state.value.saveProblems - id,
                                        )
                                    }
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        synchronized(this@NoteRepository) {
                            detachedSaveProblems[id] = noteSaveProblemText(error)
                            if (activeBinding == detached.binding &&
                                activeOwnerName == detached.ownerName
                            ) {
                                mutableState.value = state.value.copy(
                                    errors = state.value.errors + id,
                                    saveProblems = state.value.saveProblems +
                                        (id to noteSaveProblemText(error)),
                                )
                            }
                        }
                    }
                    continue
                }
                if (!synchronized(this@NoteRepository) { state.value.documents.containsKey(id) }) {
                    // A queued save for an identity that has already been cleared; the
                    // original was either saved before the rebind or captured above.
                    continue
                }
                try {
                    checkpoint(id)
                } catch (error: Exception) {
                    synchronized(this@NoteRepository) {
                        if (state.value.documents.containsKey(id)) {
                            mutableState.value = state.value.copy(
                                errors = state.value.errors + id,
                                saveProblems = state.value.saveProblems + (id to noteSaveProblemText(error)),
                            )
                        }
                    }
                }
            }
        }
    }

    fun useIdentity(binding: BoundUploadSession?, ownerName: String = "") {
        bindIdentity(binding, ownerName)
    }

    private fun bindIdentity(binding: BoundUploadSession?, ownerName: String): Long = synchronized(this) {
        if (binding == activeBinding && ownerName == activeOwnerName) {
            return@synchronized identityEpoch
        }
        captureUnsavedLocked()
        activeBinding = binding
        activeOwnerName = ownerName
        identityEpoch += 1
        histories.clear()
        // A rebind starts by hiding the previous identity's whole view. The new
        // binding is not readable until loadScopedLocked publishes its own snapshot.
        mutableState.value = NotesState(
            loaded = false,
            binding = binding,
            ownerName = ownerName,
        )
        identityEpoch
    }

    private fun captureUnsavedLocked() {
        // Edits are published to memory immediately but checkpointed by the background
        // saver. Capture them with their original owner+server before the projection is
        // cleared so an account switch cannot discard the previous identity's originals.
        state.value.documents.forEach { (id, document) ->
            if (state.value.savedRevisions[id] == document.revision) return@forEach
            val existing = detachedSaves[id]
            if (existing == null || existing.document.revision <= document.revision) {
                detachedSaves[id] = PendingNoteWrite(activeBinding, activeOwnerName, document)
            }
        }
        detachedSaves.keys.forEach { pending.trySend(it) }
    }

    private suspend fun settleDetachedSaves(binding: BoundUploadSession?) {
        val candidates = synchronized(this) {
            detachedSaves.filterValues { it.binding == binding }
        }
        candidates.forEach { (id, pending) ->
            try {
                writes.withLock {
                    val current = synchronized(this@NoteRepository) { detachedSaves[id] }
                    if (current?.document?.revision == pending.document.revision) {
                        saveNote(pending.document)
                    }
                }
                synchronized(this) {
                    val current = detachedSaves[id]
                    if (current == null || current.document.revision <= pending.document.revision) {
                        detachedSaves.remove(id)
                        detachedSaveProblems.remove(id)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                synchronized(this) {
                    detachedSaveProblems[id] = noteSaveProblemText(error)
                }
            }
        }
    }

    suspend fun initialize(
        binding: BoundUploadSession? = activeBinding,
        ownerName: String = activeOwnerName,
    ) = withContext(Dispatchers.IO) {
        identityCaptureGate?.invoke()
        val epoch = bindIdentity(binding, ownerName)
        initialization.withLock {
            if (state.value.loaded && activeBinding == binding && activeOwnerName == ownerName) {
                return@withLock
            }
            loadScopedLocked(binding, ownerName, epoch)
        }
    }

    suspend fun reload(
        binding: BoundUploadSession? = activeBinding,
        ownerName: String = activeOwnerName,
    ) = withContext(Dispatchers.IO) {
        identityCaptureGate?.invoke()
        val epoch = synchronized(this@NoteRepository) {
            captureUnsavedLocked()
            bindIdentity(binding, ownerName)
        }
        reloadCaptureGate?.invoke()
        initialization.withLock { loadScopedLocked(binding, ownerName, epoch) }
    }

    private suspend fun loadScopedLocked(binding: BoundUploadSession?, ownerName: String, epoch: Long) {
        synchronized(this) {
            if (identityEpoch != epoch) return
            activeBinding = binding
            activeOwnerName = ownerName
            histories.clear()
            // Fail closed: never keep the previous account/server entries visible
            // while the new binding is being read, and never attach an old snapshot
            // to a new binding if the read fails.
            mutableState.value = NotesState(
                loaded = false,
                binding = binding,
                ownerName = ownerName,
            )
        }
        try {
            scopedLoadFault?.invoke()
            settleDetachedSaves(binding)
            runCatching { store.recoverAbandonedImports() }
            val importQuarantine = runCatching { store.importQuarantineSummary() }
                .getOrDefault(NoteImportQuarantineSummary())
            val allIds = store.ids()
            val ownerStates = allIds.associateWith { store.ownerState(it) }.toMutableMap()
            val unattributed = migrateKnownOwners(allIds, ownerStates)
            // Before the first login there is no identity to compare against. Keep the
            // legacy local-only view for that mode: notes created there have no owner
            // sidecar, and notes already attributed to an account stay hidden.
            val visibleIds = if (binding == null) {
                allIds.filter { ownerStates[it] is NoteOwnerState.Absent }.toSet()
            } else {
                ownerStates.filterValues { state ->
                    state is NoteOwnerState.Present && state.owner.binding() == binding
                }.keys
            }
            val entriesById = store.entries(visibleIds).associateBy { it.id }.toMutableMap()
            val documentsById = entriesById.values.filterNot { it.damaged }.mapNotNull { entry ->
                runCatching { entry.id to store.read(entry.id) }.getOrNull()
            }.toMap().toMutableMap()
            diskReadGate?.invoke()
            val savedRevisions = documentsById.mapValues { it.value.revision }.toMutableMap()
            val pendingForBinding = synchronized(this) {
                detachedSaves.filterValues { it.binding == binding }
            }
            pendingForBinding.forEach { (id, pending) ->
                val disk = documentsById[id]
                if (disk != null && disk.revision > pending.document.revision) {
                    synchronized(this) {
                        detachedSaves.remove(id)
                        detachedSaveProblems.remove(id)
                    }
                    return@forEach
                }
                if (disk != null &&
                    disk.revision == pending.document.revision &&
                    disk.source == pending.document.source
                ) {
                    synchronized(this) {
                        detachedSaves.remove(id)
                        detachedSaveProblems.remove(id)
                    }
                    return@forEach
                }
                if (disk == null && id !in visibleIds) return@forEach
                // Never publish the on-disk old revision while a newer unsaved
                // snapshot exists for this identity.
                documentsById[id] = pending.document
                entriesById[id] = NoteEntry(
                    pending.document.id,
                    pending.document.title,
                    entriesById[id]?.damaged ?: false,
                )
            }
            val restoredHistories = mutableMapOf<String, NoteEditHistory>()
            val unavailableHistories = mutableMapOf<String, NoteHistoryUnavailableReason>()
            documentsById.forEach { (id, document) ->
                if (!NoteEditHistory.canStore(document)) {
                    unavailableHistories[id] = NoteHistoryUnavailableReason.SnapshotTooLarge
                } else if (!editHistory.exists(id)) {
                    restoredHistories[id] = NoteEditHistory.initial(document)
                } else {
                    val result = runCatching { editHistory.read(id)?.reconcile(document) }
                    val restored = result.getOrNull()
                    if (restored == null || restored.noteId != id) {
                        unavailableHistories[id] = NoteHistoryUnavailableReason.DamagedJournal
                    } else {
                        restoredHistories[id] = restored
                    }
                }
            }
            val problems = synchronized(this) {
                detachedSaveProblems.filterKeys { it in pendingForBinding.keys }
            }
            synchronized(this) {
                if (identityEpoch != epoch) return
                histories.clear()
                histories.putAll(restoredHistories)
                mutableState.value = NotesState(
                    loaded = true,
                    binding = binding,
                    ownerName = ownerName,
                    errors = problems.keys,
                    saveProblems = problems,
                    unattributedLegacyCount = if (binding == null) 0 else unattributed,
                    entries = entriesById.values.toList(),
                    documents = documentsById,
                    savedRevisions = savedRevisions,
                    editHistory = documentsById.mapValues { (id, _) ->
                        histories[id]?.availability() ?: NoteHistoryAvailability()
                    },
                    historyUnavailable = unavailableHistories,
                    importQuarantine = importQuarantine,
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            synchronized(this) {
                if (identityEpoch != epoch) return
                histories.clear()
                mutableState.value = NotesState(
                    loaded = true,
                    binding = binding,
                    ownerName = ownerName,
                    loadFailed = true,
                )
            }
        }
    }

    /**
     * Existing installs predate owner sidecars. Upload jobs already carry a stable
     * server/account binding, so a note referenced by jobs from exactly one binding can
     * be migrated without guessing. Conflicting or absent evidence leaves the note
     * untouched and out of every account's list.
     */
    private fun migrateKnownOwners(
        allIds: List<String>,
        ownerStates: MutableMap<String, NoteOwnerState>,
    ): Int {
        val jobs = runCatching { uploadStore.jobs() }.getOrDefault(emptyList())
        var unattributed = 0
        allIds.forEach { noteId ->
            when (ownerStates[noteId]) {
                is NoteOwnerState.Present -> return@forEach
                // A present but unreadable/invalid sidecar is evidence of ownership,
                // not an invitation to guess it back from the upload queue.
                NoteOwnerState.Damaged -> return@forEach
                NoteOwnerState.Absent, null -> {
                    val owners = jobs.filter { it.noteId == noteId }
                        .map { job -> NoteOwner(job.serverIdentity, job.ownerId, job.ownerName) }
                        .distinctBy { it.binding() }
                    if (owners.size == 1) {
                        val owner = owners.single().also(NoteOwner::validate)
                        runCatching { store.writeOwner(noteId, owner) }
                            .onSuccess { ownerStates[noteId] = NoteOwnerState.Present(owner) }
                    }
                    if (ownerStates[noteId] is NoteOwnerState.Absent) unattributed++
                }
            }
        }
        return unattributed
    }

    @Synchronized fun create(): String {
        check(state.value.loaded) { "Local notes are still loading" }
        val binding = activeBinding
        val note = NoteDocument.create()
        saveNote(note)
        // Logged-out/direct-editor mode keeps the pre-L09 device-local draft. It carries
        // no guessed account; a later login will not claim it.
        binding?.let { store.writeOwner(note.id, NoteOwner.of(it, activeOwnerName)) }
        publish(note)
        return note.id
    }

    @Synchronized fun update(id: String, transform: (NoteDocument) -> NoteDocument) {
        val old = checkNotNull(state.value.documents[id]) { "Document is not loaded; refusing an untracked edit" }
        val transformed = transform(old)
        if (transformed.source == old.source) return
        val next = transformed.nextRevision()
        next.validate()
        publish(next)
    }

    fun retry(id: String) { pending.trySend(id) }
    fun photoFile(noteId: String, assetId: String): File {
        check(state.value.documents.containsKey(noteId)) { "Note is not available to the current account and server" }
        return store.photoFile(noteId, assetId)
    }
    fun saveInsertion(anchor: NoteInsertion) = store.saveInsertion(anchor)
    fun readInsertion(token: String) = store.readInsertion(token)
    fun removeInsertion(token: String) = store.removeInsertion(token)

    suspend fun checkpoint(id: String): NoteDocument = withContext(Dispatchers.IO) {
        writes.withLock {
            // Capture the note and its journal under the same repository lock. A history
            // snapshot can then never be paired with a different note revision.
            val (note, history) = synchronized(this@NoteRepository) {
                val note = checkNotNull(state.value.documents[id])
                val history = histories[id]?.takeIf {
                    it.matches(note) && NoteEditHistory.canStore(note)
                }
                note to history
            }
            if (state.value.savedRevisions[id] != note.revision) saveNote(note)
            val preserveDamagedJournal = state.value.historyUnavailable[id] ==
                NoteHistoryUnavailableReason.DamagedJournal
            if (history != null) editHistory.save(history)
            else if (!preserveDamagedJournal) editHistory.delete(id)
            synchronized(this@NoteRepository) {
                val current = state.value
                val currentNote = current.documents[id]
                val stillCurrent = currentNote?.revision == note.revision
                val currentHistory = histories[id]?.takeIf {
                    currentNote?.let(it::matches) == true
                }?.availability()
                mutableState.value = current.copy(
                    savedRevisions = if (stillCurrent) {
                        current.savedRevisions + (id to note.revision)
                    } else {
                        current.savedRevisions
                    },
                    editHistory = if (currentNote != null) {
                        current.editHistory + (id to (currentHistory ?: NoteHistoryAvailability()))
                    } else {
                        current.editHistory - id
                    },
                    errors = current.errors - id,
                    saveProblems = current.saveProblems - id,
                )
                val pending = detachedSaves[id]
                if (pending?.document?.revision == note.revision) {
                    detachedSaves.remove(id)
                    detachedSaveProblems.remove(id)
                }
            }
            note
        }
    }

    suspend fun insertPhoto(id: String, anchor: NoteInsertion, open: () -> InputStream) = withContext(Dispatchers.IO) {
        // A camera result can arrive immediately after process recreation, before the initial load.
        initialize()
        check(state.value.loaded && state.value.documents.containsKey(id)) { "Target document is unavailable" }
        val block = open().use { store.importPhoto(id, it) }
        update(id) { it.insert(anchor, block) }
    }

    suspend fun exportDocument(note: NoteDocument, open: () -> OutputStream) = withContext(Dispatchers.IO) {
        check(state.value.documents.containsKey(note.id)) {
            "Note is not available to the current account and server"
        }
        open().use { store.exportDocument(note, it) }
    }

    suspend fun importDocument(open: () -> InputStream): NoteDocument = withContext(Dispatchers.IO) {
        initialize()
        val binding = activeBinding
        try {
            val imported = open().use(store::importDocument)
            binding?.let { store.writeOwner(imported.id, NoteOwner.of(it, activeOwnerName)) }
            writes.withLock {
                synchronized(this@NoteRepository) {
                    NoteEditHistory.initialOrNull(imported)?.let { histories[imported.id] = it }
                        ?: histories.remove(imported.id)
                    publish(imported, recordHistory = false)
                }
                imported
            }
        } finally {
            val importQuarantine = store.importQuarantineSummary()
            synchronized(this@NoteRepository) {
                mutableState.value = state.value.copy(importQuarantine = importQuarantine)
            }
        }
    }

    suspend fun importLegacyQuickNote(
        identity: LegacyQuickNoteMigrationIdentity,
        detail: QuickNoteDetailDto,
        mappings: LegacyQuickNoteMigrationLinks = migrationLinks,
        checkActive: () -> Unit = {},
    ): NoteDocument = withContext(Dispatchers.IO) {
        initialize()
        require(detail.id == identity.legacyNoteId) { "Legacy quick-note identity changed" }
        validateMigrationSize(detail)
        writes.withLock {
            val link = mappings.find(identity)
            if (link != null) {
                require(link.noteId == identity.noteId)
                val existing = state.value.documents[link.noteId] ?: store.read(link.noteId)
                require(existing.hasLegacySource(identity)) { "Mapped native note is unavailable; source record was not changed" }
                return@withLock existing
            }

            val importedAt = System.currentTimeMillis()
            val candidate = createLegacyQuickNoteDocument(identity, detail, importedAt)
            val existing = state.value.documents[identity.noteId] ?: store.readForCreate(identity.noteId)
            val document = if (existing == null) candidate else {
                require(existing.hasLegacySource(identity, detail)) {
                    "A local note already occupies the stable migration identity; no source record was changed"
                }
                existing
            }

            // The note is written first. If the link write fails, a retry recognizes the same
            // deterministic note and completes the mapping without changing the remote source.
            checkActive()
            if (existing == null) {
                saveNote(document)
                store.writeOwner(document.id, NoteOwner.of(identity.binding, activeOwnerName))
            } else when (store.ownerState(document.id)) {
                NoteOwnerState.Absent -> store.writeOwner(
                    document.id,
                    NoteOwner.of(identity.binding, activeOwnerName),
                )
                NoteOwnerState.Damaged -> error("本机笔记归属信息已损坏，未覆盖原 sidecar")
                is NoteOwnerState.Present -> Unit
            }
            checkActive()
            mappings.put(
                LegacyQuickNoteMigrationLink(
                    serverIdentity = identity.binding.serverIdentity,
                    ownerId = identity.binding.ownerId,
                    legacyNoteId = identity.legacyNoteId,
                    noteId = identity.noteId,
                    createdAtMillis = importedAt,
                )
            )
            synchronized(this@NoteRepository) {
                if (activeBinding == identity.binding && state.value.documents[document.id] == null) {
                    NoteEditHistory.initialOrNull(document)?.let { histories[document.id] = it }
                    publish(document, recordHistory = false)
                }
            }
            document
        }
    }

    @Synchronized fun undo(id: String): Boolean = moveHistory(id, forward = false)
    @Synchronized fun redo(id: String): Boolean = moveHistory(id, forward = true)

    private fun moveHistory(id: String, forward: Boolean): Boolean {
        val current = state.value.documents[id] ?: return false
        val history = histories[id]?.takeIf { it.matches(current) }
            ?: NoteEditHistory.initialOrNull(current)?.also { histories[id] = it }
            ?: return false
        val target = if (forward) history.cursor + 1 else history.cursor - 1
        if (target !in history.snapshots.indices) return false
        val next = current.withHistoryContent(history.movedTo(target).current())
        val nextHistory = history.movedTo(target, next.revision)
        histories[id] = nextHistory
        publish(next, recordHistory = false)
        return true
    }

    private fun publish(note: NoteDocument) {
        publish(note, recordHistory = true)
    }

    private fun saveNote(note: NoteDocument) {
        saveFault?.invoke(note.id)
        store.save(note)
    }

    @Synchronized
    private fun publish(note: NoteDocument, recordHistory: Boolean) {
        val old = state.value
        if (recordHistory) {
            val previous = old.documents[note.id]
            if (previous != null) {
                if (!NoteEditHistory.canStore(note)) {
                    histories.remove(note.id)
                } else if (!NoteEditHistory.canStore(previous)) {
                    // A note that comes back below the budget starts a fresh history at this
                    // revision; recreating the oversized previous snapshot would defeat the cap.
                    histories[note.id] = NoteEditHistory.initial(note)
                } else {
                    val history = histories[note.id]?.takeIf { it.matches(previous) }
                        ?: NoteEditHistory.initial(previous)
                    val key = previous.historyEditKey(note)
                    if (key.isNotEmpty()) histories[note.id] = history.record(note, key, System.currentTimeMillis())
                }
            } else {
                NoteEditHistory.initialOrNull(note)?.let { histories[note.id] = it }
            }
        }
        val entries = listOf(NoteEntry(note.id, note.title)) + old.entries.filterNot { it.id == note.id }
        val availability = histories[note.id]?.takeIf { it.matches(note) }?.availability()
        val unavailable = when {
            availability != null -> old.historyUnavailable - note.id
            !NoteEditHistory.canStore(note) -> old.historyUnavailable +
                (note.id to NoteHistoryUnavailableReason.SnapshotTooLarge)
            else -> old.historyUnavailable
        }
        mutableState.value = old.copy(
            entries = entries,
            documents = old.documents + (note.id to note),
            editHistory = old.editHistory + (note.id to (availability ?: NoteHistoryAvailability())),
            historyUnavailable = unavailable,
            errors = old.errors - note.id,
            saveProblems = old.saveProblems - note.id,
        )
        pending.trySend(note.id)
    }

    private fun NoteEditHistory.availability() = NoteHistoryAvailability(
        canUndo = canUndo,
        canRedo = canRedo,
        undoDepth = cursor,
        redoDepth = snapshots.lastIndex - cursor,
    )

    private fun createLegacyQuickNoteDocument(
        identity: LegacyQuickNoteMigrationIdentity,
        detail: QuickNoteDetailDto,
        importedAtMillis: Long,
    ): NoteDocument {
        val editableCopy = if (detail.isLegacyQuickNoteHtml()) "" else detail.contentMarkdown
        val blank = NoteDocument.create()
        val document = blank.copy(source = JsonObject(blank.source + mapOf(
            "id" to JsonPrimitive(identity.noteId),
            "title" to JsonPrimitive("旧快速记录 · ${detail.id.take(8)}"),
            "createdAtMillis" to JsonPrimitive(importedAtMillis),
            "blocks" to JsonArray(listOf(
                LegacyQuickNoteSource(identity, detail, importedAtMillis).block(),
                markdownBlock(editableCopy),
            )),
        )))
        require(document.source.toString().toByteArray(Charsets.UTF_8).size <= NoteEditHistory.MAX_SNAPSHOT_BYTES) {
            "旧记录过大，无法安全创建有界本机副本；旧记录保留且未更改。"
        }
        return document.also(NoteDocument::validate)
    }

    private fun NoteDocument.hasLegacySource(
        identity: LegacyQuickNoteMigrationIdentity,
        detail: QuickNoteDetailDto? = null,
    ): Boolean {
        val block = blocks.firstOrNull { it["kind"]?.jsonPrimitive?.content == "legacyQuickNote" } ?: return false
        val importedAt = block["importedAtMillis"]?.jsonPrimitive?.long ?: return false
        val fieldsMatch = block["id"]?.jsonPrimitive?.content == UUIDFromDigest("${identity.stableKey}:source-block") &&
            block["legacyNoteId"]?.jsonPrimitive?.content == identity.legacyNoteId &&
            block["ownerId"]?.jsonPrimitive?.content == identity.binding.ownerId &&
            block["serverIdentity"]?.jsonPrimitive?.content == identity.binding.serverIdentity
        if (!fieldsMatch) return false
        return detail == null || block == LegacyQuickNoteSource(
                identity,
                detail,
                importedAt,
            ).block()
    }
}
