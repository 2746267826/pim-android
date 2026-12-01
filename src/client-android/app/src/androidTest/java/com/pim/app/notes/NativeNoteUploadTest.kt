package com.pim.app.notes

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.app.recording.*
import com.pim.core.auth.*
import com.pim.core.network.*
import com.pim.core.settings.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import java.io.ByteArrayOutputStream
import java.io.File

/** Run only on the dedicated QA emulator with the isolated loopback Test API harness. */
class NativeNoteUploadTest {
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
        assumeTrue("No isolated upload QA server supplied", supplied != null)
        base = checkNotNull(supplied)
        val target = PimServerEndpoints.from(base)
        require(target.webOrigin.host == "127.0.0.1" && target.webOrigin.port != 5858) { "QA must use its own loopback port" }
    }
    @After fun closeOwnEditor() { editor?.let { activity -> instrumentation.runOnMainSync { activity.finish() } } }

    @Test fun ordinaryAccountUploadsAllMixedMaterialBeyondFourMiBWhileEditingNewDraft() {
        login("notes-qa-alice")
        val (model, versionId) = prepare(largeAudio = true)
        val source = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(versionId)
        assertTrue(source.sizeBytes > 4 * 1024 * 1024)
        compose.runOnUiThread { model.notes.update(source.noteId) { it.withTitle("仍在编辑的新稿B") } }
        submit(versionId)
        val job = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        assertEquals(source.sizeBytes, job.uploadedBytes)
        assertEquals("仍在编辑的新稿B", model.notes.state.value.documents.getValue(source.noteId).title)
        val remote = runBlocking { reader().getNoteMaterialVersion(versionId).data!! }
        assertEquals("Uploaded", remote.upload.phase)
        assertEquals(source.inputJson, remote.inputJson); assertEquals(source.manifestJson, remote.manifestJson)
        assertEquals(source.files.map { it.sha256 }, remote.upload.files.map { it.sha256 })
        assertEquals(source.files.sumOf { it.sizeBytes }, remote.upload.files.sumOf { it.sizeBytes })
        assertEquals("上传验收固定稿A", Json.parseToJsonElement(remote.inputJson).jsonObject.getValue("note").jsonObject.string("title"))
        showLibrary(); showUploadHistory()
        compose.onNodeWithTag("note-upload-${job.id}").performScrollTo().assertIsDisplayed(); shot("uploaded-library")
    }

    @Test fun lostCompletionAcknowledgementReconcilesAfterLeavingEditorWithoutDuplicateCompletion() {
        login("notes-qa-alice")
        val (_, versionId) = prepare(false)
        val before = qa("summary")
        qa("fault?kind=complete"); submit(versionId)
        awaitPhase(versionId, NoteUploadPhase.WaitingForNetwork)
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        val job = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        assertEquals(job.totalBytes, job.uploadedBytes)
        val after = qa("summary")
        val oldCount = Json.parseToJsonElement(before).jsonObject.getValue("completedCalls").toString().toInt()
        val count = Json.parseToJsonElement(after).jsonObject.getValue("completedCalls").toString().toInt()
        assertEquals(oldCount + 1, count)
        showLibrary(); showUploadHistory()
        compose.onNodeWithTag("note-upload-${job.id}").performScrollTo().assertIsDisplayed(); shot("background-reconciled")
    }

    @Test fun accountSwitchPausesOldIntentThenOriginalOwnerCanExplicitlyResumeSameVersion() {
        login("notes-qa-alice")
        val (_, versionId) = prepare(false)
        qa("fault?kind=part"); submit(versionId)
        val captured = awaitPhase(versionId, NoteUploadPhase.WaitingForNetwork)
        login("notes-qa-bob")
        val paused = awaitPhase(versionId, NoteUploadPhase.NeedsLogin)
        assertEquals(captured.ownerId, paused.ownerId); assertEquals(captured.serverIdentity, paused.serverIdentity)
        val bob = freshTokens().snapshot(); assertNotEquals(captured.ownerId, bob.ownerId)
        try { runBlocking { reader().getNoteMaterialVersion(versionId) }; fail("Another account must not read the version") }
        catch (error: retrofit2.HttpException) { assertEquals(404, error.code()) }
        showLibrary(); showUploadHistory()
        compose.onNodeWithTag("note-upload-${captured.id}").performScrollTo(); shot("owner-paused")
        compose.onNodeWithTag("note-upload-history-close").performClick()
        login("notes-qa-alice"); showLibrary()
        showUploadHistory()
        compose.onNodeWithTag("note-upload-resume-${captured.id}").performScrollTo().performClick()
        val complete = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        assertEquals(captured.id, complete.id); assertEquals(captured.ownerId, complete.ownerId)
        assertEquals("Uploaded", runBlocking { reader().getNoteMaterialVersion(versionId).data!!.upload.phase })
    }

    @Test fun recreatedConsentRequiresNewApprovalAndDoesNotEnqueueByItself() {
        login("notes-qa-alice")
        val (_, versionId) = prepare(false)
        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithTag("note-material-versions").performClick()
        compose.onNodeWithTag("material-upload-$versionId").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-consent-check").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-submit").assertIsEnabled()
        val old = checkNotNull(editor)
        instrumentation.runOnMainSync { old.recreate() }
        compose.waitUntil(10_000) {
            instrumentation.runOnMainSync {
                editor = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<NativeNotesActivity>().firstOrNull()
            }
            editor != null && editor !== old
        }
        compose.onNodeWithTag("note-upload-consent-check").assertIsOff()
        compose.onNodeWithTag("note-upload-submit").assertIsNotEnabled()
        assertTrue(jobs.jobs().none { it.versionId == versionId })
    }

    // A02-07: hold the real /complete success for R1, save a different R2 body from the production
    // editor, then release. R2 must remain unsynced and R1's success must stay attributable to R1.
    @Test fun heldCompletionForOlderVersionLeavesNewerDraftPending() {
        login("notes-qa-alice")
        val (model, r1) = prepare(false)
        val r1Snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(r1)
        val noteId = r1Snapshot.noteId
        qa("hold?versionId=$r1")
        submit(r1)
        awaitHeld(r1)
        val heldCurrent = runBlocking { reader().getCurrentNativeNoteVersion(noteId).data!! }
        assertEquals("扣留成功应答时服务端当前版本应为 R1", r1, heldCurrent.upload.versionId)
        assertEquals(noteId, heldCurrent.upload.noteId)
        shot("r1-held-current")

        // 放行之前在正式编辑页输入不同正文，等本机磁盘保存完成后再冻结 R2。
        editBodyThroughProductionEditor("R2 正文与 R1 不同，由正式编辑页写入。")
        val r2Document = NoteFileStore(File(context.noBackupFilesDir, "notes")).read(noteId)
        assertTrue("R2 正文应已落盘", r2Document.blocks.any { it.string("text").contains("由正式编辑页写入") })
        assertTrue("R2 磁盘修订应晚于 R1", r2Document.revision > r1Snapshot.revision)
        val r2 = runBlocking { model.materials.freeze(model.notes.state.value.documents.getValue(noteId), emptyList()) }
        compose.waitUntil(30_000) { model.materials.state.value.entries.any { it.id == r2 && it.phase == NoteMaterialPhase.Ready } }
        val r2Snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(r2)
        assertTrue("R2 修订应晚于 R1", r2Snapshot.revision > r1Snapshot.revision)
        assertEquals(
            "R2 冻结稿应带正式编辑页写入的正文",
            r2Document.blocks,
            NoteMaterialStore.at(context.noBackupFilesDir).read(r2).document.blocks,
        )

        // 放行前：同篇列表行与编辑页都应显示 R2 仍待同步。
        showLibrary()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        shot("r2-pending-before-release")
        compose.onNodeWithTag("note-open-$noteId").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("材料已备好 · 未上传", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        shot("r2-editor-pending-before-release")

        qa("release?versionId=$r1")
        val uploaded = awaitPhase(r1, NoteUploadPhase.Uploaded)
        assertEquals(r1, uploaded.versionId)
        assertEquals(r1Snapshot.revision, uploaded.revision)
        assertTrue("R1 晚到成功不得覆盖 R2 的待同步状态", jobs.jobs().none { it.versionId == r2 })
        val current = runBlocking { reader().getCurrentNativeNoteVersion(noteId).data!! }
        assertEquals("服务端当前版本仍是 R1", r1, current.upload.versionId)
        assertEquals(r1Snapshot.inputJson, current.inputJson)
        assertEquals(r1Snapshot.manifestJson, current.manifestJson)

        // 列表仍以 R2 为本机最新材料：进入编辑页应显示“材料已备好 · 未上传”。
        showLibrary()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        compose.onNodeWithTag("note-open-$noteId").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("材料已备好 · 未上传", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        shot("r2-still-pending")
    }

    // A02-07: a recoverable failure shows the waiting state and concrete reason. The user needs an
    // in-place retry on that page; offering only pause is the business gap recorded here.
    @Test fun recoverableFailureShowsReasonAndInPlaceRetry() {
        login("notes-qa-alice")
        val (_, r2) = prepare(false)
        val snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(r2)
        // 持续 503 直到用例显式清除：避免自动退避重试在页面观察前把故障次数耗尽。
        qa("fault?kind=part&count=0")
        submit(r2)
        showLibrary()
        val waiting = awaitPhase(r2, NoteUploadPhase.WaitingForNetwork)
        val beforeParts = Json.parseToJsonElement(qa("summary")).jsonObject.getValue("receivedParts").jsonPrimitive.int
        showUploadHistory()
        compose.onNodeWithTag("note-upload-${waiting.id}").performScrollTo().assertIsDisplayed()
        assertTrue(
            "页面应显示等待网络或服务器确认：${compose.onAllNodesWithText("等待网络或服务器确认", substring = true).fetchSemanticsNodes().size}",
            compose.onAllNodesWithText("等待网络或服务器确认", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "等待网络时应保留具体失败原因",
            compose.onAllNodes(hasText("服务器暂时未确认保存", substring = true)).fetchSemanticsNodes().isNotEmpty(),
        )
        // 页面动作前自动重试是否已发生：失败计数与分块请求增量都可观察。
        val afterParts = Json.parseToJsonElement(qa("summary")).jsonObject.getValue("receivedParts").jsonPrimitive.int
        assertTrue("等待期间应记录失败尝试：${waiting.consecutiveFailures}", waiting.consecutiveFailures >= 1)
        shot("waiting-before-user-action")
        val directRetry = compose.onAllNodes(hasTestTag("note-upload-resume-${waiting.id}")).fetchSemanticsNodes().size
        assertTrue(
            "等待网络状态应在原失败处提供就地重试，而不是只让用户暂停；实际可点重试=$directRetry，" +
                "自动重试分块请求增量=${afterParts - beforeParts}；标题=${snapshot.noteId}",
            directRetry >= 1,
        )
    }

    // A02-07: pause during the recoverable failure, clear it, then resume from the page with the same
    // job/version; /current reads back R2's body, revision and material digests.
    @Test fun pausedFailureResumesSameJobAndVersionAndReadsBackCurrent() {
        login("notes-qa-alice")
        val (_, r2) = prepare(false)
        val snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(r2)
        val noteId = snapshot.noteId
        qa("fault?kind=part&count=0")
        submit(r2)
        showLibrary()
        val waiting = awaitPhase(r2, NoteUploadPhase.WaitingForNetwork)
        showUploadHistory()
        compose.onNodeWithTag("note-upload-${waiting.id}").performScrollTo().assertIsDisplayed()
        shot("waiting-before-pause")
        compose.onNodeWithTag("note-upload-pause-${waiting.id}").performScrollTo().performClick()
        awaitPhase(r2, NoteUploadPhase.Paused)
        qa("fault?kind=none")
        compose.onNodeWithTag("note-upload-resume-${waiting.id}").performScrollTo().performClick()
        val uploaded = awaitPhase(r2, NoteUploadPhase.Uploaded)
        assertEquals("页面继续必须沿用同一 jobId", waiting.id, uploaded.id)
        assertEquals("页面继续必须沿用同一 versionId", r2, uploaded.versionId)

        val current = runBlocking { reader().getCurrentNativeNoteVersion(noteId).data!! }
        assertEquals(noteId, current.upload.noteId)
        assertEquals(r2, current.upload.versionId)
        assertEquals(snapshot.revision, uploaded.revision)
        assertEquals(snapshot.inputJson, current.inputJson)
        assertEquals(snapshot.manifestJson, current.manifestJson)
        assertEquals("冻结稿与页面继续任务应共享同一输入摘要", digest(snapshot.inputJson), uploaded.inputSha256)
        assertEquals(digest(snapshot.inputJson), digest(current.inputJson))
        assertEquals(digest(snapshot.manifestJson), digest(current.manifestJson))
        assertEquals("上传验收固定稿A", Json.parseToJsonElement(current.inputJson).jsonObject.getValue("note").jsonObject.string("title"))
        shot("uploaded-after-pause-resume")
    }

    /** 通过正式编辑页的 Markdown 源码输入面写入正文，等仓库把新修订保存到磁盘。 */
    private fun editBodyThroughProductionEditor(text: String) {
        val activity = checkNotNull(editor)
        compose.waitUntil(10_000) { activity.model.selectedId.value != null }
        val document = activity.model.notes.state.value.documents.getValue(activity.model.selectedId.value!!)
        val blockId = document.blocks.first { it.string("kind") == "markdown" }.string("id")
        val mode = "markdown-mode-$blockId"
        if (compose.onAllNodes(hasTestTag(mode) and hasText("Markdown 源码")).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag(mode).performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag(mode) and hasText("富文本")).fetchSemanticsNodes().isNotEmpty()
            }
        }
        compose.runOnUiThread {
            val target = descendants(activity.window.decorView).filterIsInstance<MarkdownEditText>().first()
            target.requestFocus(); target.setText(text); target.setSelection(target.text.length)
        }
        compose.waitForIdle(); closeSoftKeyboard(); compose.waitForIdle()
        compose.waitUntil(20_000) {
            val note = activity.model.notes.state.value.documents.getValue(document.id)
            val saved = activity.model.notes.state.value.savedRevisions[document.id]
            saved == note.revision && note.blocks.any { it.string("text").contains(text) }
        }
    }

    private fun descendants(view: android.view.View): List<android.view.View> = listOf(view) +
        if (view is android.view.ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    }

    private fun awaitHeld(version: String) {
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            val summary = Json.parseToJsonElement(qa("summary")).jsonObject
            val held = summary.getValue("heldCalls").jsonPrimitive.int
            val heldVersion = summary.getValue("holdVersionId").let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonPrimitive.content }
            if (held >= 1 && heldVersion == version) return
            Thread.sleep(250)
        }
        fail("隔离宿主始终未扣留 $version 的 /complete 成功应答")
    }

    private fun digest(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun login(username: String) {
        showMain()
        compose.onNodeWithTag("pim-nav-settings").performClick()
        val logouts = compose.onAllNodesWithText("退出登录").fetchSemanticsNodes()
        if (logouts.isNotEmpty()) compose.onNodeWithText("退出登录").performScrollTo().performClick()
        val apiField = hasSetTextAction() and hasText("API 地址")
        compose.onNode(apiField).performScrollTo().performTextReplacement(base)
        closeSoftKeyboard()
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("用户名")).performScrollTo().performTextReplacement(username)
        compose.onNode(hasSetTextAction() and hasText("密码")).performScrollTo().performTextReplacement("password123")
        closeSoftKeyboard()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("登录") and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("登录", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitUntil(20_000) { freshTokens().snapshot().ownerName == username }
    }

    private fun prepare(largeAudio: Boolean): Pair<NotesViewModel, String> {
        compose.onNodeWithTag("pim-nav-notes").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("notes-create") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(10_000) {
            instrumentation.runOnMainSync {
                editor = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<NativeNotesActivity>().firstOrNull()
            }
            editor != null
        }
        val activity = checkNotNull(editor); val model = activity.model
        compose.waitUntil(10_000) { model.selectedId.value != null }
        val noteId = model.selectedId.value!!
        val files = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val png = ByteArrayOutputStream().also { out ->
            val bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888); bitmap.eraseColor(android.graphics.Color.BLUE)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); bitmap.recycle()
        }.toByteArray()
        val photo = files.importPhoto(noteId, png.inputStream())
        compose.runOnUiThread {
            model.notes.update(noteId) { it.withTitle("上传验收固定稿A").withBlocks(listOf(markdownBlock("# 合成课堂\n\n保留全部原文和材料。"), photo,
                withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(10f, 20f), InkPoint(80f, 90f)))))))) }
        }
        compose.waitUntil(10_000) { val note = model.notes.state.value.documents[noteId]; note != null && model.notes.state.value.savedRevisions[noteId] == note.revision }
        val sessions = if (largeAudio) {
            val recording = RecordingEngine(RecordingFileStore(File(context.noBackupFilesDir, "recordings")), RecordingPolicy(), noteId = noteId)
            val pcm = ShortArray(16_000 * 150) { (it % 1000).toShort() }; recording.append(pcm, pcm.size); recording.finish(); listOf(recording.session)
        } else emptyList()
        val versionId = runBlocking { model.materials.freeze(model.notes.state.value.documents.getValue(noteId), sessions) }
        compose.waitUntil(30_000) { model.materials.state.value.entries.any { it.id == versionId && it.phase == NoteMaterialPhase.Ready } }
        return model to versionId
    }

    private fun submit(versionId: String) {
        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithTag("note-material-versions").performClick()
        compose.onNodeWithTag("material-upload-$versionId").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-submit").assertIsNotEnabled()
        shot("consent")
        compose.onNodeWithTag("note-upload-consent-check").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-submit").performScrollTo().performClick()
    }
    private fun awaitPhase(version: String, phase: NoteUploadPhase): NoteUploadJob {
        compose.waitUntil(120_000) { jobs.jobs().any { it.versionId == version && it.phase == phase } }
        return jobs.jobs().first { it.versionId == version && it.phase == phase }
    }
    private fun showMain() {
        instrumentation.runOnMainSync { context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) }
        compose.waitForIdle()
    }
    private fun showLibrary() { showMain(); compose.onNodeWithTag("pim-nav-notes").performClick() }
    private fun showUploadHistory() {
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-top-more"))
        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithTag("notes-upload-history-open").performClick()
    }
    private fun freshTokens() = TokenManager(context)
    private fun reader(): ApiService {
        val tokens = freshTokens(); val settings = ServerSettingsStore(context, tokens)
        val identity = tokens.snapshot(); val binding = BoundUploadSession(checkNotNull(identity.serverIdentity), checkNotNull(identity.ownerId))
        val client = OkHttpClient.Builder().addInterceptor(AuthInterceptor(tokens, AuthRefreshCoordinator(tokens, AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }), settings)).build()
        return ApiClientProvider(client, Json { ignoreUnknownKeys = true }, settings).noteUploadApiService(binding)
    }
    private fun qa(path: String): String {
        val origin = PimServerEndpoints.from(base).trustedOrigin
        return OkHttpClient().newCall(Request.Builder().url("$origin/__qa/$path").build()).execute().use { response ->
            check(response.isSuccessful); response.body!!.string()
        }
    }
    private fun shot(name: String) {
        compose.waitForIdle()
        val profile = InstrumentationRegistry.getArguments().getString("nativeNotesQaProfile", "phone").replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val folder = File(context.getExternalFilesDir(null), "native-note-upload-qa").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(folder, "$profile-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
