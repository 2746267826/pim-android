package com.pim.app.notes

import android.content.Context
import android.util.Log
import com.pim.app.nativework.quicknotes.isLegacyQuickNoteHtml
import com.pim.core.contract.QuickNoteDetailDto
import com.pim.core.network.BoundUploadSession
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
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
    val loadFailed: Boolean = false,
    /** Why the list's first read failed; null once a read succeeded or before the first attempt. */
    val loadFailure: NoteLibraryLoadFailure? = null,
    /** Why the latest reread of an already displayed list failed; rows above are kept as-is. */
    val refreshFailure: NoteLibraryLoadFailure? = null,
    /** Every actual read failure, retained across successful retries (A10 可追溯). */
    val readFailures: List<NoteLibraryReadFailureRecord> = emptyList(),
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

private const val OWNERSHIP_SAVE_BLOCKED = "本机归属文件不可读或身份不符，原文保留且未写入。"

internal class NoteOwnershipSaveBlockedException : IOException(OWNERSHIP_SAVE_BLOCKED)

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
    private var firstReadFailures = 0
    private var refreshFailures = 0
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
    internal var loadPublishedGate: (suspend () -> Unit)? = null
    internal var checkpointGate: (suspend (NoteDocument) -> Unit)? = null

    private data class PendingNoteWrite(
        val binding: BoundUploadSession?,
        val ownerName: String,
        val document: NoteDocument,
    )

    private data class IdentitySnapshot(
        val binding: BoundUploadSession?,
        val ownerName: String,
        val epoch: Long,
    )

    private data class ScopedLoad(
        val identity: IdentitySnapshot,
        val pending: Map<String, PendingNoteWrite>,
        val scope: NoteLibraryReadScope,
        val previous: NotesState?,
        val readFailures: List<NoteLibraryReadFailureRecord>,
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
                    var blockedProblem: String? = null
                    var savedRevision: Long? = null
                    try {
                        writes.withLock {
                            val current = synchronized(this@NoteRepository) { detachedSaves[id] }
                                ?: return@withLock
                            if (current.document.revision != detached.document.revision) {
                                return@withLock
                            }
                            if (!canPersistDetached(current)) {
                                blockedProblem = OWNERSHIP_SAVE_BLOCKED
                                return@withLock
                            }
                            saveNote(current.document)
                            savedRevision = current.document.revision
                        }
                        synchronized(this@NoteRepository) {
                            val problem = blockedProblem
                            if (problem != null) {
                                detachedSaveProblems[id] = problem
                                if (activeBinding == detached.binding &&
                                    activeOwnerName == detached.ownerName
                                ) {
                                    mutableState.value = state.value.copy(
                                        errors = state.value.errors + id,
                                        saveProblems = state.value.saveProblems + (id to problem),
                                    )
                                }
                                return@synchronized
                            }
                            val revision = savedRevision ?: return@synchronized
                            val current = detachedSaves[id]
                            if (current == null || current.document.revision <= revision) {
                                detachedSaves.remove(id)
                                detachedSaveProblems.remove(id)
                                if (activeBinding == detached.binding &&
                                    activeOwnerName == detached.ownerName
                                ) {
                                    val currentNote = state.value.documents[id]
                                    if (currentNote?.revision == revision) {
                                        mutableState.value = state.value.copy(
                                            savedRevisions = state.value.savedRevisions +
                                                (id to revision),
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

    private fun currentIdentityLocked(): IdentitySnapshot =
        IdentitySnapshot(activeBinding, activeOwnerName, identityEpoch)

    private fun isCurrent(identity: IdentitySnapshot): Boolean = synchronized(this) {
        identityEpoch == identity.epoch &&
            activeBinding == identity.binding &&
            activeOwnerName == identity.ownerName
    }

    private fun canPersistDetached(pending: PendingNoteWrite): Boolean {
        val ownerState = runCatching { store.ownerState(pending.document.id) }
            .getOrDefault(NoteOwnerState.Damaged)
        return when (ownerState) {
            is NoteOwnerState.Present ->
                pending.binding != null && ownerState.owner.binding() == pending.binding
            NoteOwnerState.Absent -> pending.binding == null
            NoteOwnerState.Damaged -> false
        }
    }

    private suspend fun settleDetachedSaves(plan: ScopedLoad) {
        plan.pending.forEach { (id, pending) ->
            var blockedProblem: String? = null
            var savedRevision: Long? = null
            try {
                writes.withLock {
                    val current = synchronized(this@NoteRepository) { detachedSaves[id] }
                        ?: return@withLock
                    if (current.document.revision != pending.document.revision) {
                        return@withLock
                    }
                    // Re-read the sidecar under the same write lock as the note
                    // manifest. A backup/restore fault after visibility was computed
                    // must never let a pending revision overwrite the original.
                    if (!canPersistDetached(current)) {
                        blockedProblem = OWNERSHIP_SAVE_BLOCKED
                        return@withLock
                    }
                    saveNote(current.document)
                    savedRevision = current.document.revision
                }
                synchronized(this) {
                    val problem = blockedProblem
                    if (problem != null) {
                        detachedSaveProblems[id] = problem
                    } else {
                        val revision = savedRevision
                        if (revision != null) {
                            val current = detachedSaves[id]
                            if (current == null || current.document.revision <= revision) {
                                detachedSaves.remove(id)
                                detachedSaveProblems.remove(id)
                            }
                        }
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

    /**
     * Deterministic JVM seam: drive the same settle routine on a caller-owned
     * coroutine while a reload is suspended. Production uses the pending channel.
     */
    internal suspend fun settlePendingSaveNowForTest(id: String) {
        val plan = synchronized(this) {
            val pending = detachedSaves[id] ?: return
            ScopedLoad(
                identity = currentIdentityLocked(),
                pending = mapOf(id to pending),
                scope = NoteLibraryReadScope.Refresh,
                previous = null,
                readFailures = state.value.readFailures,
            )
        }
        settleDetachedSaves(plan)
    }

    /**
     * Capture the newest in-memory revisions and hide the old projection in one
     * synchronized step. The returned pending map is the authoritative snapshot for
     * this reload; a later background save may remove the map entry, but the captured
     * revision still has to be overlaid over an older note.json read.
     */
    private fun prepareLoad(
        identity: IdentitySnapshot,
        scope: NoteLibraryReadScope,
        clearProjection: Boolean,
    ): ScopedLoad? = synchronized(this) {
        if (identityEpoch != identity.epoch) return null
        val previous = state.value
        captureUnsavedLocked()
        val pending = detachedSaves
            .filterValues { it.binding == identity.binding }
            .toMap()
        val sameIdentity = previous.binding == identity.binding &&
            previous.ownerName == identity.ownerName
        val readFailures = if (sameIdentity) previous.readFailures else emptyList()
        if (clearProjection) {
            histories.clear()
            mutableState.value = NotesState(
                loaded = false,
                binding = identity.binding,
                ownerName = identity.ownerName,
                readFailures = readFailures,
            )
        }
        ScopedLoad(
            identity = identity,
            pending = pending,
            scope = scope,
            previous = previous.takeIf { scope == NoteLibraryReadScope.Refresh },
            readFailures = readFailures,
        )
    }

    suspend fun initialize() = withContext(Dispatchers.IO) {
        identityCaptureGate?.invoke()
        initialization.withLock {
            val identity = synchronized(this@NoteRepository) { currentIdentityLocked() }
            if (state.value.loaded &&
                state.value.binding == identity.binding &&
                state.value.ownerName == identity.ownerName
            ) {
                return@withLock
            }
            val plan = prepareLoad(
                identity,
                NoteLibraryReadScope.FirstRead,
                clearProjection = true,
            ) ?: return@withLock
            loadScopedLocked(plan)
        }
    }

    suspend fun reload() = withContext(Dispatchers.IO) {
        identityCaptureGate?.invoke()
        val identity = synchronized(this@NoteRepository) { currentIdentityLocked() }
        reloadCaptureGate?.invoke()
        initialization.withLock {
            if (!isCurrent(identity)) return@withLock
            val sameIdentity = state.value.loaded &&
                state.value.binding == identity.binding &&
                state.value.ownerName == identity.ownerName
            val plan = prepareLoad(
                identity,
                if (sameIdentity) NoteLibraryReadScope.Refresh else NoteLibraryReadScope.FirstRead,
                clearProjection = !sameIdentity,
            ) ?: return@withLock
            loadScopedLocked(plan)
        }
    }

    /**
     * In-place retry for whichever list read failed last. Both scopes keep the same note ids:
     * [initialize] reuses the loaded-empty false state and [reload] replaces rows keyed by id,
     * so a retry cannot duplicate or skip a row. Failures stay recorded in [NotesState.readFailures].
     */
    suspend fun retryLoad() {
        withContext(Dispatchers.IO) {
            when {
                state.value.loadFailure != null -> initialize()
                state.value.refreshFailure != null -> try {
                    reload()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // reload() already recorded the refresh failure in state.
                }
                // Nothing is displayed yet (e.g. the process just started and no read succeeded):
                // attempting the first read is the only useful action, and it is the same
                // production entry the ViewModel uses at launch. A failed attempt records a
                // FirstRead failure.
                !state.value.loaded -> initialize()
                else -> Unit
            }
        }
    }

    private fun recordReadFailure(scope: NoteLibraryReadScope, error: Exception): NoteLibraryReadFailureRecord {
        val attempt = when (scope) {
            NoteLibraryReadScope.FirstRead -> ++firstReadFailures
            NoteLibraryReadScope.Refresh -> ++refreshFailures
            NoteLibraryReadScope.Note -> 1
        }
        val record = NoteLibraryReadFailureRecord(
            scope = scope,
            reason = noteLibraryReadFailureText(error),
            attempt = attempt,
        )
        Log.w(
            READ_FAILURE_LOG_TAG,
            "note-read-failure scope=${record.scope} reason=${record.reason} attempt=${record.attempt} noteId=${record.noteId.orEmpty()}",
        )
        mutableState.value = state.value.copy(readFailures = state.value.readFailures + record)
        return record
    }

    /**
     * Re-reads exactly one damaged row. The row keeps its position and stable id: success replaces
     * it with the decoded note, failure keeps it as a readable error row with the new reason.
     */
    suspend fun retryReadNote(id: String) = withContext(Dispatchers.IO) {
        synchronized(this@NoteRepository) {
            val current = state.value
            if (current.entries.none { it.id == id }) return@synchronized
            val result = runCatching { store.read(id) }
            val document = result.getOrNull()
            if (document == null) {
                val reason = noteRowReadProblemText(result.exceptionOrNull())
                val failed = NoteLibraryReadFailureRecord(
                    scope = NoteLibraryReadScope.Note,
                    reason = reason,
                    attempt = 1,
                    noteId = id,
                )
                Log.w(
                    READ_FAILURE_LOG_TAG,
                    "note-read-failure scope=${failed.scope} reason=${failed.reason} attempt=${failed.attempt} noteId=${failed.noteId.orEmpty()}",
                )
                mutableState.value = current.copy(
                    entries = dedupeNoteEntries(replaceNoteEntry(
                        current.entries,
                        NoteEntry(id, "无法读取的记录（原材料保留）", damaged = true, readProblem = reason),
                    )),
                    readFailures = current.readFailures + failed,
                )
                return@synchronized
            }
            val history = runCatching {
                if (!NoteEditHistory.canStore(document)) null
                else editHistory.read(id)?.reconcile(document) ?: NoteEditHistory.initial(document)
            }.getOrNull()
            if (history != null) histories[id] = history else histories.remove(id)
            mutableState.value = current.copy(
                entries = dedupeNoteEntries(replaceNoteEntry(
                    current.entries,
                    NoteEntry(document.id, document.title),
                )),
                documents = current.documents + (id to document),
                savedRevisions = current.savedRevisions + (id to document.revision),
                editHistory = current.editHistory + (id to (histories[id]?.availability() ?: NoteHistoryAvailability())),
                historyUnavailable = if (history != null) {
                    current.historyUnavailable - id
                } else {
                    current.historyUnavailable + (id to NoteHistoryUnavailableReason.SnapshotTooLarge)
                },
            )
        }
    }

    /**
     * Explicit identity wrappers are used by repository-level tests and callers that
     * already know the target. Production list/search paths use the no-argument forms
     * so they can never carry a stale binding across an IO suspension.
     */
    suspend fun initialize(binding: BoundUploadSession?, ownerName: String) {
        useIdentity(binding, ownerName)
        initialize()
    }

    suspend fun initialize(binding: BoundUploadSession?) = initialize(binding, "")

    suspend fun reload(binding: BoundUploadSession?, ownerName: String) {
        useIdentity(binding, ownerName)
        reload()
    }

    suspend fun reload(binding: BoundUploadSession?) = reload(binding, "")

    private suspend fun loadScopedLocked(plan: ScopedLoad) {
        val identity = plan.identity
        val binding = identity.binding
        if (!isCurrent(identity)) return
        try {
            scopedLoadFault?.invoke()
            runCatching { store.recoverAbandonedImports() }
            val importQuarantine = runCatching { store.importQuarantineSummary() }
                .getOrDefault(NoteImportQuarantineSummary())
            val allIds = store.ids()
            val ownerStates = allIds.associateWith { store.ownerState(it) }.toMutableMap()
            val unattributed = migrateKnownOwners(allIds, ownerStates)
            // Ownership is decided before any pending write can touch note.json.
            // A damaged or mismatched sidecar must leave the material untouched.
            val visibleIds = if (binding == null) {
                allIds.filter { ownerStates[it] is NoteOwnerState.Absent }.toSet()
            } else {
                ownerStates.filterValues { state ->
                    state is NoteOwnerState.Present && state.owner.binding() == binding
                }.keys
            }
            settleDetachedSaves(plan)
            val entriesById = store.entries(visibleIds).associateBy { it.id }.toMutableMap()
            val documentsById = entriesById.values.filterNot { it.damaged }.mapNotNull { entry ->
                runCatching { entry.id to store.read(entry.id) }.getOrNull()
            }.toMap().toMutableMap()
            diskReadGate?.invoke()
            val savedRevisions = documentsById.mapValues { it.value.revision }.toMutableMap()
            plan.pending.forEach { (id, pending) ->
                if (id !in visibleIds) return@forEach
                // Visibility was computed before the settlement above. Re-check the
                // sidecar before republishing a captured revision so a damaged or
                // mismatched owner hides the note instead of surfacing its body.
                if (!canPersistDetached(pending)) {
                    entriesById.remove(id)
                    documentsById.remove(id)
                    savedRevisions.remove(id)
                    synchronized(this) {
                        detachedSaveProblems[id] = OWNERSHIP_SAVE_BLOCKED
                    }
                    return@forEach
                }
                val disk = documentsById[id]
                if (disk != null && disk.revision > pending.document.revision) {
                    synchronized(this) {
                        if (detachedSaves[id]?.document?.revision == pending.document.revision) {
                            detachedSaves.remove(id)
                            detachedSaveProblems.remove(id)
                        }
                    }
                    return@forEach
                }
                if (disk != null &&
                    disk.revision == pending.document.revision &&
                    disk.source == pending.document.source
                ) {
                    synchronized(this) {
                        if (detachedSaves[id]?.document?.revision == pending.document.revision) {
                            detachedSaves.remove(id)
                            detachedSaveProblems.remove(id)
                        }
                    }
                    return@forEach
                }
                // A captured pending revision is used even if the background saver
                // removed the live map entry between the disk read and this merge.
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
                detachedSaveProblems.filterKeys { it in plan.pending.keys }
            }
            synchronized(this) {
                if (!isCurrent(identity)) return
                histories.clear()
                histories.putAll(restoredHistories)
                firstReadFailures = 0
                refreshFailures = 0
                mutableState.value = NotesState(
                    loaded = true,
                    binding = binding,
                    ownerName = identity.ownerName,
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
                    readFailures = plan.readFailures,
                )
            }
            loadPublishedGate?.invoke()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            synchronized(this) {
                if (!isCurrent(identity)) return
                if (plan.scope == NoteLibraryReadScope.Refresh) {
                    val record = recordReadFailure(NoteLibraryReadScope.Refresh, error)
                    mutableState.value = state.value.copy(
                        refreshFailure = NoteLibraryLoadFailure(
                            scope = NoteLibraryReadScope.Refresh,
                            reason = record.reason,
                            attempt = record.attempt,
                        ),
                    )
                    throw error
                }
                val record = recordReadFailure(NoteLibraryReadScope.FirstRead, error)
                histories.clear()
                mutableState.value = NotesState(
                    loaded = false,
                    binding = binding,
                    ownerName = identity.ownerName,
                    loadFailed = true,
                    loadFailure = NoteLibraryLoadFailure(
                        scope = NoteLibraryReadScope.FirstRead,
                        reason = record.reason,
                        attempt = record.attempt,
                    ),
                    readFailures = state.value.readFailures,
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

    /**
     * Test seam: forgets only the in-memory snapshot, as a fresh process would. Disk reads stay
     * real, so an acceptance test can drive a genuine first-read failure after other tests have
     * already loaded the shared Hilt singleton. Production code never calls this.
     */
    internal fun resetInMemoryStateForTest() {
        synchronized(this@NoteRepository) {
            histories.clear()
            firstReadFailures = 0
            refreshFailures = 0
            mutableState.value = NotesState()
        }
    }

    companion object {
        internal const val READ_FAILURE_LOG_TAG = "PimNoteRead"
    }

    @Synchronized fun create(): String {
        check(state.value.loaded) { "Local notes are still loading" }
        val binding = activeBinding
        // 创建与首次编辑取同一个时刻，避免“最后编辑”早于“创建”的倒置。
        val created = NoteDocument.create()
        val note = created.withLastEditedAt(created.createdAtMillis ?: System.currentTimeMillis())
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
        // 普通编辑保持旧语义：内容没变的 no-op 不产生修订，也不推进编辑时钟。
        if (transformed.source == old.source) return
        // 内容变更按本次用户保存时刻推进“最后编辑”；后台组包、prepare、上传和处理不经过这里。
        commit(transformed.withLastEditedAt(System.currentTimeMillis()))
    }

    /**
     * 材料保存附带的记账写入（如整篇结束标记）。只有本次确实首次纳入了新材料时才由
     * [advanceEditClock] 推进“最后编辑”；空组包、同版再组包和补传保持原值。
     */
    @Synchronized fun updateMaterialSave(
        id: String,
        advanceEditClock: Boolean,
        transform: (NoteDocument) -> NoteDocument,
    ) {
        val old = checkNotNull(state.value.documents[id]) { "Document is not loaded; refusing an untracked edit" }
        val transformed = transform(old)
        val contentChanged = transformed.source != old.source
        if (!contentChanged && !advanceEditClock) return
        // 首次纳入新材料时即使正文（source）没变也要推进编辑时钟；其余情况只记账内容。
        commit(if (advanceEditClock) transformed.withLastEditedAt(System.currentTimeMillis()) else transformed)
    }

    /**
     * 材料保存的持久记账入口：新的录音会话身份与本次保存时钟一起写进当前文档，随后由
     * [checkpoint] 一次性原子落盘。没有新会话时只执行 [transform]（例如写 endedAtMillis），
     * 不推进“最后编辑”。返回是否真的计入了新会话。
     */
    @Synchronized fun recordMaterialSave(
        id: String,
        savedAtMillis: Long,
        sessionIds: Collection<String>,
        transform: (NoteDocument) -> NoteDocument = { it },
    ): Boolean {
        require(savedAtMillis >= 0)
        val old = checkNotNull(state.value.documents[id]) { "Document is not loaded; refusing an untracked edit" }
        val transformed = transform(old)
        val fresh = sessionIds.distinct().filter { it !in old.materialSavedRecordings }
        if (fresh.isEmpty()) {
            if (transformed.source != old.source) commit(transformed)
            return false
        }
        commit(transformed.withMaterialSavedRecordings(fresh, savedAtMillis))
        return true
    }

    private fun commit(transformed: NoteDocument) {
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
            val (note, history, binding) = synchronized(this@NoteRepository) {
                val note = checkNotNull(state.value.documents[id])
                val history = histories[id]?.takeIf {
                    it.matches(note) && NoteEditHistory.canStore(note)
                }
                Triple(note, history, currentIdentityLocked().binding)
            }
            checkpointGate?.invoke(note)
            verifyCheckpointOwnership(note.id, binding)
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

    private fun verifyCheckpointOwnership(id: String, binding: BoundUploadSession?) {
        val ownerState = runCatching { store.ownerState(id) }
            .getOrDefault(NoteOwnerState.Damaged)
        val matches = when (ownerState) {
            is NoteOwnerState.Present -> binding != null && ownerState.owner.binding() == binding
            NoteOwnerState.Absent -> binding == null
            NoteOwnerState.Damaged -> false
        }
        if (!matches) throw NoteOwnershipSaveBlockedException()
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
        // 撤销/重做是用户对正文的内容动作，按本次操作时刻推进“最后编辑”。
        val next = current.withHistoryContent(history.movedTo(target).current())
            .withLastEditedAt(System.currentTimeMillis())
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
                    histories[note.id] = if (key.isNotEmpty()) {
                        history.record(note, key, System.currentTimeMillis())
                    } else {
                        // 只有编辑时钟/修订前进（如材料首存、撤销重做）时没有新的可撤销动作，
                        // 但仍要把历史重新绑定到新修订，否则下一次 matches 失配会丢整条 undo/redo 链。
                        history.copy(revision = note.revision)
                    }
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
