package com.pim.app.recording

import kotlin.math.abs
import kotlin.math.min

internal class RecordingEngine private constructor(
    private val store: RecordingFileStore,
    private val policy: RecordingPolicy,
    initial: RecordingSession,
    private val format: RecordingFormat,
    private val opusEncoderFactory: (() -> C12OpusEncoder)?,
) {
    init {
        if (format == RecordingFormat.Opus) {
            require(opusEncoderFactory != null) { "C12 Opus recording requires an available encoder" }
        }
    }

    private val chunkLimit: Long
        get() = if (format == RecordingFormat.Opus) C12AudioPolicy.CHUNK_SAMPLES else policy.chunkSamples

    private val segmentLimit: Long
        get() = if (format == RecordingFormat.Opus) RecordingPolicy.SAMPLE_RATE * 3L * 60 * 60 else policy.segmentSamples

    private val checkpointLimit: Long
        get() = if (format == RecordingFormat.Opus) C12AudioPolicy.CHECKPOINT_SAMPLES else policy.checkpointSamples

    var session: RecordingSession = initial
        private set
    private var output: PcmWavFile? = null
    private var opusOutput: C12OpusOggChunkWriter? = null
    private var opusPeakBuckets = FloatArray(64)
    private var opusWaveformPcm = ShortArray(0)
    private var sinceCheckpoint = 0L

    constructor(
        store: RecordingFileStore,
        policy: RecordingPolicy = RecordingPolicy(),
        nowMillis: Long = System.currentTimeMillis(),
        noteId: String? = null,
        format: RecordingFormat = RecordingFormat.Wav,
        opusEncoderFactory: (() -> C12OpusEncoder)? = null,
    ) : this(store, policy, store.create(nowMillis, noteId), format, opusEncoderFactory)

    fun append(input: ShortArray, count: Int): Float {
        check(session.phase == RecordingPhase.Recording)
        require(count in 1..input.size)
        var offset = 0
        var peak = 0
        while (offset < count) {
            if (session.currentSegmentSamples == segmentLimit) {
                closeChunk()
                session = session.copy(currentSegment = session.currentSegment + 1)
            }
            if (output == null && opusOutput == null) openChunk()
            val currentSamples = output?.samples ?: opusOutput?.samples ?: 0L
            // Encoder lookahead remains in the durable pad and consumes the next checkpoint window.
            val recoveryPadCapacity = if (format == RecordingFormat.Opus) {
                val writer = checkNotNull(opusOutput)
                val capacity = C12AudioPolicy.MAX_RECOVERY_PAD_SAMPLES - writer.pendingRecoveryPcmSamples
                if (capacity <= 0L) {
                    val pendingBeforeCheckpoint = writer.pendingRecoveryPcmSamples
                    checkpoint()
                    check(writer.pendingRecoveryPcmSamples < pendingBeforeCheckpoint) {
                        "Opus encoder did not advance a full recovery pad at checkpoint"
                    }
                    continue
                }
                capacity
            } else {
                Long.MAX_VALUE
            }
            val checkpointCapacity = if (format == RecordingFormat.Opus) {
                checkpointLimit - sinceCheckpoint
            } else {
                Long.MAX_VALUE
            }
            val capacity = min(
                min(
                    min(chunkLimit - currentSamples, segmentLimit - session.currentSegmentSamples),
                    checkpointCapacity,
                ),
                recoveryPadCapacity,
            )
            val take = min((count - offset).toLong(), capacity).toInt()
            output?.append(input, offset, take)
            opusOutput?.append(input, offset, take)
            if (format == RecordingFormat.Opus) {
                input.copyInto(opusWaveformPcm, currentSamples.toInt(), offset, offset + take)
            }
            for (i in offset until offset + take) {
                val samplePeak = abs(input[i].toInt()) / 32768f
                peak = maxOf(peak, abs(input[i].toInt()))
                if (format == RecordingFormat.Opus) {
                    val bucket = (((currentSamples + i - offset) * opusPeakBuckets.size) / chunkLimit)
                        .toInt().coerceIn(0, opusPeakBuckets.lastIndex)
                    opusPeakBuckets[bucket] = maxOf(opusPeakBuckets[bucket], samplePeak)
                }
            }
            val last = session.chunks.last().copy(
                samples = currentSamples + take,
                waveformPeaks = if (format == RecordingFormat.Opus) opusPeakBuckets.toList() else null,
            )
            session = session.copy(
                chunks = session.chunks.dropLast(1) + last,
                recoveryPcmSamples = 0L,
                recoveryPcmSegment = null,
            )
            offset += take
            sinceCheckpoint += take
            if (currentSamples + take == chunkLimit || session.currentSegmentSamples == segmentLimit) {
                closeChunk()
            } else if (sinceCheckpoint >= checkpointLimit) checkpoint()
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
        } else if (format == RecordingFormat.Opus) {
            closeChunk()
            session = session.copy(currentSegment = session.currentSegment + 1)
            store.save(session)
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
        if (format == RecordingFormat.Opus) {
            opusPeakBuckets = FloatArray(64)
            opusWaveformPcm = ShortArray(chunkLimit.toInt())
        }
        val index = session.chunks.count { it.segment == session.currentSegment } + 1
        val chunk = RecordingChunk(
            session.currentSegment,
            index,
            format = format,
            waveformPeaks = if (format == RecordingFormat.Opus) List(opusPeakBuckets.size) { 0f } else null,
        )
        if (format == RecordingFormat.Opus) {
            val factory = requireNotNull(opusEncoderFactory) {
                "C12 Opus recording requires an available encoder"
            }
            val audioFile = store.audioFile(session.id, chunk)
            opusOutput = C12OpusOggChunkWriter(
                audioFile = audioFile,
                checkpointFile = store.opusCheckpointFile(session.id, chunk),
                pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, chunk)),
                encoder = factory(),
                segment = chunk.segment,
                index = chunk.index,
            )
        } else {
            output = PcmWavFile(store.audioFile(session.id, chunk))
        }
        session = session.copy(chunks = session.chunks + chunk)
        store.save(session)
    }

    private fun checkpoint() {
        output?.checkpoint()
        opusOutput?.let { writer ->
            val committedSamples = writer.checkpoint()
            val currentChunk = session.chunks.last()
            val pendingSamples = writer.samples - committedSamples
            session = session.copy(
                chunks = session.chunks.dropLast(1) + currentChunk.copy(samples = committedSamples),
                recoveryPcmSamples = pendingSamples,
                recoveryPcmSegment = pendingSamples.takeIf { it > 0L }?.let { session.currentSegment },
            )
        }
        store.save(session)
        sinceCheckpoint = 0
        opusOutput?.clearCommittedPad()
    }

    private fun closeChunk() {
        val previousWav = output
        val previousOpus = opusOutput
        output = null
        opusOutput = null
        try {
            if (previousOpus != null) {
                val sealed = previousOpus.seal()
                val last = session.chunks.last().copy(
                    samples = sealed.samples,
                    format = sealed.format,
                    codec = sealed.codec,
                    container = sealed.container,
                    mimeType = sealed.mimeType,
                    encoderVersion = sealed.encoderVersion,
                    bitrate = sealed.bitrate,
                    preSkip48k = sealed.preSkip48k,
                    granulePosition48k = sealed.granulePosition48k,
                    tailPadding48k = sealed.tailPadding48k,
                    sha256 = sealed.sha256,
                    waveformPeaks = finalizedWaveformPeaks(previousOpus.samples),
                )
                session = session.copy(
                    chunks = session.chunks.dropLast(1) + last,
                    recoveryPcmSamples = 0L,
                    recoveryPcmSegment = null,
                )
                opusWaveformPcm = ShortArray(0)
                store.save(session)
                previousOpus.clearCommittedPad()
            } else {
                previousWav?.close()
                store.save(session)
            }
        } finally {
            previousOpus?.close()
        }
        sinceCheckpoint = 0
    }

    private fun finalizedWaveformPeaks(samples: Long): List<Float> {
        require(samples in 0..opusWaveformPcm.size.toLong())
        if (samples == 0L) return List(opusPeakBuckets.size) { 0f }
        val count = samples.toInt()
        val peaks = FloatArray(opusPeakBuckets.size)
        for (sampleIndex in 0 until count) {
            val bucket = (sampleIndex.toLong() * peaks.size / count).toInt()
            val amplitude = abs(opusWaveformPcm[sampleIndex].toInt()) / 32768f
            peaks[bucket] = maxOf(peaks[bucket], amplitude)
        }
        return peaks.toList()
    }

    companion object {
        fun reopen(
            store: RecordingFileStore,
            session: RecordingSession,
            policy: RecordingPolicy = RecordingPolicy(),
            opusEncoderFactory: (() -> C12OpusEncoder)? = null,
        ): RecordingEngine {
            require(session.phase == RecordingPhase.Interrupted && !session.active) {
                "Only an interrupted recording can continue"
            }
            require(session.problem != RecordingProblem.Damaged) {
                "A damaged recording cannot continue"
            }
            require(session.recoveryPcmSamples == 0L && !store.hasUnresolvedOpusRecovery(session.id)) {
                "Opus recovery PCM must be restored before recording can continue"
            }
            val format = session.chunks.lastOrNull()?.format ?: RecordingFormat.Wav
            return RecordingEngine(store, policy, session, format, opusEncoderFactory)
        }
    }
}
