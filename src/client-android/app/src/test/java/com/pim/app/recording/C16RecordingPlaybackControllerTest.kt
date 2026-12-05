package com.pim.app.recording

import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class C16RecordingPlaybackControllerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class ManualClock(var nowMillis: Long = 0L) {
        fun advance(millis: Long) {
            nowMillis += millis
        }
    }

    private class FakeTransport(
        private val clock: ManualClock,
        private val listener: RecordingPlaybackTransport.Listener,
    ) : RecordingPlaybackTransport {
        var file: File? = null
            private set
        var startSamples: Long = 0L
            private set
        var chunkSamples: Long = 0L
            private set
        var rate: Float = RecordingPlaybackController.DEFAULT_RATE
            private set
        var playing: Boolean = false
            private set
        var released: Boolean = false
            private set
        var lastSeekSamples: Long? = null
            private set
        var pauseCalls: Int = 0
            private set
        private var baseSamples: Long = 0L
        private var baseAtMillis: Long = 0L

        override fun load(file: File, startSamples: Long, totalSamples: Long, rate: Float) {
            this.file = file
            this.startSamples = startSamples
            chunkSamples = totalSamples
            this.rate = rate
            baseSamples = startSamples
            baseAtMillis = clock.nowMillis
            playing = false
            released = false
            listener.onPrepared(this)
        }

        override fun play() {
            baseSamples = audibleSamples()
            baseAtMillis = clock.nowMillis
            playing = true
        }

        override fun pause() {
            baseSamples = audibleSamples()
            baseAtMillis = clock.nowMillis
            playing = false
            pauseCalls++
        }

        override fun seekTo(samples: Long) {
            baseSamples = samples.coerceIn(0L, chunkSamples)
            baseAtMillis = clock.nowMillis
            lastSeekSamples = baseSamples
        }

        override fun setRate(rate: Float) {
            baseSamples = audibleSamples()
            baseAtMillis = clock.nowMillis
            this.rate = rate
        }

        override fun positionSamples(): Long = audibleSamples()

        override fun release() {
            playing = false
            released = true
        }

        private fun audibleSamples(): Long {
            val elapsed = (clock.nowMillis - baseAtMillis).coerceAtLeast(0L)
            val advance = (elapsed.toDouble() * RecordingPolicy.SAMPLE_RATE / 1000.0 * rate).toLong()
            return (baseSamples + advance).coerceIn(0L, chunkSamples)
        }
    }

    private class Harness {
        val clock = ManualClock()
        val transports = mutableListOf<FakeTransport>()
        val controller = RecordingPlaybackController(
            transportFactory = { listener ->
                FakeTransport(clock, listener).also { transports += it }
            },
            clock = { clock.nowMillis },
        )
    }

    private fun session(chunks: List<Long>, id: String = UUID.randomUUID().toString()): RecordingSession =
        RecordingSession(
            id = id,
            createdAtMillis = 1L,
            phase = RecordingPhase.Completed,
            currentSegment = 1,
            chunks = chunks.mapIndexed { index, samples -> RecordingChunk(1, index + 1, samples) },
        )

    private fun files(session: RecordingSession): List<File> {
        val directory = folder.newFolder()
        return session.chunks.map { chunk ->
            File(directory, chunk.fileName).apply { writeBytes(byteArrayOf(0)) }
        }
    }

    @Test
    fun c16SavedRecordingUsesOneSessionPlayerAcrossInternalWavChunks() {
        val harness = Harness()
        val session = session(listOf(16_000L, 8_000L))

        assertTrue(harness.controller.play(session, files(session)))

        var state = harness.controller.state.value
        assertEquals(session.id, state.sessionId)
        assertEquals(RecordingPlaybackPhase.Playing, state.phase)
        assertEquals(24_000L, state.totalSamples)
        assertEquals(1_500L, state.durationMillis)
        assertEquals(2, state.chunkCount)
        assertEquals(0, state.chunkIndex)
        assertEquals(1, harness.transports.size)
        assertEquals(1, harness.transports.count { !it.released })

        harness.clock.advance(1_000L)
        harness.controller.tick()

        state = harness.controller.state.value
        assertEquals(session.id, state.sessionId)
        assertEquals(RecordingPlaybackPhase.Playing, state.phase)
        assertEquals(24_000L, state.totalSamples)
        assertEquals(1, state.chunkIndex)
        assertEquals(16_000L, state.positionSamples)
        assertEquals(1, harness.transports.count { !it.released })
    }

    @Test
    fun c16PlayPauseFreezesAndResumesThePublishedTimeline() {
        val harness = Harness()
        val session = session(listOf(48_000L))
        assertTrue(harness.controller.play(session, files(session)))

        harness.clock.advance(1_000L)
        harness.controller.tick()
        assertEquals(16_000L, harness.controller.state.value.positionSamples)

        assertTrue(harness.controller.pause())
        val frozen = harness.controller.state.value.positionSamples
        val total = harness.controller.state.value.totalSamples
        assertEquals(RecordingPlaybackPhase.Paused, harness.controller.state.value.phase)
        assertEquals(16_000L, frozen)

        harness.clock.advance(2_000L)
        harness.controller.tick()
        assertEquals(frozen, harness.controller.state.value.positionSamples)
        assertEquals(total, harness.controller.state.value.totalSamples)

        assertTrue(harness.controller.resume())
        assertEquals(RecordingPlaybackPhase.Playing, harness.controller.state.value.phase)
        harness.clock.advance(500L)
        harness.controller.tick()
        assertEquals(frozen + 8_000L, harness.controller.state.value.positionSamples)
    }

    @Test
    fun c16WaveformSeekPublishesAndUsesTheRequestedPosition() {
        val harness = Harness()
        val session = session(listOf(60_000L, 40_000L))
        assertTrue(harness.controller.play(session, files(session)))

        var state = harness.controller.state.value
        assertEquals(0L, state.seekableMillis.first)
        assertEquals(6_250L, state.seekableMillis.last)
        assertEquals(100_000L, state.totalSamples)
        assertTrue(state.positionSamples in 0L..state.totalSamples)
        assertTrue(state.progress in 0f..1f)

        assertTrue(harness.controller.seekTo(72_000L))
        state = harness.controller.state.value
        assertEquals(RecordingPlaybackPhase.Playing, state.phase)
        assertEquals(72_000L, state.positionSamples)
        assertEquals(1, state.chunkIndex)
        val secondChunkTransport = harness.transports.last()
        assertEquals(12_000L, secondChunkTransport.startSamples)
        assertEquals(12_000L, secondChunkTransport.positionSamples())

        harness.controller.tick()
        assertEquals(72_000L, harness.controller.state.value.positionSamples)

        assertTrue(harness.controller.pause())
        assertTrue(harness.controller.seekTo(90_000L))
        state = harness.controller.state.value
        assertEquals(RecordingPlaybackPhase.Paused, state.phase)
        assertEquals(90_000L, state.positionSamples)
        assertEquals(30_000L, secondChunkTransport.positionSamples())
        assertEquals(30_000L, secondChunkTransport.lastSeekSamples)
    }

    @Test
    fun c16RateMenuDefaultsToOneAndExposesOnlyConfirmedRates() {
        val harness = Harness()
        assertEquals(1f, harness.controller.state.value.rate)
        assertEquals(
            listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f),
            RecordingPlaybackController.SUPPORTED_RATES,
        )
        assertEquals(
            listOf("0.5×", "0.75×", "1×", "1.25×", "1.5×", "1.75×", "2×"),
            RecordingPlaybackController.SUPPORTED_RATES.map(RecordingPlaybackController::rateLabel),
        )

        val session = session(listOf(16_000L, 16_000L))
        assertTrue(harness.controller.play(session, files(session)))
        assertTrue(harness.controller.setRate(1.5f))
        assertEquals(1.5f, harness.controller.state.value.rate)
        assertEquals(1.5f, harness.transports.last().rate)

        harness.clock.advance(1_000L)
        harness.controller.tick()
        assertEquals(1, harness.controller.state.value.chunkIndex)
        assertEquals(1.5f, harness.controller.state.value.rate)
        assertEquals(1.5f, harness.transports.last().rate)
        assertFalse(harness.controller.setRate(3f))
    }

    @Test
    fun c16StartingAnotherRecordingStopsTheFirstAndKeepsOneActivePlayer() {
        val harness = Harness()
        val first = session(listOf(32_000L))
        val second = session(listOf(32_000L))

        assertTrue(harness.controller.play(first, files(first)))
        harness.clock.advance(500L)
        harness.controller.tick()
        val firstTransport = harness.transports.single()
        assertTrue(firstTransport.playing)

        assertTrue(harness.controller.play(second, files(second)))
        assertEquals(second.id, harness.controller.state.value.sessionId)
        assertTrue(firstTransport.released)
        assertFalse(firstTransport.playing)
        assertTrue(harness.transports.last().playing)
        assertEquals(1, harness.transports.count { it.playing })

        assertTrue(harness.controller.play(first, files(first)))
        assertEquals(first.id, harness.controller.state.value.sessionId)
        assertEquals(1, harness.transports.count { it.playing })
        assertEquals(3, harness.transports.size)
    }

    @Test
    fun c16SavedPlaybackIsDisabledDuringCaptureAndDoesNotChangeRecordingState() {
        val harness = Harness()
        val session = session(listOf(16_000L))
        val recording = RecordingState(
            session = session.copy(phase = RecordingPhase.Recording),
            initialized = true,
        )
        val snapshot = recording.copy()

        assertTrue(RecordingPlaybackController.captureActive(recording))
        assertFalse(harness.controller.play(session, files(session), captureActive = true))
        assertEquals(RecordingPlaybackPhase.Idle, harness.controller.state.value.phase)
        assertTrue(harness.transports.isEmpty())
        assertEquals(snapshot, recording)

        assertTrue(harness.controller.play(session, files(session), captureActive = false))
        assertTrue(harness.controller.state.value.playing)
        harness.controller.onCaptureActive()
        assertEquals(RecordingPlaybackPhase.Idle, harness.controller.state.value.phase)
        assertTrue(harness.transports.all { it.released })

        assertEquals(snapshot, recording)
        assertEquals(session.id, recording.session?.id)
        assertEquals(session.chunks, recording.session?.chunks)
        assertEquals(RecordingPhase.Recording, recording.session?.phase)
        assertEquals(session.durationMillis, recording.session?.durationMillis)
        assertNull(recording.session?.problem)
        assertFalse(RecordingPlaybackController.captureActive(
            recording.copy(session = session.copy(phase = RecordingPhase.Paused)),
        ))
    }
}
