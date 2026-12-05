package com.pim.app.recording

import kotlin.math.abs
import kotlin.math.min

internal class RecordingEngine private constructor(
    private val store: RecordingFileStore,
    private val policy: RecordingPolicy,
    initial: RecordingSession,
) {
    var session: RecordingSession = initial
        private set
    private var output: PcmWavFile? = null
    private var sinceCheckpoint = 0L

    constructor(
        store: RecordingFileStore,
        policy: RecordingPolicy = RecordingPolicy(),
        nowMillis: Long = System.currentTimeMillis(),
        noteId: String? = null,
    ) : this(store, policy, store.create(nowMillis, noteId))

    fun append(input: ShortArray, count: Int): Float {
        check(session.phase == RecordingPhase.Recording)
        require(count in 1..input.size)
        var offset = 0
        var peak = 0
        while (offset < count) {
            if (session.currentSegmentSamples == policy.segmentSamples) {
                closeChunk()
                session = session.copy(currentSegment = session.currentSegment + 1)
            }
            if (output == null) openChunk()
            val writer = checkNotNull(output)
            val capacity = min(policy.chunkSamples - writer.samples, policy.segmentSamples - session.currentSegmentSamples)
            val take = min((count - offset).toLong(), capacity).toInt()
            writer.append(input, offset, take)
            for (i in offset until offset + take) peak = maxOf(peak, abs(input[i].toInt()))
            val last = session.chunks.last().copy(samples = writer.samples)
            session = session.copy(chunks = session.chunks.dropLast(1) + last)
            offset += take
            sinceCheckpoint += take
            if (writer.samples == policy.chunkSamples || session.currentSegmentSamples == policy.segmentSamples) {
                closeChunk()
            } else if (sinceCheckpoint >= policy.checkpointSamples) checkpoint()
        }
        return (peak / 32768f).coerceIn(0f, 1f)
    }

    fun pause() {
        check(session.phase == RecordingPhase.Recording)
        closeChunk()
        session = session.copy(phase = RecordingPhase.Paused)
        store.save(session)
    }

    fun resume() {
        check(session.phase == RecordingPhase.Paused)
        session = session.copy(phase = RecordingPhase.Recording)
        store.save(session)
    }

    fun continueAfterInterruption() {
        check(session.phase == RecordingPhase.Recording)
        if (session.currentSegmentSamples == 0L) {
            closeChunk()
        } else {
            output?.close()
            output = null
            session = session.copy(currentSegment = session.currentSegment + 1)
            store.save(session)
            sinceCheckpoint = 0
        }
    }

    fun reopenInterrupted() {
        check(session.phase == RecordingPhase.Interrupted)
        check(session.problem != RecordingProblem.Damaged)
        session = session.copy(
            phase = RecordingPhase.Recording,
            problem = null,
            finalSavePending = session.finalSavePending || session.problem == RecordingProblem.Storage,
        )
        store.save(session)
        sinceCheckpoint = 0
    }

    fun finish(problem: RecordingProblem? = null) {
        if (!session.active) {
            if (problem != null && session.phase == RecordingPhase.Interrupted && problem != session.problem) {
                session = session.copy(
                    problem = problem,
                    finalSavePending = session.finalSavePending || problem == RecordingProblem.Storage,
                )
                store.save(session)
            }
            return
        }
        var failure = problem
        if (failure == null && session.samples > 0) {
            session = session.copy(finalSavePending = true)
            try {
                store.markFinalizationIntent(session.id)
            } catch (_: Exception) {
                failure = RecordingProblem.Storage
            }
        }
        try { closeChunk() } catch (_: Exception) { failure = RecordingProblem.Storage }
        if (session.samples == 0L && failure == null) failure = RecordingProblem.Empty
        session = session.copy(
            phase = if (failure == null) RecordingPhase.Completed else RecordingPhase.Interrupted,
            problem = failure,
            finalSavePending = if (failure == null) false
            else session.finalSavePending || failure == RecordingProblem.Storage,
        )
        store.save(session)
    }

    private fun openChunk() {
        val index = session.chunks.count { it.segment == session.currentSegment } + 1
        val chunk = RecordingChunk(session.currentSegment, index)
        output = PcmWavFile(store.audioFile(session.id, chunk))
        session = session.copy(chunks = session.chunks + chunk)
        store.save(session)
    }

    private fun checkpoint() {
        output?.checkpoint()
        store.save(session)
        sinceCheckpoint = 0
    }

    private fun closeChunk() {
        val previous = output
        output = null
        previous?.close()
        store.save(session)
        sinceCheckpoint = 0
    }

    companion object {
        fun reopen(
            store: RecordingFileStore,
            session: RecordingSession,
            policy: RecordingPolicy = RecordingPolicy(),
        ): RecordingEngine {
            require(session.phase == RecordingPhase.Interrupted && !session.active) {
                "Only an interrupted recording can continue"
            }
            require(session.problem != RecordingProblem.Damaged) {
                "A damaged recording cannot continue"
            }
            return RecordingEngine(store, policy, session)
        }
    }
}
