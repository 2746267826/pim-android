package com.pim.app.notes

import android.Manifest
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.app.recording.RecordingController
import com.pim.app.recording.RecordingFormat
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.validateRecordingAudio
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * C22 process-death evidence, split into two instrumentation runs because `am force-stop` kills
 * the instrumentation process too. The isolated workflow runs the seed phase, force-stops the app,
 * then runs the recovery phase in a fresh Android process.
 *
 * Stable CI skips both methods unless the harness supplies `phase2C22Phase`, so these cases can
 * never claim recovery evidence from an ordinary in-process run.
 */
class NativeNoteC22ProcessDeathTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(GrantPermissionRule.grant(
        *(if (android.os.Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            arrayOf(Manifest.permission.RECORD_AUDIO)
        })
    )).around(compose)
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = compose.activity.applicationContext
    private var editor: NativeNotesActivity? = null

    private fun requirePhase(expected: String) {
        val phase = InstrumentationRegistry.getArguments().getString("phase2C22Phase")
        assumeTrue("C22 phase '$expected' was not requested (got $phase)", phase == expected)
    }

    private fun markerFile() = File(context.noBackupFilesDir, "phase2-c22/process-death.json")

    @Test fun seedRecordingThenLeaveItActiveForARealForceStop() {
        requirePhase("seed")
        val json = Json { prettyPrint = true }
        markerFile().delete()

        showNotesTab()
        compose.onNodeWithTag("notes-create").performClick()
        val activity = awaitEditor()
        compose.waitUntil(10_000) { activity.model.selectedId.value != null }
        val noteId = checkNotNull(activity.model.selectedId.value)
        val title = "C22 真实进程终止恢复"
        compose.runOnUiThread { activity.model.notes.update(noteId) { it.withTitle(title) } }
        compose.waitUntil(10_000) {
            activity.model.notes.state.value.documents[noteId]?.title == title &&
                activity.model.notes.state.value.savedRevisions[noteId] ==
                activity.model.notes.state.value.documents.getValue(noteId).revision
        }

        val repository = activity.model.recordings
        compose.runOnUiThread { repository.start(noteId) }
        compose.waitUntil(10_000) {
            repository.state.value.session?.let { it.noteId == noteId && it.active } == true
        }
        compose.runOnUiThread {
            repository.append(ShortArray(SAMPLE_RATE) { (it * 31 % 251).toShort() }, SAMPLE_RATE)
        }
        compose.waitUntil(10_000) { repository.state.value.session?.samples == SAMPLE_RATE.toLong() }
        val session = requireNotNull(repository.state.value.session)
        assertEquals(RecordingPhase.Recording, session.phase)
        assertEquals(noteId, session.noteId)
        assertEquals(SAMPLE_RATE.toLong(), session.samples)
        val chunk = session.chunks.single()
        val audio = File(
            File(context.noBackupFilesDir, "recordings"),
            "${session.id}/${chunk.fileName}",
        )
        val seedAudio = if (chunk.format == RecordingFormat.Opus) {
            File(audio.path + ".partial")
        } else {
            audio
        }
        assertTrue("Seed audio must exist before the real process stop", seedAudio.isFile)
        assertTrue("Seed audio must contain durable bytes", seedAudio.length() > 0L)
        if (chunk.format == RecordingFormat.Wav) {
            assertEquals(44L + SAMPLE_RATE * 2L, seedAudio.length())
            assertPlayable(seedAudio, chunk.format)
        }
        val seed = buildJsonObject {
            put("noteId", noteId)
            put("title", title)
            put("sessionId", session.id)
            put("pid", android.os.Process.myPid())
            put("createdAtMillis", session.createdAtMillis)
            put("samples", session.samples)
            put("fileName", chunk.fileName)
            put("format", chunk.format.name)
            put("audioSha256", if (chunk.format == RecordingFormat.Wav) sha256(seedAudio.readBytes()) else "")
            put("audioBytes", seedAudio.length())
        }
        markerFile().parentFile?.mkdirs()
        markerFile().writeText(json.encodeToString(JsonObject.serializer(), seed))
        println("C22 seed ready for force-stop: ${markerFile().absolutePath} $seed")
        // Keep the app process in the active Recording state until the runner force-stops it.
        android.os.SystemClock.sleep(120_000)
    }

    @Test fun realProcessStopRecoversTheSameNoteSessionAudioAndCanContinue() {
        requirePhase("recover")
        val marker = markerFile()
        assertTrue("Run the seed phase first: ${marker.absolutePath}", marker.isFile)
        val seed = Json.parseToJsonElement(marker.readText()).jsonObject
        val noteId = seed.getValue("noteId").jsonPrimitive.content
        val sessionId = seed.getValue("sessionId").jsonPrimitive.content
        val title = seed.getValue("title").jsonPrimitive.content
        val samplesBefore = seed.getValue("samples").jsonPrimitive.long
        val seedAudioHash = seed.getValue("audioSha256").jsonPrimitive.content.takeIf { it.isNotEmpty() }
        val seedPid = seed.getValue("pid").jsonPrimitive.content
        assertTrue(
            "Recovery must run in a different Android process (seed pid=$seedPid)",
            android.os.Process.myPid().toString() != seedPid,
        )

        showNotesTab()
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("note-interrupted-recording-$noteId", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-library")
            .performScrollToNode(hasTestTag("note-open-$noteId"))
        compose.onNodeWithTag("note-open-$noteId")
            .assertIsDisplayed()
            .assertTextContains("录音已中断", substring = true)
        compose.onNodeWithTag("note-open-$noteId").performClick()

        val activity = awaitEditor()
        compose.waitUntil(15_000) { activity.model.selectedId.value == noteId }
        val repository = activity.model.recordings
        val recovered = compose.waitForSession(repository, sessionId)
        assertEquals(noteId, recovered.noteId)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertEquals(samplesBefore, recovered.samples)
        assertTrue("A recovered session with samples must be continuable", recovered.canContinue)
        compose.waitUntil(10_000) { activity.model.notes.state.value.documents[noteId]?.title == title }

        val recordingsRoot = File(context.noBackupFilesDir, "recordings")
        val originalChunk = recovered.chunks.single()
        val originalAudio = File(recordingsRoot, "${recovered.id}/${originalChunk.fileName}")
        assertTrue(originalAudio.isFile)
        assertTrue("Recovered audio must contain durable bytes", originalAudio.length() > 0L)
        validateRecordingAudio(originalAudio, originalChunk)
        val audioHashAfterRecovery = sha256(originalAudio.readBytes())
        seedAudioHash?.let { hash ->
            assertEquals("Recovered audio must match its pre-stop hash", hash, audioHashAfterRecovery)
        }
        assertPlayable(originalAudio, originalChunk.format)

        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithText("本篇录音").performClick()
        compose.onNodeWithTag("note-recording-status-$sessionId")
            .assertTextContains("录音已中断", substring = true)
        compose.onNodeWithTag("c16-playback-toggle-$sessionId").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithContentDescription("暂停回放").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("c16-playback-toggle-$sessionId").performClick()

        compose.onNodeWithTag("note-continue-interrupted-recording-sheet").performClick()
        compose.waitUntil(30_000) {
            repository.state.value.session?.let {
                it.id == sessionId && it.phase == RecordingPhase.Recording &&
                    it.samples >= samplesBefore + RecordingPolicy.SAMPLE_RATE / 2
            } == true
        }
        val continued = requireNotNull(repository.state.value.session)
        assertEquals(sessionId, continued.id)
        assertEquals(noteId, continued.noteId)
        assertEquals(recovered.createdAtMillis, continued.createdAtMillis)
        assertEquals(2, continued.currentSegment)
        assertTrue(continued.samples > samplesBefore)
        // A live service publishes peaks continuously, so Compose never becomes idle and a
        // semantics click cannot be dispatched. Use the same production command the button emits.
        assertNull(RecordingController.finish(context, sessionId))
        compose.waitUntil(15_000) {
            repository.state.value.session?.let { it.id == sessionId && it.phase == RecordingPhase.Completed } == true
        }
        val saved = requireNotNull(repository.state.value.session)
        assertEquals(sessionId, saved.id)
        assertEquals(noteId, saved.noteId)
        assertEquals(recovered.createdAtMillis, saved.createdAtMillis)
        assertTrue(saved.samples > samplesBefore)
        assertTrue(saved.durationMillis > recovered.durationMillis)
        assertEquals(listOf(1, 2), saved.chunks.map { it.segment }.distinct())
        assertTrue(saved.chunks.size >= 2)
        val savedOriginal = saved.chunks.first()
        assertEquals(originalChunk.fileName, savedOriginal.fileName)
        val savedOriginalAudio = File(recordingsRoot, "$sessionId/${savedOriginal.fileName}")
        assertTrue(savedOriginalAudio.isFile)
        validateRecordingAudio(savedOriginalAudio, savedOriginal)
        val savedOriginalHash = sha256(savedOriginalAudio.readBytes())
        seedAudioHash?.let { hash ->
            assertEquals("Continued session must preserve the pre-stop audio", hash, savedOriginalHash)
        }
        assertEquals(
            "Recovered audio must stay byte-stable while the session continues",
            audioHashAfterRecovery,
            savedOriginalHash,
        )
        val appended = saved.chunks.last()
        val appendedAudio = File(recordingsRoot, "$sessionId/${appended.fileName}")
        assertTrue(appendedAudio.isFile)
        assertTrue(appended.samples > 0)
        assertPlayable(appendedAudio, appended.format)
        val post = buildJsonObject {
            put("noteId", noteId)
            put("sessionId", sessionId)
            put("samplesBefore", samplesBefore)
            put("samplesAfter", saved.samples)
            put("durationMillisAfter", saved.durationMillis)
            put("recoveryPid", android.os.Process.myPid())
            put("segments", saved.chunks.map { it.segment }.distinct().joinToString(","))
            put("seedAudioSha256", seedAudioHash ?: "")
            put("originalSha256", audioHashAfterRecovery)
            put("appendedSha256", sha256(appendedAudio.readBytes()))
        }
        File(marker.parentFile, "recovered.json").writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), post))
        println("C22 recovery passed noteId=$noteId sessionId=$sessionId samples=$samplesBefore->${saved.samples} ${post}")
    }

    private fun showNotesTab() {
        compose.waitForIdle()
        if (compose.onAllNodesWithTag("notes-create").fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithTag("pim-nav-notes").performClick()
        }
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("notes-create") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitEditor(): NativeNotesActivity {
        compose.waitUntil(15_000) {
            instrumentation.runOnMainSync {
                editor = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<NativeNotesActivity>().firstOrNull()
            }
            editor != null
        }
        return checkNotNull(editor)
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.waitForSession(
        repository: com.pim.app.recording.RecordingRepository,
        sessionId: String,
    ): RecordingSession {
        waitUntil(15_000) {
            repository.state.value.archives.any { it.session?.id == sessionId }
        }
        return requireNotNull(repository.state.value.archives.first { it.session?.id == sessionId }.session)
    }

    private fun assertPlayable(file: File, recordingFormat: RecordingFormat) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            assertEquals(1, extractor.trackCount)
            val mediaFormat = extractor.getTrackFormat(0)
            val expectedSampleRate = if (recordingFormat == RecordingFormat.Opus) 48_000 else RecordingPolicy.SAMPLE_RATE
            assertEquals(expectedSampleRate, mediaFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            assertEquals(1, mediaFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            assertTrue(mediaFormat.getLong(MediaFormat.KEY_DURATION) > 0)
        } finally {
            extractor.release()
        }
        val player = MediaPlayer()
        try {
            player.setDataSource(file.absolutePath)
            player.prepare()
            assertTrue(player.duration > 0)
            player.start()
            compose.waitUntil(5_000) { player.currentPosition > 0 || !player.isPlaying }
        } finally {
            player.release()
        }
    }

    private fun sha256(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)
        .joinToString("") { "%02x".format(it) }

    companion object {
        private const val SAMPLE_RATE = 16_000
    }
}
