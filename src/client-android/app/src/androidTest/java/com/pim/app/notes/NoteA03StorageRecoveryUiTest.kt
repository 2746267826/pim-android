package com.pim.app.notes

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.contract.NativeNotePageDto
import com.pim.core.contract.NativeNotePageDtoApiResponse
import com.pim.core.contract.NativeNoteProcessingSummaryDto
import com.pim.core.contract.NativeNoteRecordingSummaryDto
import com.pim.core.contract.NativeNoteSummaryDto
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.contract.NoteMaterialVersionDtoApiResponse
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * QA regressions on the formal MainActivity -> Notes list -> NativeNotesActivity path.
 *
 * The cloud note is served by a loopback MockWebServer from the checked-in Web
 * continuation golden; local notes use the production private storage and real
 * POSIX permission failures. No host-only probe or fake NotesState is used.
 */
class NoteA03StorageRecoveryUiTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val appContext get() = ApplicationProvider.getApplicationContext<Application>()
    private val server = MockWebServer()
    private var fixture: CloudFixture? = null
    private lateinit var notes: NoteRepository
    private lateinit var cloudNotes: CloudNoteRepository
    private lateinit var auth: TokenManager
    private lateinit var settings: ServerSettingsStore
    private var previousBaseUrl: String? = null
    private var previousSession: AuthSessionSnapshot? = null
    private var editor: NativeNotesActivity? = null
    private val restoredPermissions = mutableMapOf<File, Set<PosixFilePermission>>()
    private var a3ManifestBytes: ByteArray = byteArrayOf()
    private var a3ManifestKey: Any? = null
    private var a3TreeDigest: String = ""
    private var a3PhotoHash: String = ""
    private var a3Body: String = ""
    private var b3Body: String = ""

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            prepareIsolatedCloud()
            prepareLocalFixtures()
        }

        override fun after() {
            closeAllNoteActivities()
            restorePermissions()
            cleanupFiles()
            notes.resetInMemoryStateForTest()
            restoreSession()
            runCatching { server.shutdown() }
        }
    }).around(compose)

    @Test
    fun cloudReadFailureAfterLandingDoesNotOpenEditorAndSamePageRetryOpensRestoredTarget() {
        val cloud = checkNotNull(fixture)
        showNotes()
        waitFor("cloud note list") {
            cloudNotes.state.value.entries.any { it.summary.noteId == cloud.noteId }
        }
        scrollTo("cloud-note-open-${cloud.noteId}")
        awaitCloudCardOpenable(cloud.noteId)

        val notesRoot = notesRoot()
        val originalRoot = requirePosixPermissions(notesRoot)
        Files.setPosixFilePermissions(notesRoot.toPath(), PosixFilePermissions.fromString("-wx------"))
        try {
            compose.onNodeWithTag("cloud-note-open-${cloud.noteId}").performClick()
            waitFor("cloud-only note indexes") {
                File(notesRoot, "${cloud.noteId}/local-index.json").isFile &&
                    File(notesRoot, "${cloud.noteId}/cloud-material-index.json").isFile
            }
            assertFalse(File(notesRoot, "${cloud.noteId}/note.json").exists())
            assertFalse(File(notesRoot, "${cloud.noteId}/assets").exists())
            waitFor("repository refresh failure") { notes.state.value.refreshFailure != null }
        } finally {
            restorePermissions(notesRoot, originalRoot)
        }

        assertFalse(
            "cloud read failure must not publish the target as loaded",
            notes.state.value.documents.containsKey(cloud.noteId),
        )
        assertNoNoteActivityLaunched()
        scrollToTop()
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("notes-refresh-error").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-refresh-error").assertIsDisplayed()
        compose.onNodeWithText("更新失败", substring = true).assertIsDisplayed()
        compose.onNodeWithText("笔记正文、照片和手写已恢复", substring = true).assertDoesNotExist()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("云端笔记已保存到本机", substring = true)
                .fetchSemanticsNodes().isEmpty()
        }

        restoreNotePermission(A3_ID)
        compose.onNodeWithTag("notes-refresh-retry").performClick()
        compose.waitUntil(20_000) {
            val state = notes.state.value
            state.loaded && state.refreshFailure == null && !state.entries.any { it.damaged } &&
                state.entries.any { it.id == cloud.noteId && it.cloudOnly } &&
                !state.documents.containsKey(cloud.noteId)
        }
        compose.waitForIdle()

        scrollTo("cloud-note-open-${cloud.noteId}")
        awaitCloudCardOpenable(cloud.noteId)
        compose.onNodeWithTag("cloud-note-open-${cloud.noteId}")
            .performSemanticsAction(SemanticsActions.OnClick)
        val activity = awaitEditor()
        compose.waitUntil(20_000) {
            activity.model.selectedId.value == cloud.noteId &&
                activity.model.notes.state.value.documents.containsKey(cloud.noteId)
        }
        val document = activity.model.notes.state.value.documents.getValue(cloud.noteId)
        assertEquals(cloud.title, document.title)
        assertTrue(document.blocks.any {
            it.string("kind") == "markdown" && it.string("text").contains("Web continuation")
        })
        val photo = checkNotNull(document.blocks.firstOrNull { it.string("kind") == "photo" })
        val photoFile = checkNotNull(runBlocking {
            activity.model.cloudNotes.loadPhotoFile(
                cloud.noteId,
                photo.string("assetId"),
                photo.string("sha256"),
            )
        })
        assertEquals(photo.string("sha256"), sha256(photoFile.readBytes()))
        assertFalse(activity.model.notes.photoFile(cloud.noteId, photo.string("assetId")).isFile)
        val ink = checkNotNull(document.blocks.firstOrNull { it.string("kind") == "ink" })
        assertFalse(File(notesRoot, "${cloud.noteId}/${NoteFileStore.inkPath(ink)}").exists())
        assertFalse(activity.model.cloudNotes.hasReadOnlyRecordingArchive(cloud.noteId))
        val recordingRoot = File(
            appContext.noBackupFilesDir,
            "cloud-recording-archives/${cloud.noteId}/recordings/77777777-7777-4777-8777-777777777777",
        )
        assertFalse(recordingRoot.exists())
    }

    @Test
    fun libraryReloadKeepsNewerInMemoryRevisionAndSaveFailureUntilLocalRetrySucceeds() {
        val cloud = checkNotNull(fixture)
        val old = "A2 已保存的旧正文"
        val newer = "A2 尚未保存的新正文 ${System.nanoTime()}"
        showNotes()
        scrollTo("note-open-$A2_ID")
        compose.onNodeWithTag("note-open-$A2_ID").assertIsEnabled().performClick()
        val activity = awaitEditor()
        compose.waitUntil(20_000) { activity.model.selectedId.value == A2_ID }

        val a2Dir = File(notesRoot(), A2_ID)
        val originalA2 = requirePosixPermissions(a2Dir)
        Files.setPosixFilePermissions(a2Dir.toPath(), PosixFilePermissions.fromString("r-x------"))
        try {
            compose.runOnUiThread {
                activity.model.notes.update(A2_ID) { it.withBlocks(listOf(markdownBlock(newer))) }
            }
            compose.waitUntil(20_000) { activity.model.notes.state.value.saveProblems.containsKey(A2_ID) }
            val pending = activity.model.notes.state.value
            assertTrue(pending.documents.getValue(A2_ID).revision > pending.savedRevisions.getValue(A2_ID))
            compose.onNodeWithTag("note-save-status", useUnmergedTree = true).assertTextEquals("保存失败")
            assertEquals(old, markdownText(NoteFileStore(notesRoot()).read(A2_ID)))
        } finally {
            restorePermissions(a2Dir, originalA2)
        }

        finishEditor()
        showNotes()
        waitFor("cloud note list") {
            cloudNotes.state.value.entries.any { it.summary.noteId == cloud.noteId }
        }
        scrollTo("cloud-note-open-${cloud.noteId}")
        awaitCloudCardOpenable(cloud.noteId)
        val notesRoot = notesRoot()
        val originalRoot = requirePosixPermissions(notesRoot)
        Files.setPosixFilePermissions(notesRoot.toPath(), PosixFilePermissions.fromString("-wx------"))
        try {
            compose.onNodeWithTag("cloud-note-open-${cloud.noteId}").performClick()
            waitFor("cloud-only note indexes") {
                File(notesRoot, "${cloud.noteId}/local-index.json").isFile &&
                    File(notesRoot, "${cloud.noteId}/cloud-material-index.json").isFile
            }
            assertFalse(File(notesRoot, "${cloud.noteId}/note.json").exists())
            assertFalse(File(notesRoot, "${cloud.noteId}/assets").exists())
            waitFor("repository refresh failure") { notes.state.value.refreshFailure != null }
        } finally {
            restorePermissions(notesRoot, originalRoot)
        }
        closeAllNoteActivities()
        compose.waitForIdle()

        restoreNotePermission(A3_ID)
        scrollToTop()
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("notes-refresh-retry").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-refresh-retry").performClick()
        compose.waitUntil(20_000) {
            val state = notes.state.value
            state.loaded && state.refreshFailure == null &&
                state.entries.any { it.id == cloud.noteId && it.cloudOnly } &&
                !state.documents.containsKey(cloud.noteId)
        }
        scrollTo("cloud-note-open-${cloud.noteId}")
        awaitCloudCardOpenable(cloud.noteId)
        compose.onNodeWithTag("cloud-note-open-${cloud.noteId}").performClick()
        val cloudActivity = awaitEditor()
        compose.waitUntil(20_000) {
            cloudActivity.model.selectedId.value == cloud.noteId &&
                cloudActivity.model.notes.state.value.documents.containsKey(cloud.noteId)
        }
        val merged = notes.state.value
        assertEquals(newer, markdownText(merged.documents.getValue(A2_ID)))
        assertTrue(merged.saveProblems.containsKey(A2_ID))
        assertTrue(A2_ID in merged.errors)
        assertTrue(merged.documents.getValue(A2_ID).revision > merged.savedRevisions.getValue(A2_ID))
        assertTrue(merged.documents.containsKey(cloud.noteId))
        assertTrue(merged.entries.any { it.id == A2_ID })
        assertTrue(merged.entries.any { it.id == cloud.noteId })

        scrollTo("note-open-$A2_ID")
        awaitLibraryCardOpenable(A2_ID)
        openLibraryCard(A2_ID)
        val retryEditor = awaitEditor()
        compose.waitUntil(20_000) { retryEditor.model.selectedId.value == A2_ID }
        assertEquals(
            newer,
            markdownText(retryEditor.model.notes.state.value.documents.getValue(A2_ID)),
        )
        compose.onNodeWithTag("note-save-status", useUnmergedTree = true).assertTextEquals("保存失败")
        compose.onNodeWithText("重试本地保存").performClick()
        compose.waitUntil(20_000) {
            val state = retryEditor.model.notes.state.value
            state.savedRevisions[A2_ID] == state.documents.getValue(A2_ID).revision &&
                !state.saveProblems.containsKey(A2_ID)
        }
        assertEquals(newer, markdownText(NoteFileStore(notesRoot).read(A2_ID)))

        finishEditor()
        showNotes()
        scrollTo("note-open-$A2_ID")
        awaitLibraryCardOpenable(A2_ID)
        openLibraryCard(A2_ID)
        val reopened = awaitEditor()
        compose.waitUntil(20_000) { reopened.model.selectedId.value == A2_ID }
        assertEquals(
            newer,
            markdownText(reopened.model.notes.state.value.documents.getValue(A2_ID)),
        )
    }

    @Test
    fun singleUnreadableManifestOffersSamePageRetryAndRecoversOriginalBytesAndMaterials() {
        showNotes()
        scrollTo("note-open-$A3_ID")
        compose.onNodeWithTag("note-open-$A3_ID").assertIsNotEnabled()
        compose.onNodeWithTag("note-read-retry-$A3_ID").assertIsDisplayed()

        scrollTo("note-open-$B3_ID")
        compose.onNodeWithTag("note-open-$B3_ID").assertIsEnabled().performClick()
        val bEditor = awaitEditor()
        compose.waitUntil(20_000) { bEditor.model.selectedId.value == B3_ID }
        assertEquals(b3Body, markdownText(bEditor.model.notes.state.value.documents.getValue(B3_ID)))
        finishEditor()
        showNotes()

        restoreNotePermission(A3_ID)
        scrollTo("note-open-$A3_ID")
        compose.onNodeWithTag("note-read-retry-$A3_ID").performClick()
        compose.waitUntil(20_000) {
            val state = notes.state.value
            state.loaded && state.documents.containsKey(A3_ID) &&
                state.entries.none { it.damaged }
        }

        scrollTo("note-open-$A3_ID")
        compose.onNodeWithTag("note-open-$A3_ID").assertIsEnabled().performClick()
        val aEditor = awaitEditor()
        compose.waitUntil(20_000) { aEditor.model.selectedId.value == A3_ID }
        val document = aEditor.model.notes.state.value.documents.getValue(A3_ID)
        assertEquals(a3Body, markdownText(document))
        val photo = checkNotNull(document.blocks.firstOrNull { it.string("kind") == "photo" })
        val photoFile = aEditor.model.notes.photoFile(A3_ID, photo.string("assetId"))
        assertEquals(a3PhotoHash, sha256(photoFile.readBytes()))
        val manifest = File(notesRoot(), "$A3_ID/note.json")
        assertArrayEquals(a3ManifestBytes, manifest.readBytes())
        assertNotNull("The test filesystem must expose a file key for the untouched manifest", a3ManifestKey)
        assertEquals(a3ManifestKey, fileKey(manifest))
        assertEquals(a3TreeDigest, treeDigest(File(notesRoot(), A3_ID)))
        assertTrue(aEditor.model.notes.state.value.documents.containsKey(B3_ID))
        assertEquals(b3Body, markdownText(aEditor.model.notes.state.value.documents.getValue(B3_ID)))
    }

    @Test
    fun samePageRereadKeepsCheckpointRevisionPublishedAfterItsDiskSnapshot() {
        showNotes()
        val baseline = notes.state.value.savedRevisions.getValue(A2_ID)
        val newerTitle = "A2 checkpoint 新标题 ${System.nanoTime()}"
        val newerBody = "A2 checkpoint 新正文 ${System.nanoTime()}"

        val snapshotRead = CountDownLatch(1)
        val releasePublish = CountDownLatch(1)
        notes.loadSnapshotBarrierForTest = {
            snapshotRead.countDown()
            check(releasePublish.await(20, TimeUnit.SECONDS)) { "等待放行旧全库快照超时" }
        }
        val reloadScope = CoroutineScope(Dispatchers.IO)
        val staleReload = reloadScope.async { runCatching { notes.reload() } }
        try {
            assertTrue("全库读取未停在取得旧快照之后", snapshotRead.await(20, TimeUnit.SECONDS))
            notes.update(A2_ID) {
                it.withTitle(newerTitle).withBlocks(listOf(markdownBlock(newerBody)))
            }
            runBlocking { notes.checkpoint(A2_ID) }
            val checkpointed = notes.state.value
            assertEquals("真实 checkpoint 应先发布 r+1", baseline + 1, checkpointed.documents.getValue(A2_ID).revision)
            assertEquals(baseline + 1, checkpointed.savedRevisions[A2_ID])
            assertFalse(A2_ID in checkpointed.errors)
            assertFalse(A2_ID in checkpointed.saveProblems)
        } finally {
            releasePublish.countDown()
            notes.loadSnapshotBarrierForTest = null
        }
        assertTrue("放行后的重读必须成功", runBlocking { staleReload.await() }.isSuccess)
        reloadScope.cancel()

        val published = notes.state.value
        assertEquals("旧快照不得把页面标题退回 r", newerTitle, published.documents.getValue(A2_ID).title)
        assertEquals(newerBody, markdownText(published.documents.getValue(A2_ID)))
        assertEquals("旧快照不得把保存基线退回 r", baseline + 1, published.savedRevisions[A2_ID])
        assertTrue("编辑历史必须仍绑定 r+1", (published.editHistory[A2_ID]?.undoDepth ?: 0) >= 1)
        val onDisk = NoteFileStore(notesRoot()).read(A2_ID)
        assertEquals(newerTitle, onDisk.title)
        assertEquals(newerBody, markdownText(onDisk))

        waitFor("A2 row keeps the checkpoint title") {
            notes.state.value.entries.any { it.id == A2_ID && it.title == newerTitle }
        }
        scrollTo("note-open-$A2_ID")
        awaitLibraryCardOpenable(A2_ID)
        openLibraryCard(A2_ID)
        val activity = awaitEditor()
        compose.waitUntil(20_000) { activity.model.selectedId.value == A2_ID }
        compose.onNodeWithTag("note-title").performScrollTo().assertTextEquals(newerTitle)
        assertEquals(newerBody, markdownText(activity.model.notes.state.value.documents.getValue(A2_ID)))
        finishEditor()
    }

    @Test
    fun atomicReplacementWindowIsReportedAndSamePageRetryCommitsNewRevision() {
        val manifest = File(notesRoot(), "$A2_ID/note.json")
        val originalBytes = manifest.readBytes()
        val baseline = notes.state.value.savedRevisions.getValue(A2_ID)
        val newerBody = "A2 替换窗口正文 ${System.nanoTime()}"
        val staged = File(manifest.path + ".new")

        val atReplace = CountDownLatch(1)
        val releaseReplace = CountDownLatch(1)
        val readerReachedSnapshot = CountDownLatch(1)
        val releaseReader = CountDownLatch(1)

        notes.fileStoreForTest.afterFsyncBeforeFinishWriteForTest = { file ->
            if (file == manifest) {
                atReplace.countDown()
                check(releaseReplace.await(20, TimeUnit.SECONDS)) { "等待放行替换窗口超时" }
            }
        }
        notes.loadSnapshotBarrierForTest = {
            readerReachedSnapshot.countDown()
            check(releaseReader.await(20, TimeUnit.SECONDS)) { "等待放行刷新超时" }
        }

        try {
            showNotes()
            scrollTo("note-open-$A2_ID")
            awaitLibraryCardOpenable(A2_ID)
            openLibraryCard(A2_ID)
            val editor = awaitEditor()
            waitFor("first editor to select the A2 note") { editor.model.selectedId.value == A2_ID }

            compose.runOnUiThread {
                editor.model.notes.update(A2_ID) { it.withBlocks(listOf(markdownBlock(newerBody))) }
            }
            assertTrue(
                "后台 checkpoint 未停在 fsync 与 finishWrite 之间",
                atReplace.await(20, TimeUnit.SECONDS),
            )
            assertTrue("checkpoint 必须已写入 .new", staged.isFile)

            finishEditor()
            showNotes()
            scrollToTop()
            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-top-more"))
            compose.onNodeWithTag("notes-top-more").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("notes-refresh").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("notes-refresh").performClick()

            // The old reader could reach the post-read barrier and delete .new while the writer was
            // paused. The fixed reader must wait on the repository write lock. This is a lock probe,
            // not a widened UI wait; the final assertions below still bind the real disk state.
            val readerRanWhileCheckpointHeld = readerReachedSnapshot.await(2, TimeUnit.SECONDS)
            if (!readerRanWhileCheckpointHeld) {
                assertTrue("修复路径在放行前必须仍持有 .new", staged.isFile)
                assertTrue(staged.delete())
            }
            releaseReplace.countDown()
            releaseReader.countDown()

            waitFor("A2 checkpoint failure to become visible") {
                val state = notes.state.value
                A2_ID in state.saveProblems || state.savedRevisions[A2_ID] != baseline
            }
            val failed = notes.state.value
            val diskAfterFailure = NoteFileStore(notesRoot()).read(A2_ID)
            assertEquals("替换失败时磁盘必须仍是 r", baseline, diskAfterFailure.revision)
            assertArrayEquals("替换失败时原 manifest 字节不得改变", originalBytes, manifest.readBytes())
            assertEquals("替换失败时不得推进 savedRevisions", baseline, failed.savedRevisions[A2_ID])
            assertTrue("替换失败必须发布可见保存错误", failed.saveProblems.containsKey(A2_ID))
            assertTrue(A2_ID in failed.errors)
            assertEquals(newerBody, markdownText(failed.documents.getValue(A2_ID)))
            assertFalse("reader 不得在 checkpoint 持有写入锁时取得快照", readerRanWhileCheckpointHeld)

            // The save-problem text lives inside the clickable card, which merges its descendants;
            // read the unmerged tree after scrolling the card itself into view.
            scrollTo("note-open-$A2_ID")
            compose.onNodeWithTag("note-save-problem-$A2_ID", useUnmergedTree = true).assertIsDisplayed()

            scrollTo("note-open-$A2_ID")
            awaitLibraryCardOpenable(A2_ID)
            openLibraryCard(A2_ID)
            val retryEditor = awaitEditor()
            waitFor("retry editor to select the A2 note") { retryEditor.model.selectedId.value == A2_ID }
            compose.onNodeWithText("重试本地保存").performClick()
            waitFor("A2 retry checkpoint to complete") {
                val state = retryEditor.model.notes.state.value
                state.savedRevisions[A2_ID] == state.documents.getValue(A2_ID).revision &&
                    !state.saveProblems.containsKey(A2_ID)
            }
            val retried = retryEditor.model.notes.state.value
            assertEquals(baseline + 1, retried.documents.getValue(A2_ID).revision)
            val diskAfterRetry = NoteFileStore(notesRoot()).read(A2_ID)
            assertEquals(baseline + 1, diskAfterRetry.revision)
            assertEquals(newerBody, markdownText(diskAfterRetry))
            assertFalse("重试后 manifest 必须真实替换", originalBytes.contentEquals(manifest.readBytes()))

            val fresh = NoteRepository(appContext)
            runBlocking { fresh.initialize() }
            val freshDocument = checkNotNull(fresh.state.value.documents[A2_ID])
            assertEquals(baseline + 1, freshDocument.revision)
            assertEquals(newerBody, markdownText(freshDocument))

            finishEditor()
        } finally {
            notes.fileStoreForTest.afterFsyncBeforeFinishWriteForTest = null
            notes.loadSnapshotBarrierForTest = null
            releaseReplace.countDown()
            releaseReader.countDown()
        }
    }

    private fun prepareIsolatedCloud() {
        server.start()
        fixture = CloudFixture.load(instrumentation.context)
        val application = ApplicationProvider.getApplicationContext<Application>()
        val deps = EntryPointAccessors.fromApplication(application, NotesQaEntryPoint::class.java)
        notes = deps.notes()
        cloudNotes = deps.cloudNotes()
        auth = deps.tokens()
        settings = deps.settings()
        previousBaseUrl = settings.getBaseUrl()
        previousSession = auth.snapshot()
        settings.setBaseUrl(server.url("/api/v1/").toString())
        val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
        assertTrue(
            auth.saveOwned(
                "a03-access",
                "a03-refresh",
                Long.MAX_VALUE,
                origin,
                checkNotNull(fixture).noteId,
                "a03-qa",
            ),
        )
        server.dispatcher = checkNotNull(fixture).dispatcher
    }

    private fun prepareLocalFixtures() {
        notes.resetInMemoryStateForTest()
        assertNull(
            "Resetting repository test state must release pending note pins",
            NoteMaterialUseRegistry.activeNoteUseReason(),
        )
        clearNotesRoot()
        cleanupFiles()
        runBlocking { notes.reload() }
        val store = NoteFileStore(notesRoot())

        val a2 = NoteDocument.create()
            .withTitle("A2 保存基线")
            .withBlocks(listOf(markdownBlock("A2 已保存的旧正文")))
            .withId(A2_ID)
        store.save(a2)

        val png = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
        }.toByteArray()
        val photo = store.importPhoto(A3_ID, png.inputStream())
        a3Body = "A3 原正文与照片材料"
        val a3 = NoteDocument.create()
            .withTitle("A3 单篇读取")
            .withBlocks(listOf(markdownBlock(a3Body), photo))
            .withId(A3_ID)
        store.save(a3)
        val manifest = File(notesRoot(), "$A3_ID/note.json")
        a3ManifestBytes = manifest.readBytes()
        a3ManifestKey = fileKey(manifest)
        a3TreeDigest = treeDigest(File(notesRoot(), A3_ID))
        a3PhotoHash = sha256(store.photoFile(A3_ID, photo.string("assetId")).readBytes())
        restoredPermissions[manifest] = requirePosixPermissions(manifest)
        Files.setPosixFilePermissions(manifest.toPath(), emptySet())

        b3Body = "B3 健康正文"
        NoteFileStore(notesRoot()).save(
            NoteDocument.create()
                .withTitle("B3 健康记录")
                .withBlocks(listOf(markdownBlock(b3Body)))
                .withId(B3_ID),
        )
        runBlocking { notes.reload() }
    }

    private fun clearNotesRoot() {
        notesRoot().listFiles().orEmpty()
            .filter { it.isDirectory && it.name.firstOrNull() != '.' }
            .forEach { it.deleteRecursively() }
    }

    private fun cleanupFiles() {
        if (!::notes.isInitialized) return
        cachedFixture()?.let { cloud ->
            File(notesRoot(), cloud.noteId).deleteRecursively()
            File(appContext.noBackupFilesDir, "cloud-recording-archives/${cloud.noteId}").deleteRecursively()
        }
        listOf(A2_ID, A3_ID, B3_ID).forEach { id ->
            File(notesRoot(), id).deleteRecursively()
            File(notesRoot(), ".edit-history/$id.json").delete()
            File(notesRoot(), ".edit-history/$id.json.bak").delete()
        }
        runCatching { runBlocking { notes.reload() } }
    }

    private fun restoreSession() {
        if (!::auth.isInitialized || !::settings.isInitialized) return
        previousSession?.let { previous ->
            if (previous.tokens == null) {
                auth.clear()
            } else {
                val tokens = checkNotNull(previous.tokens)
                auth.saveOwned(
                    tokens.accessToken,
                    tokens.refreshToken,
                    tokens.expiresAtUtcMillis,
                    checkNotNull(previous.serverIdentity),
                    checkNotNull(previous.ownerId),
                    previous.ownerName,
                )
            }
        }
        previousBaseUrl?.takeIf { it.isNotBlank() }?.let { settings.setBaseUrl(it) }
    }

    private fun cachedFixture(): CloudFixture? = fixture

    private fun showNotes() {
        awaitLibraryResumed()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("pim-nav-notes").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("pim-nav-notes").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("notes-library").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun scrollTo(tag: String) {
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).assertExists()
    }

    /**
     * A restore/retry that just completed can still hold the shared busy flag for a frame, and a
     * click on the disabled card is a no-op. Wait for the production card semantics (enabled) and
     * for the repository to publish the row as loaded before opening it.
     */
    private fun awaitLibraryCardOpenable(id: String) {
        val tag = "note-open-$id"
        compose.waitUntil(20_000) {
            val node = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()
            notes.isLoaded(id) && node != null &&
                node.config.getOrNull(SemanticsProperties.Disabled) == null
        }
        compose.onNodeWithTag(tag).assertIsEnabled()
        compose.onNodeWithTag(tag).assertIsDisplayed()
    }

    /** Waits until the real cloud card has finished restoring and is enabled for another open. */
    private fun awaitCloudCardOpenable(id: String) {
        val tag = "cloud-note-open-$id"
        compose.waitUntil(20_000) {
            val node = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()
            cloudNotes.state.value.entries.any { it.summary.noteId == id } &&
                node != null && node.config.getOrNull(SemanticsProperties.Disabled) == null
        }
        compose.onNodeWithTag(tag).assertIsEnabled()
        compose.onNodeWithTag(tag).assertIsDisplayed()
    }

    /**
     * The transient snackbar can cover the last card, so a touch click may hit the snackbar
     * instead of the card. Invoke the production card's click semantics and prove the formal
     * launch entry really starts NativeNotesActivity.
     */
    private fun openLibraryCard(id: String) {
        val tag = "note-open-$id"
        val monitor = instrumentation.addMonitor(NativeNotesActivity::class.java.name, null, false)
        try {
            compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
            assertNotNull(
                "正式列表卡的 onClick 必须启动 NativeNotesActivity",
                monitor.waitForActivityWithTimeout(5_000),
            )
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun scrollToTop() {
        compose.onNodeWithTag("notes-library").performScrollToIndex(0)
    }

    private fun waitFor(description: String, timeoutMillis: Long = 25_000, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        assertTrue("Timed out waiting for $description", condition())
    }

    private fun awaitEditor(): NativeNotesActivity {
        waitFor("native note editor to resume") { resumedNativeActivities().isNotEmpty() }
        return resumedNativeActivities().first().also { editor = it }
    }

    private fun finishEditor() {
        val activity = editor ?: return
        instrumentation.runOnMainSync { if (!activity.isFinishing) activity.finish() }
        editor = null
        waitFor("native note editor to finish") { resumedNativeActivities().isEmpty() }
        awaitLibraryResumed()
        compose.waitForIdle()
    }

    private fun assertNoNoteActivityLaunched() {
        val deadline = SystemClock.uptimeMillis() + 2_000
        var launched: NativeNotesActivity? = null
        while (SystemClock.uptimeMillis() < deadline) {
            launched = allNoteActivities().firstOrNull()
            if (launched != null) break
            SystemClock.sleep(100)
        }
        assertNull("cloud read failure must not launch the note Activity", launched)
    }

    private fun closeAllNoteActivities() {
        allNoteActivities().forEach { activity ->
            instrumentation.runOnMainSync { if (!activity.isFinishing) activity.finish() }
        }
        editor = null
        SystemClock.sleep(300)
        awaitLibraryResumed()
    }

    private fun awaitLibraryResumed() {
        // A finished editor can leave MainActivity STARTED; lifecycle-aware state and frames resume with RESUMED.
        // The outer fixture teardown runs after the compose rule has closed its ActivityScenario, so
        // there is no live MainActivity left to wait for at that point.
        val activity = runCatching { compose.activity }.getOrNull() ?: return
        if (activity.isDestroyed) return
        waitFor("note library to resume") {
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
    }

    private fun resumedNativeActivities(): List<NativeNotesActivity> {
        val result = mutableListOf<NativeNotesActivity>()
        instrumentation.runOnMainSync {
            result += ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<NativeNotesActivity>()
        }
        return result
    }

    private fun allNoteActivities(): List<NativeNotesActivity> {
        val result = mutableListOf<NativeNotesActivity>()
        instrumentation.runOnMainSync {
            listOf(Stage.RESUMED, Stage.STARTED, Stage.PAUSED, Stage.CREATED).forEach { stage ->
                result += ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(stage)
                    .filterIsInstance<NativeNotesActivity>()
            }
        }
        return result.distinct()
    }

    private fun notesRoot() = File(appContext.noBackupFilesDir, "notes").apply { mkdirs() }

    private fun restoreNotePermission(id: String) {
        val manifest = File(notesRoot(), "$id/note.json")
        restoredPermissions[manifest]?.let { restorePermissions(manifest, it) }
    }

    private fun requirePosixPermissions(file: File): Set<PosixFilePermission> {
        val permissions = runCatching { Files.getPosixFilePermissions(file.toPath()) }.getOrNull()
        assertNotNull("POSIX permissions are required for $file", permissions)
        return checkNotNull(permissions)
    }

    private fun restorePermissions(file: File, permissions: Set<PosixFilePermission>) {
        if (file.exists()) Files.setPosixFilePermissions(file.toPath(), permissions)
    }

    private fun restorePermissions() {
        restoredPermissions.toList().reversed().forEach { (file, permissions) ->
            runCatching { restorePermissions(file, permissions) }
        }
        restoredPermissions.clear()
    }

    private fun fileKey(file: File): Any? =
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey()

    private fun treeDigest(directory: File): String = sha256(
        directory.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.relativeTo(directory).invariantSeparatorsPath }
            .joinToString("\n") { file ->
                val relative = file.relativeTo(directory).invariantSeparatorsPath
                "$relative|${file.length()}|${sha256(file.readBytes())}"
            }
            .toByteArray(Charsets.UTF_8),
    )

    private fun markdownText(note: NoteDocument): String =
        note.blocks.first { it.string("kind") == "markdown" }.string("text")

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun NoteDocument.withId(id: String): NoteDocument =
        copy(source = JsonObject(source + ("id" to JsonPrimitive(id))))

    private class CloudFixture(
        val noteId: String,
        val title: String,
        val dispatcher: Dispatcher,
    ) {
        companion object {
            fun load(testContext: Context): CloudFixture {
                val root = "notes/web-continuation-v1"
                fun read(path: String): ByteArray =
                    testContext.assets.open("$root/$path").use { it.readBytes() }
                val json = Json { ignoreUnknownKeys = true }
                val inputText = String(read("input.json"), Charsets.UTF_8)
                val manifestText = String(read("manifest.json"), Charsets.UTF_8)
                val input = json.decodeFromString<NoteMaterialInput>(inputText)
                val manifest = json.decodeFromString<NoteMaterialManifest>(manifestText)
                val limits = NoteMaterialUploadLimitsDto(
                    2048,
                    1_000_000,
                    10,
                    Long.MAX_VALUE,
                    64 * 1024 * 1024,
                    10,
                    5 * 1024 * 1024,
                    24,
                )
                val uploadFiles = manifest.files.mapIndexed { index, file ->
                    val partCount = ((file.sizeBytes + limits.partSizeBytes - 1) / limits.partSizeBytes).toInt()
                    NoteMaterialUploadFileDto(
                        index,
                        file.kind.name,
                        partCount,
                        file.path,
                        file.sha256,
                        file.sizeBytes,
                        (0 until partCount).toList(),
                    )
                }
                val upload = NoteMaterialUploadDto(
                    baseVersionId = "22222222-2222-4222-8222-222222222222",
                    createdAt = "2026-12-03T00:00:00Z",
                    currentVersionId = manifest.versionId,
                    expiresAt = "2099-01-01T00:00:00Z",
                    files = uploadFiles,
                    hasConflict = false,
                    isCurrent = true,
                    limits = limits,
                    noteId = manifest.noteId,
                    phase = "Uploaded",
                    versionId = manifest.versionId,
                )
                val version = NoteMaterialVersionDto(inputText, manifestText, upload)
                val timestamp = "2026-12-03T00:00:00Z"
                val page = NativeNotePageDto(
                    items = listOf(cloudSummary(manifest.versionId, manifest.noteId, input.document.title)),
                    offset = 0,
                    total = 1,
                )
                val listResponse = json.encodeToString(
                    NativeNotePageDtoApiResponse(0, page, "ok", timestamp),
                )
                val versionResponse = json.encodeToString(
                    NoteMaterialVersionDtoApiResponse(0, version, "ok", timestamp),
                )
                val materials = manifest.files.associate { it.path to read(it.path) }
                val bodyType = "application/json; charset=utf-8".toMediaType()
                val dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when {
                        request.path.orEmpty().startsWith("/api/v1/native-notes?") ->
                            MockResponse().setBody(listResponse).setHeader("Content-Type", bodyType)
                        request.path.orEmpty().endsWith("/current") ->
                            MockResponse().setBody(versionResponse).setHeader("Content-Type", bodyType)
                        "/files/" in request.path.orEmpty() -> {
                            val index = request.path.orEmpty().substringAfterLast('/').toInt()
                            val path = manifest.files[index].path
                            MockResponse().setBody(okio.Buffer().write(materials.getValue(path)))
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                return CloudFixture(manifest.noteId, input.document.title, dispatcher)
            }

            private fun cloudSummary(versionId: String, noteId: String, title: String) =
                NativeNoteSummaryDto(
                    audio = NativeNoteRecordingSummaryDto(
                        recordingCount = 1,
                        sampleRate = 16_000,
                        totalDurationMilliseconds = 10,
                        totalSamples = 10,
                    ),
                    createdAt = "2026-12-03T00:00:00Z",
                    currentVersionId = versionId,
                    hasConflict = false,
                    lastModifiedAt = "2026-12-03T00:00:00Z",
                    noteId = noteId,
                    processing = NativeNoteProcessingSummaryDto(
                        organizationState = NoteProcessingChainState.NOTAPPLICABLE,
                        state = NoteProcessingState.COMPLETED,
                        transcriptionState = NoteProcessingChainState.SUCCEEDED,
                        uploadCreatedAt = "2026-12-03T00:00:00Z",
                        uploadPhase = "Uploaded",
                    ),
                    title = title,
                )
        }
    }

    companion object {
        private const val A2_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2"
        private const val A3_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa3"
        private const val B3_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb3"
    }
}
