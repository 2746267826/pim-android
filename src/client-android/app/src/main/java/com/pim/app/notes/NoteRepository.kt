package com.pim.app.notes

import android.content.Context
import android.util.Log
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
    /** Absent means a legacy, unbound note. A present but unreadable marker fails closed. */
    val ownerBindings: Map<String, BoundUploadSession?> = emptyMap(),
)

internal fun NotesState.visibleTo(owner: BoundUploadSession?): NotesState {
    val hidden = ownerBindings.filterValues { it == null || it != owner }.keys
    if (hidden.isEmpty()) return this
    return copy(
        entries = entries.filterNot { it.id in hidden },
        documents = documents - hidden,
        savedRevisions = savedRevisions - hidden,
        editHistory = editHistory - hidden,
        historyUnavailable = historyUnavailable - hidden,
        errors = errors - hidden,
        saveProblems = saveProblems - hidden,
    )
}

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
    private val bindings = NoteSearchBindingStore(context)
    private val editHistory = NoteEditHistoryStore(File(notesRoot, ".edit-history"))
    private val migrationLinks = LegacyQuickNoteMigrationStore(File(context.noBackupFilesDir, "legacy-quicknote-migrations"))
    private val histories = mutableMapOf<String, NoteEditHistory>()
    private val mutableState = MutableStateFlow(NotesState())
    val state = mutableState.asStateFlow()
    private val pendingMaterialUses = mutableMapOf<String, AutoCloseable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = Channel<String>(Channel.UNLIMITED)
    private val initialization = Mutex()
    private val writes = Mutex()
    private var firstReadFailures = 0
    private var refreshFailures = 0

    /**
     * Test-only barrier invoked after a whole-library disk snapshot has been read and before it is
     * published. Production leaves it null; acceptance tests use it to hold a stale snapshot while
     * a real checkpoint publishes a newer revision.
     */
    internal var loadSnapshotBarrierForTest: (suspend () -> Unit)? = null

    /**
     * Test-only gate invoked when the background saver starts a checkpoint. Production leaves it
     * null; tests use it to keep a first draft off disk while a reread runs.
     */
    internal var checkpointGateForTest: (suspend (String) -> Unit)? = null

    /** Production store used by this repository; tests attach only the AtomicFile window probe. */
    internal val fileStoreForTest: NoteFileStore get() = store

    private data class LoadedNotes(
        val entries: List<NoteEntry>,
        val ownerBindings: Map<String, BoundUploadSession?>,
        val documents: Map<String, NoteDocument>,
        val histories: Map<String, NoteEditHistory>,
        val historyUnavailable: Map<String, NoteHistoryUnavailableReason>,
        val importQuarantine: NoteImportQuarantineSummary,
    )

    init {
        // Saving belongs to the application, not the lifetime of an editor Activity.
        scope.launch {
            for (id in pending) {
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
                val readBaseline = synchronized(this@NoteRepository) { state.value.savedRevisions }
                val loaded = writes.withLock { loadNotes(recoverImports = true) }
                loadSnapshotBarrierForTest?.invoke()
                synchronized(this@NoteRepository) {
                    publishLoaded(loaded, readBaseline)
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                synchronized(this@NoteRepository) {
                    // Existing rows and documents (if any) stay untouched; only the failure marker
                    // and its record change, so a retry can never wipe already displayed content.
                    val record = newReadFailureRecord(NoteLibraryReadScope.FirstRead, error)
                    mutableState.value = state.value.copy(
                        readFailures = state.value.readFailures + record,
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

    /**
     * Re-reads the whole library. A failure is reported to the caller (and recorded as a refresh
     * failure) while the already displayed rows stay untouched.
     */
    suspend fun reload() = withContext(Dispatchers.IO) {
        initialization.withLock {
            try {
                val readBaseline = synchronized(this@NoteRepository) { state.value.savedRevisions }
                val loaded = writes.withLock { loadNotes(recoverImports = false) }
                loadSnapshotBarrierForTest?.invoke()
                synchronized(this@NoteRepository) {
                    publishLoaded(loaded, readBaseline)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                synchronized(this@NoteRepository) {
                    // Keep entries/documents as they are: an update failure must never replace the
                    // already displayed list or lose the browsing position (A10 L48–49).
                    val record = newReadFailureRecord(NoteLibraryReadScope.Refresh, error)
                    mutableState.value = state.value.copy(
                        readFailures = state.value.readFailures + record,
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

    /**
     * Builds the failure record without publishing it. Callers must publish the record together
     * with its matching failure marker in one [NotesState] update so readers never see half a state.
     */
    private fun newReadFailureRecord(scope: NoteLibraryReadScope, error: Exception): NoteLibraryReadFailureRecord {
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
        return record
    }

    /** True only when [id] has both a decodable row and a loaded document in the current snapshot. */
    fun isLoaded(id: String): Boolean {
        val current = state.value
        return current.loaded && current.documents.containsKey(id) &&
            current.entries.any { it.id == id && !it.damaged }
    }

    /** Publishes one validated cloud readback for this process without saving its body to disk. */
    @Synchronized
    fun attachCloudReadback(note: NoteDocument) {
        note.validate()
        val current = state.value
        val row = current.entries.singleOrNull { it.id == note.id }
            ?: throw IllegalStateException("云端笔记索引未就绪，不能发布正文")
        check(!row.damaged && store.isCloudOnly(note.id)) { "本机笔记索引无法安全确认，正文保持隔离" }
        val history = NoteEditHistory.initialOrNull(note)
        if (history != null) histories[note.id] = history else histories.remove(note.id)
        mutableState.value = current.copy(
            entries = replaceNoteEntry(current.entries, NoteEntry(note.id, note.title)),
            documents = current.documents + (note.id to note),
            savedRevisions = current.savedRevisions - note.id,
            editHistory = current.editHistory + (note.id to (history?.availability() ?: NoteHistoryAvailability())),
            historyUnavailable = if (history == null) {
                current.historyUnavailable + (note.id to NoteHistoryUnavailableReason.SnapshotTooLarge)
            } else {
                current.historyUnavailable - note.id
            },
            errors = current.errors - note.id,
            saveProblems = current.saveProblems - note.id,
        )
    }

    /**
     * Re-reads exactly one damaged row. The row keeps its position and stable id: success replaces
     * it with the decoded note, failure keeps it as a readable error row with the new reason.
     */
    suspend fun retryReadNote(id: String) = withContext(Dispatchers.IO) {
        writes.withLock {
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
    }

    private fun loadNotes(recoverImports: Boolean): LoadedNotes {
        val entries = store.entries()
        // A Q07-evicted note keeps a small index row so the library can show its identity. Its
        // body is intentionally absent and is restored through CloudNoteRepository on open.
        val documents = entries.filter { !it.damaged && !it.cloudOnly }.associate { it.id to store.read(it.id) }
        if (recoverImports) runCatching { store.recoverAbandonedImports() }
        val importQuarantine = if (recoverImports) {
            runCatching { store.importQuarantineSummary() }.getOrDefault(state.value.importQuarantine)
        } else {
            state.value.importQuarantine
        }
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
        return LoadedNotes(
            entries = entries,
            ownerBindings = entries.map { it.id }.filter(bindings::hasMarker).associateWith(bindings::read),
            documents = documents,
            histories = restoredHistories,
            historyUnavailable = unavailableHistories,
            importQuarantine = importQuarantine,
        )
    }

    /**
     * Publishes a disk snapshot read by [loadNotes]. [readBaseline] is the saved-revision map as it
     * was captured *before* the disk read started: if a checkpoint publishes a newer saved revision
     * while that read is in flight, the snapshot is older than a write the repository already
     * acknowledged and must not roll the document, saved baseline or history back.
     */
    private fun publishLoaded(loaded: LoadedNotes, readBaseline: Map<String, Long>) {
        val old = state.value
        val inMemoryHistories = histories.toMap()
        val preserved = old.documents.filter { (id, document) ->
            val baseline = old.savedRevisions[id]
            val disk = loaded.documents[id]
            val hasProblem = id in old.errors || old.saveProblems.containsKey(id)
            val newerThanBaseline = when (baseline) {
                null -> disk?.source != document.source
                else -> document.revision > baseline
            }
            // A checkpoint that completed after this snapshot was read may already have advanced
            // savedRevisions past the snapshot. The disk copy would then be older than a write we
            // have published as saved, so the in-memory revision wins.
            val staleDisk = baseline != null && disk != null && disk.revision < baseline
            // The snapshot can also predate the first successful write of a note (the folder was
            // absent when the read ran). Only treat that as a surviving draft when this id's saved
            // baseline really changed after the read started; a folder that disappeared without
            // such a write is a deletion and must not be resurrected from memory.
            val savedAfterSnapshot = baseline != null && disk == null && baseline != readBaseline[id]
            // A dirty copy survives a successful reread only while its note still exists on disk.
            // A note that has never reached disk has no saved revision and still belongs to the
            // user; one saved after this read started was not actually deleted.
            val stillOnDisk = loaded.entries.any { it.id == id }
            (hasProblem || newerThanBaseline || staleDisk || savedAfterSnapshot) &&
                (stillOnDisk || baseline == null || savedAfterSnapshot)
        }
        val documents = loaded.documents.toMutableMap()
        val entries = loaded.entries.toMutableList()
        val savedRevisions = loaded.documents.mapValues { it.value.revision }.toMutableMap()
        val mergedHistories = loaded.histories.toMutableMap()
        val historyUnavailable = loaded.historyUnavailable.toMutableMap()
        val errors = old.errors.filter { it in preserved.keys }.toMutableSet()
        val saveProblems = old.saveProblems.filterKeys { it in preserved.keys }.toMutableMap()
        val conflicts = mutableMapOf<String, String>()

        preserved.forEach { (id, document) ->
            val disk = loaded.documents[id]
            val baseline = old.savedRevisions[id]
            val staleDisk = baseline != null && disk != null && disk.revision < baseline
            val savedAfterSnapshot = baseline != null && disk == null && baseline != readBaseline[id]
            documents[id] = document
            if (staleDisk || savedAfterSnapshot) {
                // Keep the baseline the checkpoint already published, never the stale disk revision.
                savedRevisions[id] = checkNotNull(baseline)
            } else if (disk == null) {
                if (baseline == null) savedRevisions.remove(id)
                else savedRevisions[id] = baseline
            } else {
                savedRevisions[id] = disk.revision
                val diskAdvanced = baseline == null || disk.revision > baseline
                if (diskAdvanced && disk.source != document.source) {
                    conflicts[id] = "磁盘上的副本已更新；当前未保存输入保留，未覆盖磁盘记录。"
                }
            }

            val history = inMemoryHistories[id]?.takeIf { it.matches(document) }
            when {
                history != null -> {
                    mergedHistories[id] = history
                    historyUnavailable.remove(id)
                }
                !NoteEditHistory.canStore(document) -> {
                    mergedHistories.remove(id)
                    historyUnavailable[id] = NoteHistoryUnavailableReason.SnapshotTooLarge
                }
                else -> {
                    val initial = NoteEditHistory.initialOrNull(document)
                    if (initial != null) {
                        mergedHistories[id] = initial
                        historyUnavailable.remove(id)
                    } else {
                        mergedHistories.remove(id)
                        historyUnavailable[id] = NoteHistoryUnavailableReason.SnapshotTooLarge
                    }
                }
            }

            if (id in old.errors) errors += id
            old.saveProblems[id]?.let { saveProblems[id] = it }

            val entry = NoteEntry(id, document.title)
            val diskIndex = entries.indexOfFirst { it.id == id }
            if (diskIndex >= 0) {
                entries[diskIndex] = entry
            } else {
                val oldIndex = old.entries.indexOfFirst { it.id == id }
                if (oldIndex >= 0) entries.add(oldIndex.coerceAtMost(entries.size), entry)
                else entries.add(0, entry)
            }
        }
        conflicts.forEach { (id, problem) ->
            saveProblems[id] = problem
            errors += id
        }
        errors += saveProblems.keys

        histories.clear()
        histories.putAll(mergedHistories)
        firstReadFailures = 0
        refreshFailures = 0
        mutableState.value = NotesState(
            loaded = true,
            entries = entries,
            ownerBindings = old.ownerBindings.filterKeys { it in documents } + loaded.ownerBindings,
            documents = documents,
            savedRevisions = savedRevisions,
            editHistory = documents.mapValues { (id, _) ->
                mergedHistories[id]?.availability() ?: NoteHistoryAvailability()
            },
            historyUnavailable = historyUnavailable.filterKeys { it in documents },
            importQuarantine = loaded.importQuarantine,
            errors = errors,
            saveProblems = saveProblems,
            loadFailed = false,
            readFailures = old.readFailures,
        )
    }

    /**
     * Test seam: forgets only the in-memory snapshot, as a fresh process would. Disk reads stay
     * real, so an acceptance test can drive a genuine first-read failure after other tests have
     * already loaded the shared Hilt singleton. Production code never calls this.
     */
    internal fun resetInMemoryStateForTest() {
        synchronized(this@NoteRepository) {
            pendingMaterialUses.values.toList().forEach { use ->
                runCatching { use.close() }
            }
            pendingMaterialUses.clear()
            while (pending.tryReceive().isSuccess) Unit
            histories.clear()
            firstReadFailures = 0
            refreshFailures = 0
            mutableState.value = NotesState()
        }
    }

    companion object {
        internal const val READ_FAILURE_LOG_TAG = "PimNoteRead"
    }

    fun create(): String = create(newNoteId(), null)

    @Synchronized internal fun create(id: String, owner: BoundUploadSession?): String {
        check(state.value.loaded)
        check(state.value.entries.none { it.id == id }) { "Cannot overwrite an existing note" }
        // The background saver can run immediately after publish. Pin the owner first.
        if (owner != null) bindings.bind(id, owner)
        // 创建与首次编辑取同一个时刻，避免“最后编辑”早于“创建”的倒置。
        val created = NoteDocument.create(id)
        val note = created.withLastEditedAt(created.createdAtMillis ?: System.currentTimeMillis())
        publish(note, recordHistory = true, owner = owner)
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

    fun retry(id: String) { enqueueCheckpoint(id) }
    fun photoFile(noteId: String, assetId: String) = store.photoFile(noteId, assetId)
    fun saveInsertion(anchor: NoteInsertion) = store.saveInsertion(anchor)
    fun readInsertion(token: String) = store.readInsertion(token)
    fun removeInsertion(token: String) = store.removeInsertion(token)

    suspend fun checkpoint(id: String): NoteDocument = withContext(Dispatchers.IO) {
        retainCheckpointMaterialUse(id)
        checkpointGateForTest?.invoke(id)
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
            if (state.value.savedRevisions[id] != note.revision) store.save(note)
            else store.verify(note)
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
                    // Only the saved revision may clear its own failure. If a newer revision was
                    // published while this write was in flight, its save problem must stay visible.
                    errors = if (stillCurrent) current.errors - id else current.errors,
                    saveProblems = if (stillCurrent) current.saveProblems - id else current.saveProblems,
                )
                if (stillCurrent) pendingMaterialUses.remove(id)?.close()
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
        val use = NoteMaterialUseRegistry.pinNote(note.id)
        try {
            open().use { store.exportDocument(note, it) }
        } finally {
            use.close()
        }
    }

    suspend fun exportInkPng(note: NoteDocument, blockId: String, open: () -> OutputStream) =
        withContext(Dispatchers.IO) {
            val use = NoteMaterialUseRegistry.pinNote(note.id)
            try {
                open().use { store.exportInkPng(note, blockId, it) }
            } finally {
                use.close()
            }
        }

    /**
     * Reads one locally stored note directly from disk for the recreate-safe ink export. Used
     * only after Activity recreation, when the in-memory snapshot is gone; the caller pins the
     * expected revision and block id, so a concurrently edited document fails closed.
     */
    suspend fun readStoredNote(id: String): NoteDocument = withContext(Dispatchers.IO) {
        initialize()
        state.value.documents[id] ?: store.read(id)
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
        publish(next, recordHistory = false)
        return true
    }

    private fun publish(note: NoteDocument) {
        publish(note, recordHistory = true)
    }

    @Synchronized
    private fun publish(note: NoteDocument, recordHistory: Boolean, owner: BoundUploadSession? = null) {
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
            ownerBindings = if (owner == null) old.ownerBindings else old.ownerBindings + (note.id to owner),
            documents = old.documents + (note.id to note),
            editHistory = old.editHistory + (note.id to (availability ?: NoteHistoryAvailability())),
            historyUnavailable = unavailable,
            errors = old.errors - note.id,
            saveProblems = old.saveProblems - note.id,
        )
        enqueueCheckpoint(note.id)
    }

    private fun enqueueCheckpoint(id: String) {
        retainCheckpointMaterialUse(id)
        pending.trySend(id)
    }

    @Synchronized
    private fun retainCheckpointMaterialUse(id: String) {
        pendingMaterialUses.getOrPut(id) { NoteMaterialUseRegistry.pinNote(id) }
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
