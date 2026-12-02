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
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.app.recording.RecordingController
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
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
    private fun savedSeedFile() = File(context.noBackupFilesDir, "phase2-c22/saved-seed.json")
    private fun savedRecoveredFile() = File(context.noBackupFilesDir, "phase2-c22/saved-recovered.json")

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
        assertTrue("Seed audio must exist before the real process stop", audio.isFile)
        assertEquals(44L + SAMPLE_RATE * 2L, audio.length())
        assertPlayable(audio)
        val seed = buildJsonObject {
            put("noteId", noteId)
            put("title", title)
            put("sessionId", session.id)
            put("pid", android.os.Process.myPid())
            put("createdAtMillis", session.createdAtMillis)
            put("samples", session.samples)
            put("fileName", chunk.fileName)
            put("audioSha256", sha256(audio.readBytes()))
            put("audioBytes", audio.length())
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
        val audioHashBefore = seed.getValue("audioSha256").jsonPrimitive.content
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
        assertEquals(audioHashBefore, sha256(originalAudio.readBytes()))
        assertPlayable(originalAudio)

        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithText("本篇录音").performClick()
        compose.onNodeWithTag("note-recording-status-$sessionId")
            .assertTextContains("录音已中断", substring = true)
        compose.onNodeWithText("同一录音内部第 1 段", substring = true).performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("停止回放").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("停止回放").performClick()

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
        assertEquals(audioHashBefore, sha256(File(recordingsRoot, "$sessionId/${savedOriginal.fileName}").readBytes()))
        val appended = saved.chunks.last()
        val appendedAudio = File(recordingsRoot, "$sessionId/${appended.fileName}")
        assertTrue(appendedAudio.isFile)
        assertTrue(appended.samples > 0)
        assertPlayable(appendedAudio)
        val post = buildJsonObject {
            put("noteId", noteId)
            put("sessionId", sessionId)
            put("samplesBefore", samplesBefore)
            put("samplesAfter", saved.samples)
            put("durationMillisAfter", saved.durationMillis)
            put("recoveryPid", android.os.Process.myPid())
            put("segments", saved.chunks.map { it.segment }.distinct().joinToString(","))
            put("originalSha256", audioHashBefore)
            put("appendedSha256", sha256(appendedAudio.readBytes()))
        }
        File(marker.parentFile, "recovered.json").writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), post))
        println("C22 recovery passed noteId=$noteId sessionId=$sessionId samples=$samplesBefore->${saved.samples} ${post}")
    }

    /**
     * e530/C22: the session already contains a formally saved original segment and the note has
     * a persisted edit clock. A same-session continuation is left active for a real force-stop.
     */
    @Test fun seedSavedOriginalThenContinueForARealForceStop() {
        requirePhase("seed-saved")
        val json = Json { prettyPrint = true }
        savedSeedFile().delete()

        showNotesTab()
        compose.onNodeWithTag("notes-create").performClick()
        val activity = awaitEditor()
        compose.waitUntil(10_000) { activity.model.selectedId.value != null }
        val noteId = checkNotNull(activity.model.selectedId.value)
        val title = "C22 已保存原片续录进程终止"
        compose.runOnUiThread { activity.model.notes.update(noteId) { it.withTitle(title) } }
        compose.waitUntil(10_000) {
            activity.model.notes.state.value.documents[noteId]?.title == title &&
                activity.model.notes.state.value.savedRevisions[noteId] ==
                activity.model.notes.state.value.documents.getValue(noteId).revision
        }
        val createdAt = checkNotNull(activity.model.notes.state.value.documents.getValue(noteId).createdAtMillis)

        val recordingStore = RecordingFileStore(File(context.noBackupFilesDir, "recordings"))
        val repository = activity.model.recordings
        compose.runOnUiThread {
            repository.start(noteId)
            repository.append(ShortArray(SAMPLE_RATE) { (it * 13 % 241).toShort() }, SAMPLE_RATE)
            repository.finish(RecordingProblem.Input)
        }
        val original = requireNotNull(repository.state.value.session)
        val originalChunk = original.chunks.single()
        val originalAudio = recordingStore.audioFile(original.id, originalChunk)
        val originalSha = sha256(originalAudio.readBytes())
        assertPlayable(originalAudio)

        finishWholeNote()
        val firstSaved = activity.model.notes.state.value.documents.getValue(noteId)
        val firstSaveAt = checkNotNull(firstSaved.lastEditedAtMillis)
        assertEquals(createdAt, firstSaved.createdAtMillis)
        assertEquals(firstSaveAt, firstSaved.materialSavedRecordings.getValue(original.id))
        assertEquals(original.samples, firstSaved.materialSavedSamples.getValue(original.id))
        compose.onNodeWithTag("note-continue-editing").performScrollTo().performClick()
        compose.waitUntil(10_000) { activity.model.completion.value == null }

        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithText("本篇录音").performClick()
        compose.onNodeWithTag("note-recording-status-${original.id}")
            .performScrollTo()
            .assertTextContains("录音已中断", substring = true)
        compose.onNodeWithTag("note-continue-interrupted-recording-sheet")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.waitUntil(30_000) {
            repository.state.value.session?.let {
                it.id == original.id && it.phase == RecordingPhase.Recording &&
                    it.currentSegment == 2 && it.samples >= original.samples + SAMPLE_RATE
            } == true
        }
        val continuationStartedAt = System.currentTimeMillis()
        val active = requireNotNull(repository.state.value.session)
        val seed = buildJsonObject {
            put("noteId", noteId)
            put("title", title)
            put("sessionId", original.id)
            put("pid", android.os.Process.myPid())
            put("noteCreatedAtMillis", createdAt)
            put("sessionCreatedAtMillis", original.createdAtMillis)
            put("firstSaveAtMillis", firstSaveAt)
            put("originalSamples", original.samples)
            put("originalFileName", originalChunk.fileName)
            put("originalSha256", originalSha)
            put("activeSamples", active.samples)
            put("activeSegment", active.currentSegment)
            put("continuationStartedAtMillis", continuationStartedAt)
        }
        savedSeedFile().parentFile?.mkdirs()
        savedSeedFile().writeText(json.encodeToString(JsonObject.serializer(), seed))
        println("C22 saved-original seed ready for force-stop: ${savedSeedFile().absolutePath} $seed")
        android.os.SystemClock.sleep(120_000)
    }

    /**
     * e530/C22 recovery: the saved original segment, its edit clock and the active continuation
     * must survive; replay, continue again and a second formal save must take the new save time.
     */
    @Test fun recoverSavedOriginalAfterProcessStopAndContinueSameSession() {
        requirePhase("recover-saved")
        val marker = savedSeedFile()
        assertTrue("Run the saved-original seed phase first: ${marker.absolutePath}", marker.isFile)
        val seed = Json.parseToJsonElement(marker.readText()).jsonObject
        val noteId = seed.getValue("noteId").jsonPrimitive.content
        val sessionId = seed.getValue("sessionId").jsonPrimitive.content
        val title = seed.getValue("title").jsonPrimitive.content
        val noteCreatedAt = seed.getValue("noteCreatedAtMillis").jsonPrimitive.long
        val sessionCreatedAt = seed.getValue("sessionCreatedAtMillis").jsonPrimitive.long
        val firstSaveAt = seed.getValue("firstSaveAtMillis").jsonPrimitive.long
        val originalSamples = seed.getValue("originalSamples").jsonPrimitive.long
        val originalFileName = seed.getValue("originalFileName").jsonPrimitive.content
        val originalSha = seed.getValue("originalSha256").jsonPrimitive.content
        val activeSamples = seed.getValue("activeSamples").jsonPrimitive.long
        val seedContinuationStartedAt = seed.getValue("continuationStartedAtMillis").jsonPrimitive.long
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
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        compose.onNodeWithTag("note-open-$noteId").assertIsDisplayed().performClick()
        val activity = awaitEditor()
        compose.waitUntil(15_000) { activity.model.selectedId.value == noteId }
        val repository = activity.model.recordings
        val recovered = compose.waitForSession(repository, sessionId)
        assertEquals(noteId, recovered.noteId)
        assertEquals("进程恢复必须保留原录音会话的创建时刻", sessionCreatedAt, recovered.createdAtMillis)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertTrue("恢复后必须保留已保存原片与续录片段", recovered.samples >= originalSamples)
        assertTrue(
            "恢复后必须保留续录的首个已检查点",
            recovered.samples >= originalSamples + RecordingPolicy.SAMPLE_RATE,
        )
        assertEquals(noteCreatedAt, checkNotNull(activity.model.notes.state.value.documents.getValue(noteId).createdAtMillis))
        assertEquals(
            "进程终止不得改写已保存的最后编辑时刻",
            firstSaveAt,
            activity.model.notes.state.value.documents.getValue(noteId).lastEditedAtMillis,
        )
        assertEquals(firstSaveAt, NoteFileStore(File(context.noBackupFilesDir, "notes")).read(noteId).lastEditedAtMillis)

        val recordingsRoot = File(context.noBackupFilesDir, "recordings")
        val originalAudio = File(recordingsRoot, "$sessionId/$originalFileName")
        assertTrue(originalAudio.isFile)
        assertEquals("恢复不得改变已保存原片摘要", originalSha, sha256(originalAudio.readBytes()))
        assertPlayable(originalAudio)

        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithText("本篇录音").performClick()
        compose.onNodeWithTag("note-recording-status-$sessionId")
            .performScrollTo()
            .assertTextContains("录音已中断", substring = true)
        compose.onNodeWithText("同一录音内部第 1 段", substring = true).performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("停止回放").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("停止回放").performClick()
        compose.onNodeWithTag("note-continue-interrupted-recording-sheet")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.waitUntil(30_000) {
            repository.state.value.session?.let {
                it.id == sessionId && it.phase == RecordingPhase.Recording &&
                    it.samples >= recovered.samples + SAMPLE_RATE
            } == true
        }
        val continuationResumedAt = System.currentTimeMillis()
        // Live capture prevents Compose from becoming idle; send the production FINISH command
        // emitted by the sheet's "停止这次录音" control.
        assertNull(RecordingController.finish(context, sessionId))
        compose.waitUntil(15_000) {
            repository.state.value.session?.let {
                it.id == sessionId && it.phase == RecordingPhase.Completed
            } == true
        }
        compose.waitUntil(15_000) {
            activity.model.notes.state.value.documents[noteId]?.lastEditedAtMillis
                ?.let { it > firstSaveAt } == true
        }
        val saved = requireNotNull(repository.state.value.session)
        assertEquals(sessionId, saved.id)
        assertEquals(noteId, saved.noteId)
        assertEquals("继续保存必须沿用原录音会话的创建时刻", sessionCreatedAt, saved.createdAtMillis)
        assertEquals(listOf(1, 2, 3), saved.chunks.map { it.segment }.distinct())
        assertTrue(saved.samples > recovered.samples)
        val appended = saved.chunks.last()
        val appendedAudio = File(recordingsRoot, "$sessionId/${appended.fileName}")
        assertTrue(appendedAudio.isFile)
        assertPlayable(appendedAudio)
        assertEquals(
            "续录不得改写已保存原片",
            originalSha,
            sha256(File(recordingsRoot, "$sessionId/$originalFileName").readBytes()),
        )
        val afterStop = activity.model.notes.state.value.documents.getValue(noteId)
        val secondSaveAt = checkNotNull(afterStop.lastEditedAtMillis)
        assertTrue("同会话新增音频后必须再次推进最后编辑", secondSaveAt > firstSaveAt)
        assertTrue("停止录音的保存时刻必须晚于本次续录开始", secondSaveAt >= continuationResumedAt)
        assertEquals("最后编辑精确取停止时落盘的保存时刻", secondSaveAt, afterStop.lastEditedAtMillis)
        assertEquals(
            "录音账本保留首次计入时刻",
            firstSaveAt,
            afterStop.materialSavedRecordings.getValue(sessionId),
        )
        assertEquals(saved.samples, afterStop.materialSavedSamples.getValue(sessionId))
        assertEquals(noteCreatedAt, afterStop.createdAtMillis)

        android.os.SystemClock.sleep(50)
        val finishRequestedAt = System.currentTimeMillis()
        finishWholeNote()
        val after = activity.model.notes.state.value.documents.getValue(noteId)
        assertTrue("整篇结束必须晚于停止保存", finishRequestedAt > secondSaveAt)
        assertEquals("整篇组包同一份音频不得再次推进最后编辑", secondSaveAt, after.lastEditedAtMillis)
        assertEquals(firstSaveAt, after.materialSavedRecordings.getValue(sessionId))
        assertEquals(saved.samples, after.materialSavedSamples.getValue(sessionId))
        assertEquals(noteCreatedAt, after.createdAtMillis)
        val onDisk = NoteFileStore(File(context.noBackupFilesDir, "notes")).read(noteId)
        assertEquals(secondSaveAt, onDisk.lastEditedAtMillis)
        assertEquals(firstSaveAt, onDisk.materialSavedRecordings.getValue(sessionId))
        assertEquals(saved.samples, onDisk.materialSavedSamples.getValue(sessionId))
        val post = buildJsonObject {
            put("noteId", noteId)
            put("sessionId", sessionId)
            put("noteCreatedAtMillis", noteCreatedAt)
            put("sessionCreatedAtMillis", sessionCreatedAt)
            put("firstSaveAtMillis", firstSaveAt)
            put("seedContinuationStartedAtMillis", seedContinuationStartedAt)
            put("continuationResumedAtMillis", continuationResumedAt)
            put("secondSaveAtMillis", secondSaveAt)
            put("finishRequestedAtMillis", finishRequestedAt)
            put("originalSamples", originalSamples)
            put("activeSamples", activeSamples)
            put("samplesAfter", saved.samples)
            put("segments", saved.chunks.map { it.segment }.distinct().joinToString(","))
            put("originalSha256", originalSha)
            put("appendedSha256", sha256(appendedAudio.readBytes()))
            put("recoveryPid", android.os.Process.myPid())
            put("deviceModel", android.os.Build.MODEL)
        }
        savedRecoveredFile().parentFile?.mkdirs()
        savedRecoveredFile().writeText(Json { prettyPrint = true }
            .encodeToString(JsonObject.serializer(), post))
        println("C22 saved-original recovery passed $post")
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

    private fun assertPlayable(file: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            assertEquals(1, extractor.trackCount)
            val format = extractor.getTrackFormat(0)
            assertEquals(RecordingPolicy.SAMPLE_RATE, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            assertEquals(1, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            assertTrue(format.getLong(MediaFormat.KEY_DURATION) > 0)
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

    private fun finishWholeNote() {
        val activity = checkNotNull(editor)
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-finish").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-finish").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("note-confirm-finish").performClick()
        compose.waitUntil(30_000) {
            !activity.model.busy.value && activity.model.completion.value != null
        }
    }
}
