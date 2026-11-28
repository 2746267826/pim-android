package com.pim.app.recording

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class RecordingRepository @Inject constructor(@ApplicationContext context: Context) {
    private val store = RecordingFileStore(File(context.noBackupFilesDir, "recordings"))
    private val mutableState = MutableStateFlow(RecordingState())
    val state = mutableState.asStateFlow()
    private var initialized = false
    private var engine: RecordingEngine? = null

    @Synchronized
    fun initialize() {
        if (initialized) return
        val archives = store.archives(recover = true)
        mutableState.value = RecordingState(
            session = archives.firstOrNull()?.session,
            problem = archives.firstOrNull()?.let { if (it.damaged) RecordingProblem.Damaged else it.session?.problem },
            archives = archives,
            initialized = true,
        )
        initialized = true
    }

    @Synchronized
    internal fun start(noteId: String? = null) {
        initialize()
        check(engine?.session?.active != true)
        mutableState.value = mutableState.value.copy(preparing = true, problem = null, peaks = emptyList())
        engine = RecordingEngine(store, noteId = noteId)
        publish()
    }

    @Synchronized
    internal fun append(samples: ShortArray, count: Int) {
        val peak = checkNotNull(engine).append(samples, count)
        publish((state.value.peaks + peak).takeLast(32))
    }

    @Synchronized
    internal fun pause() { checkNotNull(engine).pause(); publish(emptyList()) }

    @Synchronized
    internal fun resume() { checkNotNull(engine).resume(); publish(emptyList()) }

    @Synchronized
    internal fun continueAfterInterruption() {
        val current = checkNotNull(engine)
        if (current.session.phase == RecordingPhase.Interrupted) current.reopenInterrupted()
        current.continueAfterInterruption()
        publish(emptyList())
    }

    @Synchronized
    internal fun prepareContinue(sessionId: String, noteId: String? = null) {
        initialize()
        check(engine == null) { "Another recording is already prepared" }
        val archive = store.archives(recover = true).firstOrNull { it.id == sessionId }
            ?: throw IllegalArgumentException("Recording session not found")
        require(!archive.damaged) { "A damaged recording cannot continue" }
        val session = requireNotNull(archive.session) { "A damaged recording cannot continue" }
        require(session.phase == RecordingPhase.Interrupted && !session.active) {
            "Only an interrupted recording can continue"
        }
        require(session.problem != RecordingProblem.Damaged) { "A damaged recording cannot continue" }
        require(noteId == null || session.noteId == noteId) { "Recording belongs to another note" }
        engine = RecordingEngine.reopen(store, session)
        mutableState.value = mutableState.value.copy(
            session = session,
            preparing = true,
            problem = null,
            peaks = emptyList(),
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
            publish(emptyList())
            mutableState.value = state.value.copy(archives = store.archives(recover = false))
        } catch (_: Exception) {
            mutableState.value = state.value.copy(
                session = engine?.session?.copy(phase = RecordingPhase.Interrupted, problem = RecordingProblem.Storage),
                preparing = false, peaks = emptyList(), problem = RecordingProblem.Storage
            )
        } finally { engine = null }
    }

    @Synchronized
    internal fun report(problem: RecordingProblem) {
        mutableState.value = state.value.copy(preparing = false, problem = problem, peaks = emptyList())
    }

    fun audioFiles(session: RecordingSession): List<File> = session.chunks
        .filter { it.samples > 0 }.map { store.audioFile(session.id, it) }

    @Synchronized
    fun materialSessions(noteId: String): List<RecordingSession> {
        initialize()
        check(!state.value.preparing) { "Recording is still starting" }
        check(state.value.session?.let { it.noteId == noteId && it.active } != true) { "Recording is still active" }
        val archives = store.archives(recover = false)
        // A damaged manifest with unknown ownership could contain this note's missing audio.
        require(archives.none { it.session == null }) { "Cannot establish ownership of damaged audio" }
        return archives.mapNotNull { it.session }.filter { it.noteId == noteId }
            .also { sessions -> require(sessions.none { it.active }) { "Audio has not been finalized" } }
    }

    private fun publish(peaks: List<Float> = emptyList()) {
        val current = engine?.session ?: state.value.session
        mutableState.value = state.value.copy(
            session = current, preparing = false, peaks = peaks, problem = current?.problem
        )
    }
}
