package com.pim.app.recording

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.SystemClock
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.fetchSemanticsNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.notes.NoteRecordingsSheet
import com.pim.app.ui.theme.PimTheme
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class C16RecordingPlaybackMediaTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = File(context.cacheDir, "c16-playback-${UUID.randomUUID()}").apply {
            check(mkdirs())
        }
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun c16FixedFixtureUsesOneSessionPlayerAndRealMediaPlayPauseSeekRate() {
        val session = fixtureSession()
        val files = fixtureFiles(session)
        val transports = mutableListOf<TestMediaPlayerTransport>()
        val controller = RecordingPlaybackController(
            transportFactory = { listener ->
                TestMediaPlayerTransport(listener).also { transports += it }
            },
            clock = { SystemClock.elapsedRealtime() },
        )

        compose.setContent {
            val playback by controller.state.collectAsState()
            LaunchedEffect(playback.playing) {
                while (controller.state.value.playing) {
                    controller.tick()
                    delay(50)
                }
            }
            PimTheme {
                NoteRecordingsSheet(
                    sessions = listOf(session),
                    recording = RecordingState(),
                    playing = null,
                    onDismiss = {},
                    onPlay = { _, _ -> },
                    onPauseResume = {},
                    onStop = {},
                    playback = playback,
                    onPlaybackToggle = { controller.toggle(it, files) },
                    onPlaybackSeek = controller::seekTo,
                    onPlaybackRate = controller::setRate,
                    recordingAudioFiles = { files },
                )
            }
        }

        val id = session.id
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("c16-playback-player-$id").fetchSemanticsNodes().size == 1
        }
        compose.onAllNodesWithTag("c16-playback-player-$id").assertCountEquals(1)
        compose.onNodeWithTag("c16-playback-progress-$id").assertExists()
        compose.onNodeWithTag("c16-playback-waveform-$id").assertExists()
        compose.onAllNodesWithText("同一录音内部第 1 段", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("同一录音内部第 2 段", substring = true).assertCountEquals(0)

        compose.onNodeWithTag("c16-playback-toggle-$id").performClick()
        compose.waitUntil(15_000) {
            controller.state.value.playing && controller.state.value.positionSamples > 1_000L
        }
        assertEquals(128_000L, controller.state.value.totalSamples)
        assertEquals(2, controller.state.value.chunkCount)

        compose.onNodeWithTag("c16-playback-toggle-$id").performClick()
        compose.waitUntil(5_000) { controller.state.value.phase == RecordingPlaybackPhase.Paused }
        val frozen = controller.state.value.positionSamples
        val frozenTotal = controller.state.value.totalSamples
        val stableUntil = SystemClock.elapsedRealtime() + 700L
        compose.waitUntil(2_000) { SystemClock.elapsedRealtime() >= stableUntil }
        assertEquals(frozen, controller.state.value.positionSamples)
        assertEquals(frozenTotal, controller.state.value.totalSamples)
        assertTrue(transports.any { it.pauseCalls > 0 })

        val progress = compose.onNodeWithTag("c16-playback-progress-$id")
        val range = progress.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(0f, range.range.start, 1f)
        assertEquals(session.durationMillis.toFloat(), range.range.end, 2f)
        assertEquals((frozen * 1000.0 / RecordingPolicy.SAMPLE_RATE).toFloat(), range.current, 40f)

        val pausedTransport = transports.last()
        progress.performSemanticsAction(SemanticsActions.SetProgress) { it(2_500f) }
        compose.waitUntil(5_000) {
            controller.state.value.phase == RecordingPlaybackPhase.Paused &&
                abs(controller.state.value.positionSamples - 40_000L) < 2_000L
        }
        assertTrue(abs(controller.state.value.positionSamples - 40_000L) < 2_000L)
        assertEquals(RecordingPlaybackPhase.Paused, controller.state.value.phase)
        compose.waitUntil(5_000) { abs(pausedTransport.mediaPositionSamples() - 40_000L) < 2_000L }
        assertTrue(pausedTransport.lastSeekSamples >= 38_000L)

        compose.onNodeWithTag("c16-playback-rate-$id").assertTextContains("1×")
        compose.onNodeWithTag("c16-playback-rate-$id").performClick()
        listOf("0.5", "0.75", "1.0", "1.25", "1.5", "1.75", "2.0").forEach { rate ->
            compose.onNodeWithTag("c16-playback-rate-option-$rate").assertExists()
        }
        compose.onNodeWithTag("c16-playback-rate-option-2.0").performClick()
        compose.waitUntil(5_000) { controller.state.value.rate == 2f }
        compose.waitUntil(5_000) { transports.last().appliedSpeed == 2f }

        compose.onNodeWithTag("c16-playback-toggle-$id").performClick()
        compose.waitUntil(5_000) { controller.state.value.playing }
        assertTrue(controller.state.value.positionSamples >= 38_000L)
        compose.waitUntil(10_000) { controller.state.value.chunkIndex == 1 }
        assertEquals(session.id, controller.state.value.sessionId)
        assertEquals(2, controller.state.value.chunkCount)
        assertEquals(2f, controller.state.value.rate)
        assertTrue(controller.state.value.positionSamples >= 64_000L)
        compose.onAllNodesWithTag("c16-playback-player-$id").assertCountEquals(1)

        progress.performSemanticsAction(SemanticsActions.SetProgress) { it(6_000f) }
        compose.waitUntil(5_000) { controller.state.value.positionSamples >= 95_000L }
        compose.waitUntil(5_000) { transports.last().lastSeekSamples >= 30_000L }
    }

    private fun fixtureSession(): RecordingSession {
        val samples = 4L * RecordingPolicy.SAMPLE_RATE
        return RecordingSession(
            id = UUID.randomUUID().toString(),
            createdAtMillis = 1L,
            phase = RecordingPhase.Completed,
            currentSegment = 1,
            chunks = listOf(
                RecordingChunk(1, 1, samples),
                RecordingChunk(1, 2, samples),
            ),
        )
    }

    private fun fixtureFiles(session: RecordingSession): List<File> {
        val fixture = context.assets.open("recording/c16-playback-fixture.wav").use { it.readBytes() }
        return session.chunks.map { chunk ->
            File(directory, chunk.fileName).apply { writeBytes(fixture) }
        }
    }

    private class TestMediaPlayerTransport(
        private val listener: RecordingPlaybackTransport.Listener,
    ) : RecordingPlaybackTransport {
        private var player: MediaPlayer? = null
        private var prepared = false
        private var rate = RecordingPlaybackController.DEFAULT_RATE

        var lastSeekSamples: Long = 0L
            private set
        var pauseCalls: Int = 0
            private set
        val appliedSpeed: Float?
            get() = runCatching { player?.playbackParams?.speed }.getOrNull()

        override fun load(file: File, startSamples: Long, totalSamples: Long, rate: Float) {
            release()
            this.rate = rate
            lastSeekSamples = startSamples
            val media = MediaPlayer()
            player = media
            try {
                media.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                media.setDataSource(file.absolutePath)
                media.setOnPreparedListener { ready ->
                    if (ready !== player) return@setOnPreparedListener
                    prepared = true
                    runCatching { ready.setPlaybackParams(PlaybackParams().setSpeed(rate).setPitch(1f)) }
                    if (startSamples > 0L) {
                        ready.seekTo(millis(startSamples), MediaPlayer.SEEK_CLOSEST)
                    }
                    listener.onPrepared(this)
                }
                media.setOnCompletionListener { done ->
                    if (done === player) listener.onCompleted(this)
                }
                media.setOnErrorListener { failed, _, _ ->
                    if (failed === player) listener.onError(this)
                    true
                }
                media.prepareAsync()
            } catch (_: Exception) {
                release()
                listener.onError(this)
            }
        }

        override fun play() {
            player?.start()
        }

        override fun pause() {
            runCatching { player?.pause() }
            pauseCalls++
        }

        override fun seekTo(samples: Long) {
            lastSeekSamples = samples
            runCatching { player?.seekTo(millis(samples), MediaPlayer.SEEK_CLOSEST) }
        }

        override fun setRate(rate: Float) {
            this.rate = rate
            runCatching { player?.setPlaybackParams(PlaybackParams().setSpeed(rate).setPitch(1f)) }
        }

        override fun positionSamples(): Long =
            if (prepared) (player?.currentPosition ?: 0) * RecordingPolicy.SAMPLE_RATE / 1000L else 0L

        fun mediaPositionSamples(): Long = positionSamples()

        override fun release() {
            prepared = false
            runCatching { player?.release() }
            player = null
        }

        private fun millis(samples: Long): Int =
            (samples * 1000L / RecordingPolicy.SAMPLE_RATE).toInt()
    }
}
