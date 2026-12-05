package com.pim.app.recording

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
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

    private val workContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val assetContext: Context
        get() = InstrumentationRegistry.getInstrumentation().context
    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = File(workContext.cacheDir, "c16-playback-${UUID.randomUUID()}").apply {
            check(mkdirs())
        }
    }

    @After
    fun tearDown() {
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    @Test
    fun c16FixedFixtureUsesOneSessionPlayerAndRealMediaPlayPauseSeekRate() {
        val session = fixtureSession()
        val files = fixtureFiles(session)
        val transports = mutableListOf<MediaPlayerRecordingPlaybackTransport>()
        val controller = RecordingPlaybackController(
            transportFactory = { listener ->
                MediaPlayerRecordingPlaybackTransport(listener).also { transports += it }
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
                    onDismiss = {},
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
        compose.waitForIdle()
        compose.onAllNodesWithTag("c16-playback-player-$id").assertCountEquals(1)
        compose.onAllNodesWithTag("c16-playback-progress-$id").assertCountEquals(1)
        compose.onAllNodesWithTag("c16-playback-waveform-$id").assertCountEquals(1)
        compose.onAllNodesWithText("同一录音内部第 1 段", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("同一录音内部第 2 段", substring = true).assertCountEquals(0)

        compose.onNodeWithTag("c16-playback-toggle-$id").performScrollTo().performClick()
        compose.waitUntil(15_000) {
            controller.state.value.playing && controller.state.value.positionSamples > 1_000L
        }
        assertEquals(128_000L, controller.state.value.totalSamples)
        assertEquals(2, controller.state.value.chunkCount)

        compose.onNodeWithTag("c16-playback-toggle-$id").performScrollTo().performClick()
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
        assertEquals(session.durationMillis.toFloat(), range.range.endInclusive, 2f)
        assertEquals((frozen * 1000.0 / RecordingPolicy.SAMPLE_RATE).toFloat(), range.current, 40f)

        val pausedTransport = transports.last()
        progress.performSemanticsAction(SemanticsActions.SetProgress) { it(2_500f) }
        compose.waitUntil(5_000) {
            controller.state.value.phase == RecordingPlaybackPhase.Paused &&
                abs(controller.state.value.positionSamples - 40_000L) < 2_000L
        }
        assertTrue(abs(controller.state.value.positionSamples - 40_000L) < 2_000L)
        assertEquals(RecordingPlaybackPhase.Paused, controller.state.value.phase)
        compose.waitUntil(5_000) { abs(pausedTransport.positionSamples() - 40_000L) < 2_000L }
        assertTrue(pausedTransport.lastSeekSamples >= 38_000L)

        compose.onNodeWithTag("c16-playback-rate-$id").assertTextContains("1×")
        compose.onNodeWithTag("c16-playback-rate-$id").performScrollTo().performClick()
        listOf("0.5", "0.75", "1.0", "1.25", "1.5", "1.75", "2.0").forEach { rate ->
            compose.onAllNodesWithTag("c16-playback-rate-option-$rate").assertCountEquals(1)
        }
        compose.onNodeWithTag("c16-playback-rate-option-2.0").performScrollTo().performClick()
        compose.waitUntil(5_000) { controller.state.value.rate == 2f }
        compose.waitUntil(5_000) { transports.last().appliedSpeed == 2f }

        compose.onNodeWithTag("c16-playback-toggle-$id").performScrollTo().performClick()
        compose.waitUntil(5_000) { controller.state.value.playing }
        assertTrue(controller.state.value.positionSamples >= 38_000L)
        compose.waitUntil(10_000) { controller.state.value.chunkIndex == 1 }
        assertEquals(session.id, controller.state.value.sessionId)
        assertEquals(2, controller.state.value.chunkCount)
        assertEquals(2f, controller.state.value.rate)
        assertTrue(controller.state.value.positionSamples >= 64_000L)
        compose.onAllNodesWithTag("c16-playback-player-$id").assertCountEquals(1)

        compose.onNodeWithTag("c16-playback-toggle-$id").performScrollTo().performClick()
        compose.waitUntil(5_000) { controller.state.value.phase == RecordingPlaybackPhase.Paused }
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
        val fixture = assetContext.assets.open("recording/c16-playback-fixture.wav").use { it.readBytes() }
        return session.chunks.map { chunk ->
            File(directory, chunk.fileName).apply { writeBytes(fixture) }
        }
    }

}
