package com.pim.app.notes

import android.content.Context
import android.util.Log
import com.pim.app.nativework.quicknotes.isLegacyQuickNoteHtml
import com.pim.core.contract.QuickNoteDetailDto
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

@Singleton
class NoteRepository @Inject constructor(@ApplicationContext context: Context) {
    private val notesRoot = File(context.noBackupFilesDir, "notes")
    private val store = NoteFileStore(notesRoot)
    private val editHistory = NoteEditHistoryStore(File(notesRoot, ".edit-history"))
    private val migrationLinks = LegacyQuickNoteMigrationStore(File(context.noBackupFilesDir, "legacy-quicknote-migrations"))
    private val histories = mutableMapOf<String, NoteEditHistory>()
    private val displacedBlocks = mutableMapOf<String, DisplacedDocumentBlocks>()
    private val mutableState = MutableStateFlow(NotesState())
    val state = mutableState.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = Channel<String>(Channel.UNLIMITED)
    private val initialization = Mutex()
    private val writes = Mutex()
    internal var backgroundSaves = true
    /**
     * Test seam: runs after a retry has read the repository's latest revision and before it
     * computes or publishes the same-card repair. It stays outside the repository monitor so
     * a test can publish a newer body revision inside that window.
     */
    @Volatile internal var afterInkRetryLatestRead: (() -> Unit)? = null
    init {
        // Saving belongs to the application, not the lifetime of an editor Activity.
        scope.launch {
            for (id in pending) {
                if (!backgroundSaves) continue
                try {
                    checkpoint(id)
                } catch (error: Exception) {
                    synchronized(this@NoteRepository) {
                        mutableState.value = state.value.copy(
                            errors = state.value.errors + id,
                            saveProblems = state.value.saveProblems + (id to noteSaveProblemText(error)),
                        )
                    }
                }
            }
        }
    }

    suspend fun initialize() = withContext(Dispatchers.IO) {
        initialization.withLock {
            if (state.value.loaded) return@withLock
            try {
                val entries = store.entries()
                val documents = entries.filterNot { it.damaged }.associate { it.id to store.readRecoverable(it.id) }
                runCatching { store.recoverAbandonedImports() }
                val importQuarantine = runCatching { store.importQuarantineSummary() }
                    .getOrDefault(NoteImportQuarantineSummary())
                val restoredHistories = mutableMapOf<String, NoteEditHistory>()
                val unavailableHistories = mutableMapOf<String, NoteHistoryUnavailableReason>()
                documents.forEach { (id, document) ->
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
                synchronized(this@NoteRepository) {
                    histories.clear()
                    histories.putAll(restoredHistories)
                    mutableState.value = NotesState(
                        loaded = true,
                        entries = entries,
                        documents = documents,
                        savedRevisions = documents.mapValues { it.value.revision },
                        editHistory = documents.mapValues { (id, _) ->
                            histories[id]?.availability() ?: NoteHistoryAvailability()
                        },
                        historyUnavailable = unavailableHistories,
                        importQuarantine = importQuarantine,
                        readFailures = state.value.readFailures,
                    )
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                synchronized(this@NoteRepository) {
                    // Existing rows and documents (if any) stay untouched; only the failure marker
                    // and its record change, so a retry can never wipe already displayed content.
                    val record = recordReadFailure(NoteLibraryReadScope.FirstRead, error)
                    mutableState.value = state.value.copy(
                        loadFailed = true,
                        loadFailure = NoteLibraryLoadFailure(
                            scope = NoteLibraryReadScope.FirstRead,
                            reason = record.reason,
                            attempt = record.attempt,
                        ),
                    )
                }
            }
        }
    }

    suspend fun reload() = withContext(Dispatchers.IO) {
        writes.withLock {
            initialization.withLock {
                try {
                    val entries = store.entries()
                    val diskDocuments = entries.filterNot { it.damaged }
                        .associate { it.id to store.readRecoverable(it.id) }
                    val diskHistories = mutableMapOf<String, NoteEditHistory>()
                    val diskUnavailable = mutableMapOf<String, NoteHistoryUnavailableReason>()
                    diskDocuments.forEach { (id, document) ->
                        if (!NoteEditHistory.canStore(document)) {
                            diskUnavailable[id] = NoteHistoryUnavailableReason.SnapshotTooLarge
                        } else if (!editHistory.exists(id)) {
                            diskHistories[id] = NoteEditHistory.initial(document)
                        } else {
                            val restored = runCatching { editHistory.read(id)?.reconcile(document) }.getOrNull()
                            if (restored == null || restored.noteId != id) {
                                diskUnavailable[id] = NoteHistoryUnavailableReason.DamagedJournal
                            } else {
                                diskHistories[id] = restored
                            }
                        }
                    }
                    synchronized(this@NoteRepository) {
                        val before = state.value
                        val dirtyIds = before.documents.values.mapNotNull { document ->
                            document.id.takeIf {
                                before.savedRevisions[it] != document.revision ||
                                    it in before.errors ||
                                    it in before.saveProblems
                            }
                        }.filterTo(mutableSetOf()) { id ->
                            // Keep an unsaved draft while its note folder still exists, and always
                            // keep a brand-new note that has never reached disk. A previously saved
                            // note whose folder was removed is a deletion, not a draft to resurrect.
                            File(notesRoot, id).isDirectory || before.savedRevisions[id] == null
                        }
                        val mergedDocuments = LinkedHashMap<String, NoteDocument>()
                        val mergedEntries = mutableListOf<NoteEntry>()
                        before.entries.forEach { entry ->
                            if (entry.id in dirtyIds) {
                                val document = before.documents[entry.id] ?: return@forEach
                                mergedDocuments[entry.id] = document
                                mergedEntries += entry
                            }
                        }
                        before.documents.forEach { (id, document) ->
                            if (id in dirtyIds && id !in mergedDocuments) {
                                mergedDocuments[id] = document
                                mergedEntries += NoteEntry(
                                    id,
                                    document.title,
                                    degraded = document.blocks.any { block ->
                                        block.string("kind") == "ink" && runCatching { inkOf(block) }.isFailure
                                    },
                                )
                            }
                        }
                        entries.forEach { entry ->
                            if (entry.id !in dirtyIds) {
                                mergedEntries += entry
                                diskDocuments[entry.id]?.let { mergedDocuments[entry.id] = it }
                            }
                        }

                        histories.keys.removeAll { it !in dirtyIds }
                        histories.putAll(diskHistories.filterKeys { it !in dirtyIds })
                        displacedBlocks.keys.removeAll { it !in dirtyIds }
                        val mergedSavedRevisions = diskDocuments
                            .filterKeys { it !in dirtyIds }
                            .mapValues { it.value.revision }
                            .toMutableMap()
                        dirtyIds.forEach { id ->
                            val saved = before.savedRevisions[id]
                            if (saved == null) mergedSavedRevisions.remove(id) else mergedSavedRevisions[id] = saved
                        }
                        val mergedHistoryUnavailable = diskUnavailable
                            .filterKeys { it !in dirtyIds }
                            .toMutableMap()
                        dirtyIds.forEach { id ->
                            before.historyUnavailable[id]?.let { mergedHistoryUnavailable[id] = it }
                        }
                        mutableState.value = before.copy(
                            loaded = true,
                            entries = mergedEntries,
                            documents = mergedDocuments,
                            savedRevisions = mergedSavedRevisions,
                            editHistory = mergedDocuments.mapValues { (id, _) ->
                                histories[id]?.takeIf { it.matches(mergedDocuments.getValue(id)) }?.availability()
                                    ?: before.editHistory[id]
                                    ?: NoteHistoryAvailability()
                            },
                            historyUnavailable = mergedHistoryUnavailable,
                            errors = before.errors.filterTo(mutableSetOf()) { it in dirtyIds },
                            saveProblems = before.saveProblems.filterKeys { it in dirtyIds },
                            loadFailed = false,
                            loadFailure = null,
                            refreshFailure = null,
                        )
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    synchronized(this@NoteRepository) {
                        // Keep entries/documents as they are: an update failure must never replace
                        // the already displayed list or lose the browsing position (A10 L48–49).
                        val record = recordReadFailure(NoteLibraryReadScope.Refresh, error)
                        mutableState.value = state.value.copy(
                            refreshFailure = NoteLibraryLoadFailure(
                                scope = NoteLibraryReadScope.Refresh,
                                reason = record.reason,
                                attempt = record.attempt,
                            ),
                        )
                    }
                    throw error
                }
            }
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
            NoteLibraryReadScope.Note -> 1
            else -> state.value.readFailures.count { it.scope == scope } + 1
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
     * Test seam: forgets only the in-memory snapshot, as a fresh process would. Disk reads stay
     * real, so an acceptance test can drive a genuine first-read failure after other tests have
     * already loaded the shared Hilt singleton. Production code never calls this.
     */
    internal fun resetInMemoryStateForTest() {
        synchronized(this@NoteRepository) {
            histories.clear()
            displacedBlocks.clear()
            mutableState.value = NotesState()
        }
    }

    companion object {
        internal const val READ_FAILURE_LOG_TAG = "PimNoteRead"
    }

    @Synchronized fun create(): String {
        check(state.value.loaded)
        // 创建与首次编辑取同一个时刻，避免“最后编辑”早于“创建”的倒置。
        val created = NoteDocument.create()
        val note = created.withLastEditedAt(created.createdAtMillis ?: System.currentTimeMillis())
        publish(note)
        return note.id
    }

    @Synchronized fun update(id: String, transform: (NoteDocument) -> NoteDocument) {
        val old = checkNotNull(state.value.documents[id]) { "Document is not loaded; refusing an untracked edit" }
        val transformed = transform(old)
        // 普通编辑保持旧语义：内容没变的 no-op 不产生修订，也不推进编辑时钟。
        if (transformed.source == old.source) return
        // 内容变更按本次用户保存时刻推进“最后编辑”；后台组包、prepare、上传和处理不经过这里。
        commit(id, transformed.withLastEditedAt(System.currentTimeMillis()))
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
        commit(id, if (advanceEditClock) transformed.withLastEditedAt(System.currentTimeMillis()) else transformed)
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
            if (transformed.source != old.source) commit(id, transformed)
            return false
        }
        commit(id, transformed.withMaterialSavedRecordings(fresh, savedAtMillis))
        return true
    }

    private fun commit(id: String, transformed: NoteDocument) {
        val old = checkNotNull(state.value.documents[id]) { "Document is not loaded; refusing an untracked edit" }
        val next = transformed.nextRevision()
        next.validateForSave()
        next.validateInkTransitionFrom(old, displacedBlocks[id]?.blocks?.keys.orEmpty())
        publish(next)
    }

    /**
     * Applies the single-document editor projection. Only a replacement selected across a
     * material may retire blocks; those originals are stashed so editor undo can bring the
     * same identities and bytes back.
     */
    @Synchronized
    fun updateDocumentBlocks(id: String, edited: List<JsonObject>, change: DocumentStructureChange?) {
        val old = checkNotNull(state.value.documents[id]) { "Document is not loaded; refusing an untracked edit" }
        val stashBefore = displacedBlocks[id] ?: DisplacedDocumentBlocks()
        val result = old.applyDocumentBlocks(edited, change, stashBefore)
        if (result.displaced.isEmpty) displacedBlocks.remove(id) else displacedBlocks[id] = result.displaced
        if (result.document.source == old.source) return
        val oldIds = old.blocks.map { it.string("id") }.toSet()
        val restoredFromStash = result.document.blocks.map { it.string("id") }.filter { id -> id !in oldIds && id in stashBefore.blocks }
        val next = result.document.nextRevision()
        next.validateForSave()
        next.validateInkTransitionFrom(old, restoredFromStash.toSet())
        publish(next)
    }

    suspend fun inspectInkMaterials(id: String): Map<String, InkMaterialHealth> = withContext(Dispatchers.IO) {
        val note = synchronized(this@NoteRepository) { state.value.documents[id] }
            ?: store.readRecoverable(id)
        store.inspectInkMaterials(note)
    }

    /**
     * Re-reads the same card from note.json after an external repair. A valid source unlocks
     * the card and rebuilds only its derived preview; every other block keeps its current text.
     */
    suspend fun retryInkMaterial(
        id: String,
        blockId: String,
        afterDiskRead: () -> Unit = {},
    ): Map<String, InkMaterialHealth> =
        withContext(Dispatchers.IO) {
            val current = synchronized(this@NoteRepository) { state.value.documents[id] }
                ?: throw IllegalArgumentException("Document is not loaded")
            require(current.blocks.any { it.string("id") == blockId && it.string("kind") == "ink" })
            val disk = runCatching { store.readRecoverable(id) }.getOrNull()
            val diskBlock = disk?.blocks?.firstOrNull { it.string("id") == blockId && it.string("kind") == "ink" }
            val diskValid = diskBlock?.let { runCatching { inkOf(it) }.isSuccess } == true
            afterDiskRead()
            writes.withLock {
                var applied: NoteDocument? = null
                while (applied == null) {
                    val latest = synchronized(this@NoteRepository) { state.value.documents[id] }
                        ?: throw IllegalArgumentException("Document is not loaded")
                    val latestBlock = latest.blocks.firstOrNull {
                        it.string("id") == blockId && it.string("kind") == "ink"
                    }
                    afterInkRetryLatestRead?.invoke()
                    val repair = if (diskBlock != null && diskValid && latestBlock != null) {
                        val latestValid = runCatching { inkOf(latestBlock) }.isSuccess
                        if (!latestValid && diskBlock != latestBlock) {
                            latest.replaceBlock(blockId) { checkNotNull(diskBlock) }.nextRevision().also {
                                it.validateForSave()
                                it.validateInkTransitionFrom(latest)
                            }
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                    applied = synchronized(this@NoteRepository) {
                        val observed = state.value.documents[id]
                            ?: throw IllegalArgumentException("Document is not loaded")
                        when {
                            // A body edit or reload published a different snapshot after the
                            // repair was computed. Discard it and merge into the newer snapshot.
                            observed !== latest -> null
                            repair != null -> {
                                publish(repair)
                                repair
                            }
                            else -> observed
                        }
                    }
                }
                val stable = checkNotNull(applied)
                val block = stable.blocks.firstOrNull {
                    it.string("id") == blockId && it.string("kind") == "ink"
                }
                if (block != null && runCatching { inkOf(block) }.isSuccess) {
                    runCatching { store.rebuildInkPreview(id, block) }
                }
                store.inspectInkMaterials(stable)
            }
        }

    fun retry(id: String) { pending.trySend(id) }
    internal fun setNoteManifestWriteHookForTest(hook: (() -> Unit)?) {
        store.noteManifestWriteHookForTest = hook
    }
    internal fun setNoteManifestAfterFsyncHookForTest(hook: (() -> Unit)?) {
        store.noteManifestAfterFsyncHookForTest = hook
    }
    internal fun setNoteManifestAfterFinishHookForTest(hook: (() -> Unit)?) {
        store.noteManifestAfterFinishHookForTest = hook
    }
    fun photoFile(noteId: String, assetId: String) = store.photoFile(noteId, assetId)
    fun saveInsertion(anchor: NoteInsertion) = store.saveInsertion(anchor)
    fun readInsertion(token: String) = store.readInsertion(token)
    fun removeInsertion(token: String) = store.removeInsertion(token)

    suspend fun checkpoint(id: String): NoteDocument = withContext(Dispatchers.IO) {
        writes.withLock {
            // Capture the note and its journal under the same repository lock. A history
            // snapshot can then never be paired with a different note revision.
            val (note, history, savedRevision) = synchronized(this@NoteRepository) {
                val note = checkNotNull(state.value.documents[id])
                val history = histories[id]?.takeIf {
                    it.matches(note) && NoteEditHistory.canStore(note)
                }
                Triple(note, history, state.value.savedRevisions[id])
            }
            if (savedRevision != note.revision) store.save(note)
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
        open().use { store.exportDocument(note, it) }
    }

    suspend fun importDocument(open: () -> InputStream): NoteDocument = withContext(Dispatchers.IO) {
        initialize()
        try {
            val imported = open().use(store::importDocument)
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
            if (existing == null) store.save(document)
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
                if (state.value.documents[document.id] == null) {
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
        displacedBlocks.remove(id)
        publish(next, recordHistory = false)
        return true
    }

    private fun publish(note: NoteDocument) {
        publish(note, recordHistory = true)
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
        val degraded = note.blocks.any { block ->
            block.string("kind") == "ink" && runCatching { inkOf(block) }.isFailure
        }
        val entries = listOf(NoteEntry(note.id, note.title, degraded = degraded)) +
            old.entries.filterNot { it.id == note.id }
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
