package com.pim.app.recording

import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RecordingPlaybackPhase { Idle, Preparing, Playing, Paused, Ended, Failed }

data class RecordingPlaybackState(
    val sessionId: String? = null,
    val phase: RecordingPlaybackPhase = RecordingPlaybackPhase.Idle,
    val positionSamples: Long = 0L,
    val totalSamples: Long = 0L,
    val rate: Float = RecordingPlaybackController.DEFAULT_RATE,
    val chunkIndex: Int = 0,
    val chunkCount: Int = 0,
    val problem: String? = null,
) {
    val active: Boolean
        get() = phase == RecordingPlaybackPhase.Preparing ||
            phase == RecordingPlaybackPhase.Playing ||
            phase == RecordingPlaybackPhase.Paused

    val playing: Boolean get() = phase == RecordingPlaybackPhase.Playing

    val positionMillis: Long get() = positionSamples * 1000L / RecordingPolicy.SAMPLE_RATE

    val durationMillis: Long get() = totalSamples * 1000L / RecordingPolicy.SAMPLE_RATE

    val seekableMillis: LongRange get() = 0L..durationMillis

    val progress: Float
        get() = if (totalSamples <= 0L) 0f
        else (positionSamples.toDouble() / totalSamples.toDouble()).toFloat().coerceIn(0f, 1f)
}

interface RecordingPlaybackTransport {
    interface Listener {
        fun onPrepared(transport: RecordingPlaybackTransport)
        fun onCompleted(transport: RecordingPlaybackTransport)
        fun onError(transport: RecordingPlaybackTransport)
    }

    fun load(file: File, startSamples: Long, totalSamples: Long, rate: Float)

    fun play()

    fun pause()

    fun seekTo(samples: Long)

    fun setRate(rate: Float)

    fun positionSamples(): Long

    fun release()
}

class RecordingPlaybackController(
    private val transportFactory: (RecordingPlaybackTransport.Listener) -> RecordingPlaybackTransport,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) : RecordingPlaybackTransport.Listener {
    private val mutableState = MutableStateFlow(RecordingPlaybackState())
    val state: StateFlow<RecordingPlaybackState> = mutableState.asStateFlow()

    fun play(session: RecordingSession, files: List<File>, captureActive: Boolean = false): Boolean =
        false

    fun toggle(session: RecordingSession, files: List<File>, captureActive: Boolean = false): Boolean =
        false

    fun pause(): Boolean = false

    fun resume(captureActive: Boolean = false): Boolean = false

    fun seekTo(samples: Long): Boolean = false

    fun setRate(rate: Float): Boolean = false

    fun tick() {
        clock()
    }

    fun stop() {
        mutableState.value = RecordingPlaybackState(rate = mutableState.value.rate)
    }

    fun onCaptureActive() {
        stop()
    }

    override fun onPrepared(transport: RecordingPlaybackTransport) = Unit

    override fun onCompleted(transport: RecordingPlaybackTransport) = Unit

    override fun onError(transport: RecordingPlaybackTransport) = Unit

    companion object {
        val SUPPORTED_RATES: List<Float> = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        const val DEFAULT_RATE = 1f

        fun rateLabel(rate: Float): String = when (rate) {
            0.5f -> "0.5×"
            0.75f -> "0.75×"
            1f -> "1×"
            1.25f -> "1.25×"
            1.5f -> "1.5×"
            1.75f -> "1.75×"
            2f -> "2×"
            else -> "${rate}×"
        }

        fun captureActive(recording: RecordingState): Boolean =
            recording.preparing || recording.session?.phase == RecordingPhase.Recording
    }
}
