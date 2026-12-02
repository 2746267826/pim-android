package com.pim.app.notes

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso.closeSoftKeyboard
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
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.AuthInterceptor
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import java.security.MessageDigest
import java.time.OffsetDateTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * C13/e530: a successfully saved interrupted recording is continued under the same session id,
 * real new PCM samples are added, and the second formal whole-note save must take this save time.
 * The fixed isolated API then proves the list clock, `/current` payload and clean-cache restore.
 *
 * The continue action goes through the formal recordings-sheet control, so RecordingService
 * prepares and appends the next internal segment through the same production path as a user.
 * The Actions emulator records silence, which still creates real PCM samples. A live capture
 * publishes peaks continuously and Compose never becomes idle, so the stop is the same FINISH
 * command emitted by the sheet's formal stop button; the whole-note Finish control then runs
 * normally after capture has completed.
 */
class NativeNoteC13SavedRecordingContinueTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(GrantPermissionRule.grant(*(
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            arrayOf(Manifest.permission.RECORD_AUDIO)
        })
    )).around(object : ExternalResource() {
        override fun before() { isolatedServerOnly() }
    }).around(compose)
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = compose.activity.applicationContext
    private lateinit var base: String
    private var editor: NativeNotesActivity? = null

    private fun isolatedServerOnly() {
        val supplied = InstrumentationRegistry.getArguments().getString("nativeNotesQaApi")
        assumeTrue("No isolated C13 QA server supplied", supplied != null)
        base = checkNotNull(supplied)
        val target = PimServerEndpoints.from(base)
        require(target.webOrigin.host == "127.0.0.1" && target.webOrigin.port != 5858) {
            "QA must use its own loopback port"
        }
    }

    @After fun closeOwnEditor() {
        editor?.let { activity -> instrumentation.runOnMainSync { activity.finish() } }
    }

    @Test fun savedRecordingContinuedAndSavedAgainTakesTheSecondSaveClock() {
        login("notes-qa-bob")
        showLibrary()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("notes-create") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-create").performClick()
        val activity = awaitEditor()
        val model = activity.model
        compose.waitUntil(10_000) { model.selectedId.value != null }
        val noteId = checkNotNull(model.selectedId.value)
        val title = "C13 同录音续录保存时钟-${System.nanoTime()}"
        compose.runOnUiThread { model.notes.update(noteId) { it.withTitle(title) } }
        compose.waitUntil(10_000) {
            val note = model.notes.state.value.documents[noteId]
            note != null && model.notes.state.value.savedRevisions[noteId] == note.revision
        }
        val createdAt = checkNotNull(model.notes.state.value.documents.getValue(noteId).createdAtMillis)

        // Synthetic first internal segment through the repository, finalized as interrupted.
        // Using the repository keeps its published archive list in sync with the files so the
        // formal recordings sheet can offer the same-session continue control.
        val recordingStore = RecordingFileStore(File(context.noBackupFilesDir, "recordings"))
        compose.runOnUiThread {
            model.recordings.start(noteId)
            model.recordings.append(
                ShortArray(RecordingPolicy.SAMPLE_RATE) { (it * 31 % 251).toShort() },
                RecordingPolicy.SAMPLE_RATE,
            )
            model.recordings.finish(RecordingProblem.Input)
        }
        val original = requireNotNull(model.recordings.state.value.session)
        assertEquals(RecordingPhase.Interrupted, original.phase)
        val originalChunk = original.chunks.single()
        val originalAudio = recordingStore.audioFile(original.id, originalChunk)
        val originalSha = sha256(originalAudio.readBytes())
        assertPlayable(originalAudio)

        // First formal save: the interrupted original segment becomes this note's material.
        finishNote("C13 first save")
        val firstSaved = model.notes.state.value.documents.getValue(noteId)
        val firstSaveAt = checkNotNull(firstSaved.lastEditedAtMillis)
        assertEquals(createdAt, firstSaved.createdAtMillis)
        assertEquals(original.samples, firstSaved.materialSavedSamples.getValue(original.id))
        assertEquals(firstSaveAt, firstSaved.materialSavedRecordings.getValue(original.id))
        val firstVersion = checkNotNull(model.completion.value).versionId
        compose.waitUntil(60_000) {
            model.materials.state.value.entries.any { it.id == firstVersion && it.phase == NoteMaterialPhase.Ready }
        }
        val firstStore = NoteMaterialStore.at(context.noBackupFilesDir)
        val firstFrozen = firstStore.read(firstVersion)
        val firstSnapshot = firstStore.uploadSnapshot(firstVersion)
        assertEquals(firstSaveAt, (firstFrozen.note["updatedAtMillis"] as kotlinx.serialization.json.JsonPrimitive).long)
        assertEquals(
            "上传快照必须复用同一份固定输入",
            firstFrozen.createdAtMillis,
            Json.parseToJsonElement(firstSnapshot.inputJson).jsonObject.getValue("createdAtMillis").jsonPrimitive.long,
        )
        println("C13 first save noteId=$noteId sessionId=${original.id} versionId=$firstVersion savedAt=$firstSaveAt samples=${original.samples}")

        compose.onNodeWithTag("note-continue-editing").performScrollTo().performClick()
        compose.waitUntil(10_000) { model.completion.value == null }

        // Use the formal recordings-sheet continue control; RecordingService prepares the same
        // session and appends an internal segment from the (silent) emulator microphone.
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
            model.recordings.state.value.session?.let {
                it.id == original.id && it.phase == RecordingPhase.Recording &&
                    it.samples > original.samples
            } == true
        }
        val continuationStartedAt = System.currentTimeMillis()
        // Capture is live, so dispatch the production command behind "停止这次录音" rather than
        // waiting for Compose to idle while peaks keep recomposing.
        assertNull(RecordingController.finish(checkNotNull(editor), original.id))
        compose.waitUntil(15_000) {
            model.recordings.state.value.session?.let {
                it.id == original.id && it.phase == RecordingPhase.Completed
            } == true
        }
        compose.waitUntil(15_000) {
            model.notes.state.value.documents[noteId]?.lastEditedAtMillis
                ?.let { it > firstSaveAt } == true
        }
        val continued = requireNotNull(model.recordings.state.value.session)
        assertEquals(original.id, continued.id)
        assertEquals(noteId, continued.noteId)
        assertEquals(original.createdAtMillis, continued.createdAtMillis)
        assertEquals(listOf(1, 2), continued.chunks.map { it.segment }.distinct())
        assertTrue(continued.samples > original.samples)
        val appended = continued.chunks.last()
        val appendedAudio = recordingStore.audioFile(continued.id, appended)
        assertPlayable(appendedAudio)
        assertEquals(
            "旧段摘要必须保持不变",
            originalSha,
            sha256(recordingStore.audioFile(continued.id, originalChunk).readBytes()),
        )
        val stoppedSaved = model.notes.state.value.documents.getValue(noteId)
        val secondSaveAt = checkNotNull(stoppedSaved.lastEditedAtMillis)
        assertTrue("同会话新增实际音频后必须再次推进最后编辑", secondSaveAt > firstSaveAt)
        assertTrue("停止录音的保存时刻必须晚于续录开始", secondSaveAt >= continuationStartedAt)
        assertEquals("最后编辑精确取停止时落盘的保存时刻", secondSaveAt, stoppedSaved.lastEditedAtMillis)
        assertEquals(
            "录音账本保留首次计入时刻",
            firstSaveAt,
            stoppedSaved.materialSavedRecordings.getValue(original.id),
        )
        assertEquals(continued.samples, stoppedSaved.materialSavedSamples.getValue(original.id))

        // The formal whole-note Finish must not move the clock again for the same audio.
        SystemClock.sleep(50)
        val finishRequestedAt = System.currentTimeMillis()
        finishNote("C13 second save")
        val secondSaved = model.notes.state.value.documents.getValue(noteId)
        assertTrue("整篇结束必须晚于停止保存", finishRequestedAt > secondSaveAt)
        assertEquals("整篇组包同一份音频不得再次推进最后编辑", secondSaveAt, secondSaved.lastEditedAtMillis)
        assertEquals(firstSaveAt, secondSaved.materialSavedRecordings.getValue(original.id))
        assertEquals(continued.samples, secondSaved.materialSavedSamples.getValue(original.id))
        assertEquals(createdAt, secondSaved.createdAtMillis)
        val secondVersion = checkNotNull(model.completion.value).versionId
        assertTrue("第二次保存必须产生新版本", secondVersion != firstVersion)
        compose.waitUntil(60_000) {
            model.materials.state.value.entries.any { it.id == secondVersion && it.phase == NoteMaterialPhase.Ready }
        }
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val frozen = store.read(secondVersion)
        val frozenSnapshot = store.uploadSnapshot(secondVersion)
        // #118 的产品契约把“本次保存”写在包内 note.updatedAtMillis；包根的 createdAtMillis
        // 是组包落盘钟，只要求不早于本次保存。同版上传必须复用同一份固定输入。
        assertEquals(secondSaveAt, (frozen.note["updatedAtMillis"] as kotlinx.serialization.json.JsonPrimitive).long)
        assertTrue("固定包根不得早于本次保存", frozen.createdAtMillis >= secondSaveAt)
        assertEquals(
            "上传快照必须复用同一份固定输入",
            frozen.createdAtMillis,
            Json.parseToJsonElement(frozenSnapshot.inputJson).jsonObject.getValue("createdAtMillis").jsonPrimitive.long,
        )

        // Upload only the second version, then read the real list clock and `/current` payload.
        compose.onNodeWithText("查看材料版本").performScrollTo().performClick()
        compose.onNodeWithTag("material-upload-$secondVersion").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-consent-check").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-submit").performScrollTo().performClick()
        compose.waitUntil(120_000) {
            NoteUploadStore.at(context.noBackupFilesDir).jobs()
                .any { it.versionId == secondVersion && it.phase == NoteUploadPhase.Uploaded }
        }
        val current = checkNotNull(runBlocking { reader().getCurrentNativeNoteVersion(noteId) }.data)
        assertEquals(noteId, current.upload.noteId)
        assertEquals(secondVersion, current.upload.versionId)
        assertEquals("同版补传后读回必须仍是同一份固定输入", frozenSnapshot.inputJson, current.inputJson)
        val listed = checkNotNull(runBlocking { reader().listNativeNotes(0, 50) }.data)
            .items.single { it.noteId == noteId }
        assertEquals(title, listed.title)
        assertEquals(
            "服务端列表最后编辑必须取第二次保存时刻",
            secondSaveAt,
            OffsetDateTime.parse(listed.lastModifiedAt).toInstant().toEpochMilli(),
        )

        // Clear only the local note cache; the cloud restore must keep the verified clock.
        finishEditor()
        val notesRoot = File(context.noBackupFilesDir, "notes")
        assertTrue(File(notesRoot, noteId).deleteRecursively())
        val cloud = cloudRepository()
        runBlocking { cloud.refresh() }
        val restored = runBlocking { cloud.restore(noteId) }
        assertEquals(noteId, restored.id)
        assertEquals(title, restored.title)
        assertEquals(createdAt, restored.createdAtMillis)
        assertEquals(secondSaveAt, restored.lastEditedAtMillis)
        val freshNotes = NoteRepository(context)
        runBlocking { freshNotes.initialize() }
        val fresh = freshNotes.state.value.documents.getValue(noteId)
        assertEquals(secondSaveAt, fresh.lastEditedAtMillis)
        assertEquals(createdAt, fresh.createdAtMillis)
        val archiveRoot = File(context.noBackupFilesDir, "cloud-recording-archives")
        val archivedManifest = File(archiveRoot, "$noteId/recordings/${continued.id}/manifest.json")
        assertTrue("恢复必须保留同一条录音", archivedManifest.isFile)
        val archived = Json { ignoreUnknownKeys = true }
            .decodeFromString<RecordingSession>(archivedManifest.readText())
        assertEquals(continued.id, archived.id)
        assertEquals(continued.samples, archived.samples)
        assertEquals(listOf(1, 2), archived.chunks.map { it.segment }.distinct())
        val archivedOriginalSha = sha256(
            File(archiveRoot, "$noteId/recordings/${continued.id}/${originalChunk.fileName}").readBytes(),
        )
        assertEquals(originalSha, archivedOriginalSha)

        // Reopen the same note from the formal library after reloading the live repository from
        // the restored disk state (not from its pre-delete in-memory document).
        runBlocking { model.notes.reload() }
        showLibrary()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        compose.onNodeWithTag("note-open-$noteId").assertIsDisplayed().performClick()
        val reopened = awaitEditor()
        compose.waitUntil(15_000) { reopened.model.selectedId.value == noteId }
        compose.waitUntil(15_000) { reopened.model.notes.state.value.documents[noteId]?.title == title }
        val reopenedNote = checkNotNull(reopened.model.notes.state.value.documents[noteId])
        assertEquals(secondSaveAt, reopenedNote.lastEditedAtMillis)

        val evidence = buildJsonObject {
            put("noteId", noteId)
            put("title", title)
            put("sessionId", continued.id)
            put("createdAtMillis", createdAt)
            put("firstSaveAtMillis", firstSaveAt)
            put("continuationStartedAtMillis", continuationStartedAt)
            put("secondSaveAtMillis", secondSaveAt)
            put("finishRequestedAtMillis", finishRequestedAt)
            put("firstVersionId", firstVersion)
            put("secondVersionId", secondVersion)
            put("samplesBefore", original.samples)
            put("samplesAfter", continued.samples)
            put("segments", continued.chunks.map { it.segment }.distinct().joinToString(","))
            put("originalSha256", originalSha)
            put("appendedSha256", sha256(appendedAudio.readBytes()))
            put("listedLastModifiedAt", listed.lastModifiedAt)
            put("archivedOriginalSha256", archivedOriginalSha)
            put("archivedSamples", archived.samples)
            put("archivedSegments", archived.chunks.map { it.segment }.distinct().joinToString(","))
            put("restoredLastEditedAtMillis", checkNotNull(restored.lastEditedAtMillis))
            put("freshLastEditedAtMillis", checkNotNull(fresh.lastEditedAtMillis))
            put("reopenedNoteId", checkNotNull(reopened.model.selectedId.value))
            put("reopenedTitle", reopenedNote.title)
            put("reopenedLastEditedAtMillis", checkNotNull(reopenedNote.lastEditedAtMillis))
            put("deviceModel", android.os.Build.MODEL)
            put("deviceSdk", android.os.Build.VERSION.SDK_INT)
        }
        val evidenceText = Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), evidence)
        val marker = File(context.noBackupFilesDir, "phase2-c13/clock.json")
        marker.parentFile?.mkdirs()
        marker.writeText(evidenceText)
        // The a04-search harness collects files/native-note-upload-qa; the a02-07 harness
        // collects no_backup/phase2-c13. Write both so the same original ships either way.
        val collected = File(context.filesDir, "native-note-upload-qa/phase2-c13-clock.json")
        collected.parentFile?.mkdirs()
        collected.writeText(evidenceText)
        println("C13 evidence ${collected.absolutePath} $evidence")
    }

    private fun finishNote(label: String) {
        val model = checkNotNull(editor).model
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-finish").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-finish").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("note-confirm-finish").performClick()
        compose.waitUntil(30_000) {
            !model.busy.value && model.completion.value != null
        }
        println("$label completed")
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

    private fun finishEditor() {
        val activity = editor ?: return
        instrumentation.runOnMainSync { activity.finish() }
        editor = null
        SystemClock.sleep(500)
        compose.waitForIdle()
    }

    private fun showMain() {
        instrumentation.runOnMainSync {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            )
        }
        compose.waitForIdle()
    }

    private fun showLibrary() {
        showMain()
        compose.onNodeWithTag("pim-nav-notes").performClick()
    }

    private fun login(username: String) {
        showMain()
        compose.onNodeWithTag("pim-nav-settings").performClick()
        val logouts = compose.onAllNodes(hasText("退出登录")).fetchSemanticsNodes()
        if (logouts.isNotEmpty()) compose.onNodeWithText("退出登录").performScrollTo().performClick()
        val apiField = hasSetTextAction() and hasText("API 地址")
        compose.onNode(apiField).performScrollTo().performTextReplacement(base)
        closeSoftKeyboard()
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("用户名")).performScrollTo().performTextReplacement(username)
        compose.onNode(hasSetTextAction() and hasText("密码")).performScrollTo().performTextReplacement("password123")
        closeSoftKeyboard()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("登录") and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("登录", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitUntil(20_000) { freshTokens().snapshot().ownerName == username }
    }

    private fun freshTokens() = TokenManager(context)

    private fun reader(): com.pim.core.network.ApiService {
        val tokens = freshTokens()
        val settings = ServerSettingsStore(context, tokens)
        val identity = tokens.snapshot()
        val binding = BoundUploadSession(
            checkNotNull(identity.serverIdentity),
            checkNotNull(identity.ownerId),
        )
        val client = OkHttpClient.Builder().addInterceptor(
            AuthInterceptor(
                tokens,
                AuthRefreshCoordinator(tokens, AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }),
                settings,
            ),
        ).build()
        return ApiClientProvider(client, Json { ignoreUnknownKeys = true }, settings).noteUploadApiService(binding)
    }

    private fun cloudRepository(): CloudNoteRepository {
        val tokens = freshTokens()
        val settings = ServerSettingsStore(context, tokens)
        val client = OkHttpClient.Builder().addInterceptor(
            AuthInterceptor(
                tokens,
                AuthRefreshCoordinator(tokens, AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }),
                settings,
            ),
        ).build()
        return CloudNoteRepository(context, ApiClientProvider(client, Json { ignoreUnknownKeys = true }, settings), tokens, settings)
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
}
