package com.pim.app.recording

import java.io.File
import kotlin.math.abs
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
    val pendingPositions: Map<String, Long> = emptyMap(),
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

    fun play(rate: Float)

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
    private data class PlaybackItem(
        val chunk: RecordingChunk,
        val file: File,
        val startSamples: Long,
    ) {
        val endSamples: Long get() = startSamples + chunk.samples
    }

    private val mutableState = MutableStateFlow(RecordingPlaybackState())
    val state: StateFlow<RecordingPlaybackState> = mutableState.asStateFlow()
    private var items: List<PlaybackItem> = emptyList()
    private var transport: RecordingPlaybackTransport? = null
    private var chunkIndex = 0
    private var prepared = false
    private var pendingAutoPlay = false
    private var seekGuardSamples: Long? = null
    private var seekGuardUntilMillis = 0L

    fun play(session: RecordingSession, files: List<File>, captureActive: Boolean = false): Boolean {
        if (captureActive) return false
        val current = mutableState.value
        if (current.sessionId == session.id && current.active) {
            return if (current.phase == RecordingPlaybackPhase.Paused) resume() else true
        }
        val nextItems = buildItems(session, files)
        if (nextItems == null) {
            items = emptyList()
            releaseTransport()
            mutableState.value = RecordingPlaybackState(
                sessionId = session.id,
                phase = RecordingPlaybackPhase.Failed,
                totalSamples = session.samples,
                rate = current.rate,
                problem = PLAYBACK_FAILED,
            )
            return false
        }
        val totalSamples = nextItems.last().endSamples
        val startSamples = (current.pendingPositions[session.id] ?: 0L)
            .coerceIn(0L, totalSamples)
        val startIndex = nextItems.indexOfLast { startSamples >= it.startSamples }
        val startLocal = startSamples - nextItems[startIndex].startSamples
        val pendingPositions = current.pendingPositions - session.id
        releaseTransport()
        items = nextItems
        chunkIndex = startIndex
        prepared = false
        pendingAutoPlay = true
        if (startSamples > 0L) armSeekGuard(startSamples) else seekGuardSamples = null
        mutableState.value = RecordingPlaybackState(
            sessionId = session.id,
            phase = RecordingPlaybackPhase.Preparing,
            positionSamples = startSamples,
            totalSamples = totalSamples,
            rate = DEFAULT_RATE,
            chunkIndex = startIndex,
            chunkCount = nextItems.size,
            pendingPositions = pendingPositions,
        )
        loadCurrent(startLocal)
        return mutableState.value.phase != RecordingPlaybackPhase.Failed
    }

    fun toggle(session: RecordingSession, files: List<File>, captureActive: Boolean = false): Boolean {
        if (captureActive) return false
        val current = mutableState.value
        if (current.sessionId == session.id && current.active) {
            return when (current.phase) {
                RecordingPlaybackPhase.Playing -> pause()
                RecordingPlaybackPhase.Paused -> resume()
                RecordingPlaybackPhase.Preparing -> pause()
                else -> true
            }
        }
        return play(session, files)
    }

    /** Seeks within the selected recording and starts playback from that sample position. */
    fun playFrom(
        session: RecordingSession,
        files: List<File>,
        samples: Long,
        captureActive: Boolean = false,
    ): Boolean {
        if (captureActive || samples < 0L || samples >= session.samples) return false
        val current = mutableState.value
        if (current.sessionId == session.id && current.active) {
            if (!seekActiveTo(samples)) return false
            return if (mutableState.value.phase == RecordingPlaybackPhase.Paused) {
                resume(captureActive)
            } else {
                mutableState.value.phase != RecordingPlaybackPhase.Failed
            }
        }
        if (!seekTo(session, samples)) return false
        return play(session, files, captureActive)
    }

    fun pause(): Boolean {
        val current = mutableState.value
        if (!current.active) return false
        val position = publishedPosition()
        pendingAutoPlay = false
        transport?.pause()
        mutableState.value = current.copy(
            phase = RecordingPlaybackPhase.Paused,
            positionSamples = position,
        )
        return true
    }

    fun resume(captureActive: Boolean = false): Boolean {
        if (captureActive) return false
        val current = mutableState.value
        if (current.phase != RecordingPlaybackPhase.Paused) return false
        val item = items.getOrNull(chunkIndex) ?: return false
        val local = (current.positionSamples - item.startSamples).coerceIn(0L, item.chunk.samples)
        val activeTransport = transport
        if (activeTransport != null && prepared) {
            if (local > 0L) armSeekGuard(current.positionSamples)
            activeTransport.seekTo(local)
            activeTransport.play(current.rate)
            mutableState.value = current.copy(phase = RecordingPlaybackPhase.Playing)
            return true
        }
        pendingAutoPlay = true
        if (local > 0L) armSeekGuard(current.positionSamples) else seekGuardSamples = null
        mutableState.value = current.copy(phase = RecordingPlaybackPhase.Preparing)
        loadCurrent(local)
        return mutableState.value.phase != RecordingPlaybackPhase.Failed
    }

    fun seekTo(session: RecordingSession, samples: Long): Boolean {
        val current = mutableState.value
        if (current.sessionId == session.id && current.active) return seekActiveTo(samples)
        if (current.sessionId == session.id && !current.active) {
            val total = current.totalSamples.takeIf { it > 0L } ?: session.samples
            val target = samples.coerceIn(0L, total)
            val targetIndex = if (items.isEmpty()) {
                current.chunkIndex
            } else {
                items.indexOfLast { target >= it.startSamples }
            }
            pendingAutoPlay = false
            seekGuardSamples = null
            mutableState.value = current.copy(
                positionSamples = target,
                chunkIndex = targetIndex,
                pendingPositions = current.pendingPositions + (session.id to target),
            )
            return true
        }
        if (session.samples <= 0L) return false
        val target = samples.coerceIn(0L, session.samples)
        mutableState.value = current.copy(
            pendingPositions = current.pendingPositions + (session.id to target),
        )
        return true
    }

    private fun seekActiveTo(samples: Long): Boolean {
        val current = mutableState.value
        if (!current.active || items.isEmpty() || current.totalSamples <= 0L) return false
        val target = samples.coerceIn(0L, current.totalSamples)
        seekGuardSamples = target
        seekGuardUntilMillis = clock() + SEEK_GUARD_MILLIS
        if (target >= current.totalSamples) {
            releaseTransport()
            pendingAutoPlay = false
            chunkIndex = items.lastIndex
            mutableState.value = current.copy(
                phase = when (current.phase) {
                    RecordingPlaybackPhase.Playing,
                    RecordingPlaybackPhase.Preparing -> RecordingPlaybackPhase.Ended
                    else -> current.phase
                },
                positionSamples = current.totalSamples,
                chunkIndex = chunkIndex,
            )
            return true
        }
        val targetIndex = items.indexOfLast { target >= it.startSamples }
        val item = items[targetIndex]
        val local = target - item.startSamples
        val activeTransport = transport
        if (targetIndex == chunkIndex && activeTransport != null && prepared) {
            activeTransport.seekTo(local)
            mutableState.value = current.copy(positionSamples = target, chunkIndex = targetIndex)
            return true
        }
        val wasPlaying = current.phase == RecordingPlaybackPhase.Playing ||
            current.phase == RecordingPlaybackPhase.Preparing
        activeTransport?.pause()
        releaseTransport()
        chunkIndex = targetIndex
        pendingAutoPlay = wasPlaying
        mutableState.value = current.copy(
            positionSamples = target,
            chunkIndex = targetIndex,
        )
        loadCurrent(local)
        return mutableState.value.phase != RecordingPlaybackPhase.Failed
    }

    fun setRate(rate: Float): Boolean {
        if (rate !in SUPPORTED_RATES) return false
        val current = mutableState.value
        if (current.phase == RecordingPlaybackPhase.Playing) transport?.setRate(rate)
        mutableState.value = current.copy(rate = rate)
        return true
    }

    fun tick() {
        val current = mutableState.value
        if (current.phase != RecordingPlaybackPhase.Playing || !prepared) return
        val item = items.getOrNull(chunkIndex) ?: return
        val activeTransport = transport ?: return
        val local = activeTransport.positionSamples().coerceIn(0L, item.chunk.samples)
        val guard = seekGuardSamples
        if (guard != null) {
            if (clock() >= seekGuardUntilMillis) {
                seekGuardSamples = null
            } else {
                val targetLocal = (guard - item.startSamples).coerceIn(0L, item.chunk.samples)
                if (abs(local - targetLocal) > SEEK_GUARD_TOLERANCE) return
                seekGuardSamples = null
            }
        }
        if (item.chunk.samples > 0L && local >= item.chunk.samples) {
            advanceChunk()
            return
        }
        val published = item.startSamples + local
        if (published != current.positionSamples) {
            mutableState.value = current.copy(positionSamples = published)
        }
    }

    fun stop() {
        items = emptyList()
        chunkIndex = 0
        pendingAutoPlay = false
        seekGuardSamples = null
        releaseTransport()
        mutableState.value = RecordingPlaybackState(rate = mutableState.value.rate)
    }

    fun onCaptureActive() {
        stop()
    }

    override fun onPrepared(transport: RecordingPlaybackTransport) {
        if (transport !== this.transport) return
        prepared = true
        val current = mutableState.value
        if (!current.active || current.phase == RecordingPlaybackPhase.Paused) return
        if (current.phase == RecordingPlaybackPhase.Preparing || pendingAutoPlay) {
            pendingAutoPlay = false
            try {
                transport.play(mutableState.value.rate)
            } catch (_: Exception) {
                failTransport()
                return
            }
            if (mutableState.value.phase == RecordingPlaybackPhase.Preparing) {
                mutableState.value = mutableState.value.copy(phase = RecordingPlaybackPhase.Playing)
            }
        }
    }

    override fun onCompleted(transport: RecordingPlaybackTransport) {
        if (transport !== this.transport) return
        if (mutableState.value.phase == RecordingPlaybackPhase.Paused) return
        advanceChunk()
    }

    override fun onError(transport: RecordingPlaybackTransport) {
        if (transport !== this.transport) return
        failTransport()
    }

    private fun advanceChunk() {
        val current = mutableState.value
        if (chunkIndex + 1 >= items.size) {
            releaseTransport()
            pendingAutoPlay = false
            seekGuardSamples = null
            mutableState.value = current.copy(
                phase = RecordingPlaybackPhase.Ended,
                positionSamples = current.totalSamples,
                chunkIndex = items.lastIndex.coerceAtLeast(0),
            )
            return
        }
        chunkIndex++
        val next = items[chunkIndex]
        prepared = false
        pendingAutoPlay = current.phase != RecordingPlaybackPhase.Paused
        seekGuardSamples = null
        mutableState.value = current.copy(
            positionSamples = next.startSamples,
            chunkIndex = chunkIndex,
        )
        loadCurrent(0L)
    }

    private fun loadCurrent(startSamples: Long) {
        val item = items.getOrNull(chunkIndex) ?: return
        releaseTransport()
        val next = try {
            transportFactory(this)
        } catch (_: Exception) {
            failTransport()
            return
        }
        transport = next
        try {
            next.load(item.file, startSamples, item.chunk.samples, mutableState.value.rate)
        } catch (_: Exception) {
            failTransport()
        }
    }

    private fun publishedPosition(): Long {
        val current = mutableState.value
        val guard = seekGuardSamples
        if (guard != null && clock() < seekGuardUntilMillis) return guard
        if (current.phase == RecordingPlaybackPhase.Preparing || !prepared) return current.positionSamples
        val item = items.getOrNull(chunkIndex) ?: return current.positionSamples
        val local = transport?.positionSamples()?.coerceIn(0L, item.chunk.samples)
            ?: return current.positionSamples
        return item.startSamples + local
    }

    private fun buildItems(session: RecordingSession, files: List<File>): List<PlaybackItem>? {
        val byName = files.associateBy { it.name }
        val audible = session.chunks
            .filter { it.samples > 0L }
            .sortedWith(compareBy({ it.segment }, { it.index }))
        if (audible.isEmpty()) return null
        var start = 0L
        val built = ArrayList<PlaybackItem>(audible.size)
        for (chunk in audible) {
            val file = byName[chunk.fileName] ?: return null
            built += PlaybackItem(chunk, file, start)
            start += chunk.samples
        }
        return built
    }

    private fun failTransport() {
        pendingAutoPlay = false
        seekGuardSamples = null
        releaseTransport()
        mutableState.value = mutableState.value.copy(
            phase = RecordingPlaybackPhase.Failed,
            problem = PLAYBACK_FAILED,
        )
    }

    private fun releaseTransport() {
        transport?.release()
        transport = null
        prepared = false
    }

    private fun armSeekGuard(samples: Long) {
        seekGuardSamples = samples
        seekGuardUntilMillis = clock() + SEEK_GUARD_MILLIS
    }

    companion object {
        private const val SEEK_GUARD_MILLIS = 500L
        private const val SEEK_GUARD_TOLERANCE = 800L
        private const val PLAYBACK_FAILED = "录音回放失败，原材料保留"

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
