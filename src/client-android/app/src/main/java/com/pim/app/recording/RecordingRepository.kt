package com.pim.app.recording

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class RecordingRepository internal constructor(
    private val store: RecordingFileStore,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        RecordingFileStore(
            File(context.noBackupFilesDir, "recordings"),
            AndroidRecordingEndSignalStore(context),
        ),
    )

    private val mutableState = MutableStateFlow(RecordingState())
    val state = mutableState.asStateFlow()
    private var scanAttempted = false
    private var scanComplete = false
    private var engine: RecordingEngine? = null

    @Synchronized
    fun initialize() {
        if (scanAttempted && scanComplete) return
        val liveSession = engine?.session?.takeIf { it.active }
        val scan = store.archiveScan(recover = true, protectedSession = liveSession)
        // A null listing is "unknown", not "empty": pruning then would permanently delete the
        // system-owned signal for a recording that is merely unreadable for a moment.
        scan.retainIds?.let { store.retainEndSignals(it) }
        val archives = scan.archives
        val current = liveSession ?: archives.firstOrNull()?.session
        val currentArchive = archives.firstOrNull()
        mutableState.value = RecordingState(
            session = current,
            problem = if (liveSession != null) liveSession.problem else currentArchive?.let {
                if (it.damaged) RecordingProblem.Damaged else it.session?.problem
            },
            archives = archives,
            initialized = scan.retainIds != null,
            recoveryPending = !scan.complete,
        )
        scanAttempted = true
        scanComplete = scan.complete
    }

    @Synchronized
    internal fun start(noteId: String? = null) {
        initialize()
        check(engine?.session?.active != true)
        mutableState.value = mutableState.value.copy(
            preparing = true,
            problem = null,
            peaks = emptyList(),
            autoResumed = false,
        )
        engine = RecordingEngine(store, noteId = noteId)
        publish()
    }

    @Synchronized
    internal fun append(samples: ShortArray, count: Int) {
        val peak = checkNotNull(engine).append(samples, count)
        publish((state.value.peaks + peak).takeLast(32))
    }

    @Synchronized
    internal fun pause() { checkNotNull(engine).pause(); publish(emptyList(), autoResumed = false) }

    @Synchronized
    internal fun resume() { checkNotNull(engine).resume(); publish(emptyList(), autoResumed = false) }

    @Synchronized
    internal fun markEndRequested(sessionId: String): Boolean {
        val current = engine?.session ?: return false
        if (!current.active || current.id != sessionId) return false
        return try {
            store.markEndRequested(sessionId)
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    internal fun continueAfterInterruption(automatic: Boolean = false) {
        val current = checkNotNull(engine)
        if (current.session.phase == RecordingPhase.Interrupted) current.reopenInterrupted()
        current.continueAfterInterruption()
        publish(emptyList(), autoResumed = automatic)
    }

    @Synchronized
    internal fun prepareContinue(sessionId: String, noteId: String? = null) {
        initialize()
        check(engine == null) { "Another recording is already prepared" }
        val scan = store.archiveScan(recover = true)
        if (scan.retainIds == null) {
            throw IOException("Recording state is not currently readable; retry after storage recovers")
        }
        val archive = scan.archives.firstOrNull { it.id == sessionId }
            ?: throw IllegalArgumentException("Recording session not found")
        if (archive.unavailable) {
            throw IOException("Recording archive is not currently readable; retry after storage recovers")
        }
        require(!archive.damaged) { "A damaged recording cannot continue" }
        val session = requireNotNull(archive.session) { "A damaged recording cannot continue" }
        require(session.canContinue) { "Only a non-empty interrupted recording can continue" }
        if (session.recoveryPcmSamples > 0L || store.hasUnresolvedOpusRecovery(session.id)) {
            throw IOException("Opus 录音仍有待恢复 PCM，现有固定版本编码器无法安全续录")
        }
        if (session.chunks.any { it.format == RecordingFormat.Opus }) {
            throw IOException("此版本尚未集成固定版本 Opus 编码器，不能安全续录 Opus 录音")
        }
        require(noteId == null || session.noteId == noteId) { "Recording belongs to another note" }
        engine = RecordingEngine.reopen(store, session)
        mutableState.value = mutableState.value.copy(
            session = session,
            preparing = true,
            problem = null,
            peaks = emptyList(),
            autoResumed = false,
        )
    }

    @Synchronized
    internal fun finish(problem: RecordingProblem? = null) {
        if (engine == null) {
            report(problem ?: RecordingProblem.Input)
            return
        }
        try {
            engine?.finish(problem)
            publish(emptyList(), autoResumed = false)
            mutableState.value = state.value.copy(archives = store.archives(recover = false))
        } catch (_: Exception) {
            engine?.session?.let { failed ->
                runCatching { store.markFinalSaveFailure(failed.id, RecordingProblem.Storage) }
            }
            mutableState.value = state.value.copy(
                session = engine?.session?.copy(
                    phase = RecordingPhase.Interrupted,
                    problem = RecordingProblem.Storage,
                    finalSavePending = true,
                ),
                preparing = false,
                peaks = emptyList(),
                problem = RecordingProblem.Storage,
                autoResumed = false,
            )
        } finally { engine = null }
    }

    @Synchronized
    internal fun report(problem: RecordingProblem) {
        mutableState.value = state.value.copy(
            preparing = false,
            problem = problem,
            peaks = emptyList(),
            autoResumed = false,
        )
    }

    fun audioFiles(session: RecordingSession): List<File> = session.chunks
        .filter { it.samples > 0 }.map { store.audioFile(session.id, it) }

    @Synchronized
    fun materialSessions(noteId: String): List<RecordingSession> {
        return materialPlan(noteId).included
    }

    @Synchronized
    internal fun materialSavedSessionIds(noteId: String): Set<String> =
        store.materialSavedSessionIds(noteId)

    /** Reads one already-finalized session without rejecting a newer active recording. */
    @Synchronized
    internal fun materialSession(noteId: String, sessionId: String): RecordingSession? {
        initialize()
        val unavailableIds = state.value.archives.filter { it.unavailable }.map { it.id }.toSet()
        return store.archives(recover = false).filterNot { it.unavailable || it.id in unavailableIds }
            .mapNotNull { it.session }
            .firstOrNull { it.id == sessionId && it.noteId == noteId && it.materializable }
    }

    @Synchronized
    internal fun materialPlan(noteId: String): RecordingMaterialPlan {
        initialize()
        check(!state.value.preparing) { "Recording is still starting" }
        check(state.value.session?.let { it.noteId == noteId && it.active } != true) { "Recording is still active" }
        val unavailableIds = state.value.archives.filter { it.unavailable }.map { it.id }.toSet()
        val archives = store.archives(recover = false).map { archive ->
            if (archive.id in unavailableIds && !archive.unavailable) archive.copy(unavailable = true)
            else archive
        }
        val sessions = archives.mapNotNull { it.session }.filter { it.noteId == noteId }
        val ordered = sessions.sortedWith(compareBy({ it.createdAtMillis }, { it.id }))
        val included = ordered.filter { session ->
            archives.firstOrNull { it.id == session.id }?.unavailable != true && session.materializable
        }
        val excluded = ordered.filterNot { it in included }
        return RecordingMaterialPlan(
            included = included,
            excluded = excluded,
            // A manifest can still say Recording/Paused after the final save failed. With no live
            // engine for that session it is stale: keep the raw files, report it as excluded, and
            // never let it block a later supplement or whole-note Finish.
            // Unreadable manifests cannot be attributed safely. Keep their files and report the
            // uncertainty instead of permanently blocking every note in the library.
            unattributableArchives = archives.count { it.session == null },
        )
    }

    private fun publish(peaks: List<Float> = emptyList(), autoResumed: Boolean? = null) {
        val current = engine?.session ?: state.value.session
        mutableState.value = state.value.copy(
            session = current,
            preparing = false,
            peaks = peaks,
            problem = current?.problem,
            autoResumed = autoResumed ?: state.value.autoResumed,
        )
    }
}
