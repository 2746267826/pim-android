package com.pim.app.notes

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPolicy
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.OffsetDateTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * A01 first-flow acceptance on the dedicated QA emulator with the isolated loopback Test API.
 *
 * This proves the normal library entry can create and save a draft while the server is
 * unreachable, then upload it under the same noteId, read the real `/current` response, and
 * restore it through a fresh Android client session after deleting the local note cache. It is
 * still the same Android client, not another physical device or another operating-system client.
 */
class NativeNoteA01OfflineReadbackTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { isolatedServerOnly() }
    }).around(compose)
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = compose.activity.applicationContext
    private lateinit var base: String
    private var editor: NativeNotesActivity? = null
    private val jobs get() = NoteUploadStore.at(context.noBackupFilesDir)

    private fun isolatedServerOnly() {
        val supplied = InstrumentationRegistry.getArguments().getString("nativeNotesQaApi")
        assumeTrue("No isolated A01 QA server supplied", supplied != null)
        base = checkNotNull(supplied)
        val target = PimServerEndpoints.from(base)
        require(target.webOrigin.host == "127.0.0.1" && target.webOrigin.port != 5858) {
            "QA must use its own loopback port"
        }
    }

    @After fun closeOwnEditor() {
        editor?.let { activity -> instrumentation.runOnMainSync { activity.finish() } }
    }

    @Test fun offlineLibraryDraftUploadsUnderSameNoteIdAndReadsBackCurrentOnCleanCache() {
        login("notes-qa-alice")

        // The server is unreachable while the normal library entry creates and saves the draft.
        qa("offline?enabled=1")
        assertTrue(
            "The QA server must actually reject traffic while the draft is created",
            runCatching { runBlocking { reader().listNativeNotes() } }.isFailure,
        )
        showLibrary()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("notes-create") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-create").performClick()
        val activity = awaitEditor()
        val model = activity.model
        compose.waitUntil(10_000) { model.selectedId.value != null }
        val noteId = checkNotNull(model.selectedId.value)
        val createdAt = checkNotNull(model.notes.state.value.documents.getValue(noteId).createdAtMillis)
        val title = "离线新篇 A01-${System.nanoTime()}"
        val body = "# 合成课堂\n\n离线正文与可核摘要。"

        val files = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val png = ByteArrayOutputStream().also { out ->
            val bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
        }.toByteArray()
        val photo = files.importPhoto(noteId, png.inputStream())
        val ink = withInk(
            inkBlock(320f),
            InkData(strokes = listOf(InkStroke(listOf(InkPoint(10f, 20f), InkPoint(80f, 90f))))),
        )
        compose.runOnUiThread {
            model.notes.update(noteId) {
                it.withTitle(title).withBlocks(listOf(markdownBlock(body), photo, ink))
            }
        }
        compose.waitUntil(10_000) {
            val note = model.notes.state.value.documents[noteId]
            note != null && model.notes.state.value.savedRevisions[noteId] == note.revision
        }

        // Synthetic PCM on the production recording store: no microphone, no upload yet.
        val recordingStore = RecordingFileStore(File(context.noBackupFilesDir, "recordings"))
        val recording = RecordingEngine(recordingStore, RecordingPolicy(), noteId = noteId)
        recording.append(ShortArray(RecordingPolicy.SAMPLE_RATE) { (it % 97).toShort() }, RecordingPolicy.SAMPLE_RATE)
        recording.finish()
        val recordingSession = recording.session
        val originalAudio = recordingStore.audioFile(recordingSession.id, recordingSession.chunks.single())
        val originalAudioHash = sha256(originalAudio.readBytes())

        val local = files.read(noteId)
        assertEquals(title, local.title)
        assertEquals("用户编辑不得改写创建时刻", createdAt, local.createdAtMillis)
        assertTrue(
            "编辑后的最后编辑不得早于创建时刻",
            checkNotNull(local.lastEditedAtMillis) >= checkNotNull(local.createdAtMillis),
        )
        assertEquals(body, local.blocks.first { it.string("kind") == "markdown" }.string("text"))
        assertTrue(local.blocks.any { it.string("kind") == "photo" })
        assertTrue(local.blocks.any { it.string("kind") == "ink" })
        assertTrue(jobs.jobs().none { it.noteId == noteId })
        println("A01 offline summary: ${qa("summary")}")
        qa("offline?enabled=0")

        // Use the formal whole-note Finish entry, then the explicit per-version upload consent.
        compose.onNodeWithTag("note-finish").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("note-confirm-finish").performClick()
        compose.waitUntil(20_000) { !model.busy.value && model.completion.value != null }
        val versionId = checkNotNull(model.completion.value).versionId
        compose.waitUntil(60_000) {
            model.materials.state.value.entries.any { it.id == versionId && it.phase == NoteMaterialPhase.Ready }
        }
        // The formal Finish entry pins the document after adding its endedAtMillis marker.
        val pinned = model.notes.state.value.documents.getValue(noteId)
        val savedClock = checkNotNull(pinned.lastEditedAtMillis)
        assertTrue("完成入口写入的编辑时钟不得早于创建时刻", savedClock >= checkNotNull(pinned.createdAtMillis))
        compose.onNodeWithText("查看材料版本").performScrollTo().performClick()
        compose.onNodeWithTag("material-upload-$versionId").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-consent-check").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-submit").performScrollTo().performClick()
        val job = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        assertEquals(noteId, job.noteId)
        assertEquals(versionId, job.versionId)

        val snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(versionId)
        assertEquals(
            "固定包根时刻必须取本次保存时钟，而不是组包/补传时刻",
            savedClock,
            Json.parseToJsonElement(snapshot.inputJson).jsonObject.getValue("createdAtMillis").jsonPrimitive.long,
        )
        val currentResponse = runBlocking { reader().getCurrentNativeNoteVersion(noteId) }
        assertEquals(0, currentResponse.code)
        val current = checkNotNull(currentResponse.data)
        assertEquals(noteId, current.upload.noteId)
        assertEquals(versionId, current.upload.versionId)
        assertTrue(current.upload.isCurrent)
        assertEquals("Uploaded", current.upload.phase)
        assertEquals(
            snapshot.files.map { it.path to it.sha256 },
            current.upload.files.sortedBy { it.index }.map { it.path to it.sha256 },
        )
        assertEquals(
            snapshot.files.map { it.sizeBytes },
            current.upload.files.sortedBy { it.index }.map { it.sizeBytes },
        )
        assertEquals(snapshot.inputJson, current.inputJson)
        assertEquals(snapshot.manifestJson, current.manifestJson)
        assertEquals(
            title,
            Json.parseToJsonElement(current.inputJson).jsonObject
                .getValue("note").jsonObject.getValue("title").jsonPrimitive.content,
        )
        println("A01 upload/current readback passed noteId=$noteId versionId=$versionId")

        // A fresh repository session refreshes the real server list. The same noteId must be the
        // only row for this draft; no duplicate new note was created on reconnect.
        val listed = runBlocking { reader().listNativeNotes(0, 50) }
        assertEquals(0, listed.code)
        val listedNote = checkNotNull(listed.data?.items?.firstOrNull { it.noteId == noteId }) {
            "Server note list missing noteId=$noteId; code=${listed.code} total=${listed.data?.total} " +
                "items=${listed.data?.items?.map { it.noteId }} message=${listed.message}"
        }
        assertEquals(title, listedNote.title)
        assertEquals(
            "服务端列表 lastModifiedAt 必须取本次保存时钟",
            savedClock,
            OffsetDateTime.parse(listedNote.lastModifiedAt).toInstant().toEpochMilli(),
        )
        println("A01 server list readback passed noteId=$noteId total=${listed.data?.total}")

        val cloud = cloudRepository()
        runBlocking { cloud.refresh() }
        val cloudState = cloud.state.value
        assertEquals(
            "cloud refresh must not fail: problem=${cloudState.problem} unsupported=${cloudState.unsupported}",
            null,
            cloudState.problem,
        )
        assertFalse("cloud refresh must not fall back as unsupported", cloudState.unsupported)
        val entry = checkNotNull(cloudState.entries.firstOrNull { it.summary.noteId == noteId }) {
            "Cloud entries missing noteId=$noteId; entries=${cloudState.entries.map { it.summary.noteId }} " +
                "problem=${cloudState.problem} unsupported=${cloudState.unsupported}"
        }
        assertEquals(versionId, entry.summary.currentVersionId)
        assertEquals(title, entry.summary.title)
        assertEquals(1, cloudState.entries.count { it.summary.noteId == noteId })
        println("A01 cloud repository readback passed noteId=$noteId versionId=$versionId")

        // Clean this note's local cache, then read it back through the production cloud restore path.
        finishEditor()
        val notesRoot = File(context.noBackupFilesDir, "notes")
        assertTrue(File(notesRoot, noteId).deleteRecursively())
        val archiveRoot = File(context.noBackupFilesDir, "cloud-recording-archives")
        assertFalse(File(archiveRoot, noteId).exists())

        val restored = runBlocking { cloud.restore(noteId) }
        assertEquals(noteId, restored.id)
        assertEquals(title, restored.title)
        assertEquals(pinned.createdAtMillis, restored.createdAtMillis)
        assertEquals("云稿恢复必须沿用已核验的最后编辑时刻", savedClock, restored.lastEditedAtMillis)
        assertEquals(pinned.blocks, restored.blocks)
        assertEquals(pinned.revision, restored.revision)
        println("A01 cloud restore passed noteId=$noteId")

        val freshNotes = NoteRepository(context)
        runBlocking { freshNotes.initialize() }
        val fresh = freshNotes.state.value.documents.getValue(noteId)
        assertEquals(title, fresh.title)
        assertEquals(savedClock, fresh.lastEditedAtMillis)
        assertEquals(pinned.createdAtMillis, fresh.createdAtMillis)
        val restoredMarkdown = checkNotNull(fresh.blocks.firstOrNull { it.string("kind") == "markdown" }) {
            "Restored note has no markdown block; kinds=${fresh.blocks.map { it.string("kind") }}"
        }
        assertEquals(body, restoredMarkdown.string("text"))
        val restoredPhoto = checkNotNull(fresh.blocks.firstOrNull { it.string("kind") == "photo" }) {
            "Restored note has no photo block; kinds=${fresh.blocks.map { it.string("kind") }}"
        }
        val restoredPhotoFile = freshNotes.photoFile(noteId, restoredPhoto.string("assetId"))
        assertEquals(restoredPhoto.string("sha256"), sha256(restoredPhotoFile.readBytes()))

        assertTrue(cloud.hasReadOnlyRecordingArchive(noteId))
        val archivedManifest = File(archiveRoot, "$noteId/recordings/${recordingSession.id}/manifest.json")
        assertTrue(archivedManifest.isFile)
        val archivedSession = Json { ignoreUnknownKeys = true }
            .decodeFromString<RecordingSession>(archivedManifest.readText())
        assertEquals(recordingSession.id, archivedSession.id)
        assertEquals(noteId, archivedSession.noteId)
        assertEquals(recordingSession.samples, archivedSession.samples)
        val chunk = checkNotNull(recordingSession.chunks.singleOrNull()) {
            "Synthetic recording must have exactly one chunk; chunks=${recordingSession.chunks}"
        }
        val archivedAudio = File(
            archiveRoot,
            "$noteId/recordings/${recordingSession.id}/${chunk.fileName}",
        )
        assertEquals(originalAudioHash, sha256(archivedAudio.readBytes()))
        println("A01 same-client clean-cache readback noteId=$noteId versionId=$versionId")
        shot("a01-offline-upload-readback")
    }

    private fun awaitEditor(): NativeNotesActivity {
        compose.waitUntil(10_000) {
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

    private fun awaitPhase(version: String, phase: NoteUploadPhase): NoteUploadJob {
        compose.waitUntil(120_000) { jobs.jobs().any { it.versionId == version && it.phase == phase } }
        return jobs.jobs().first { it.versionId == version && it.phase == phase }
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
        val clients = ApiClientProvider(client, Json { ignoreUnknownKeys = true }, settings)
        return CloudNoteRepository(context, clients, tokens, settings)
    }

    private fun qa(path: String): String {
        val origin = PimServerEndpoints.from(base).trustedOrigin
        return OkHttpClient().newCall(Request.Builder().url("$origin/__qa/$path").build()).execute().use { response ->
            check(response.isSuccessful); response.body!!.string()
        }
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        val profile = InstrumentationRegistry.getArguments()
            .getString("nativeNotesQaProfile", "phone")
            .replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val folder = File(context.getExternalFilesDir(null), "native-note-upload-qa").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(folder, "$profile-a01-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private fun sha256(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)
        .joinToString("") { "%02x".format(it) }
}
