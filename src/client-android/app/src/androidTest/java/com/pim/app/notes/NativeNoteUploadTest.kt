package com.pim.app.notes

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.Manifest
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.rule.GrantPermissionRule
import androidx.work.WorkManager
import com.pim.app.MainActivity
import com.pim.app.recording.*
import com.pim.app.ui.settings.SettingsViewModel
import com.pim.core.auth.*
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState
import com.pim.core.contract.NoteProcessingStatusDto
import com.pim.core.network.*
import com.pim.core.settings.*
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Run only on the dedicated QA emulator with the isolated loopback Test API harness. */
class NativeNoteUploadTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        // Each case owns its faults, holds, and upload jobs. The reset also releases a hold left by
        // a crashed case so the isolated host never keeps a request parked across cases.
        override fun before() { isolatedServerOnly(); qa("reset") }
        override fun after() { cleanupIsolatedFaults() }
    }).around(GrantPermissionRule.grant(*(
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.RECORD_AUDIO)
    ))).around(compose)
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext.applicationContext
    private val qaClient = OkHttpClient()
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

    private fun cleanupIsolatedFaults() {
        if (!::base.isInitialized) return
        try {
            WorkManager.getInstance(context).cancelAllWorkByTag(NoteUploadWorker.TAG)
                .result.get(10, TimeUnit.SECONDS)
        } finally {
            qa("reset")
        }
    }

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
        val materials = NoteMaterialStore.at(context.noBackupFilesDir)
        val source = materials.uploadSnapshot(versionId)
        qa("fault?kind=part"); submit(versionId)
        val captured = awaitPhase(versionId, NoteUploadPhase.WaitingForNetwork)
        login("notes-qa-bob")
        val paused = awaitPhase(versionId, NoteUploadPhase.NeedsLogin)
        assertEquals(captured.ownerId, paused.ownerId); assertEquals(captured.serverIdentity, paused.serverIdentity)
        val bob = freshTokens().snapshot(); assertNotEquals(captured.ownerId, bob.ownerId)
        assertEquals(captured.serverIdentity, bob.serverIdentity)
        try { runBlocking { reader().getNoteMaterialVersion(versionId) }; fail("Another account must not read the version") }
        catch (error: retrofit2.HttpException) { assertEquals(404, error.code()) }
        showLibrary(); showUploadHistory()
        compose.onNodeWithTag("note-upload-history-scope-all").assertIsDisplayed()
        assertUploadHidden(captured.id)
        assertEquals(paused, jobs.read(captured.id))
        assertEquals(source, materials.uploadSnapshot(versionId))
        compose.onNodeWithTag("note-upload-history-close").performClick()
        login("notes-qa-alice"); showLibrary()
        showUploadHistory()
        assertEquals(NoteUploadPhase.NeedsLogin, jobs.read(captured.id).phase)
        compose.onNodeWithTag("note-upload-resume-${captured.id}").performScrollTo().performClick()
        val complete = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        assertEquals(captured.id, complete.id); assertEquals(captured.ownerId, complete.ownerId)
        val remote = runBlocking { reader().getNoteMaterialVersion(versionId).data!! }
        assertEquals("Uploaded", remote.upload.phase)
        assertEquals(source.inputJson, remote.inputJson)
        assertEquals(source.manifestJson, remote.manifestJson)
        assertEquals(source.files.map { it.sha256 }, remote.upload.files.map { it.sha256 })
    }

    @Test fun sameAccountOnAnotherServerCannotSeePendingJobInOpenNoteOrAllHistory() {
        login("notes-qa-alice")
        val (_, versionId) = prepare(false)
        val materials = NoteMaterialStore.at(context.noBackupFilesDir)
        val source = materials.uploadSnapshot(versionId)
        qa("fault?kind=part&versionId=$versionId&count=0")
        submit(versionId)
        val job = awaitPhase(versionId, NoteUploadPhase.WaitingForNetwork)
        showLibrary()
        val openHistory = "note-upload-issue-${source.noteId}"
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag(openHistory))
        compose.onNodeWithTag(openHistory).performClick()
        compose.onNodeWithTag("note-upload-pause-${job.id}").performScrollTo().performClick()
        val paused = awaitPhase(versionId, NoteUploadPhase.Paused)
        compose.onNodeWithTag("note-upload-resume-${job.id}").performScrollTo().assertIsEnabled()

        withSecondServerFor(job) { otherBase ->
            assertEquals(job.ownerId, signInWithoutLeavingPage(job.ownerName, otherBase).ownerId)
            compose.onNodeWithTag("note-upload-history-note-${job.noteId}").assertIsDisplayed()
            assertUploadHidden(job.id)
            compose.onNodeWithTag("note-upload-history-all").performClick()
            compose.onNodeWithTag("note-upload-history-scope-all").assertIsDisplayed()
            assertUploadHidden(job.id)
            assertEquals(paused, jobs.read(job.id))
            assertEquals(source, materials.uploadSnapshot(versionId))
            assertEquals(job.ownerId, signInWithoutLeavingPage(job.ownerName, base).ownerId)
        }
        assertEquals(paused, jobs.read(job.id))
        qa("fault?kind=none")
        compose.onNodeWithTag("note-upload-resume-${job.id}").performScrollTo().assertIsEnabled().performClick()
        val uploaded = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        assertEquals(job.id, uploaded.id)
        assertEquals(job.ownerId, uploaded.ownerId)
        assertEquals(job.serverIdentity, uploaded.serverIdentity)
        val current = readCurrent(job.noteId)
        assertEquals(versionId, current.upload.currentVersionId)
        assertEquals(source.inputJson, current.inputJson)
        assertEquals(source.manifestJson, current.manifestJson)
        assertEquals(source.files.map { it.sha256 }, current.upload.files.map { it.sha256 })
    }

    private fun assertUploadHidden(id: String) {
        compose.onNodeWithTag("note-upload-loading").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-reload").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-$id").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-resume-$id").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-pause-$id").assertDoesNotExist()
    }

    @Test fun openEditorMaterialVersionHidesOriginalUploadAfterAccountSwitch() {
        val job = pauseUploadInEditor()
        val source = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(job.versionId)
        val bob = signInWithoutLeavingPage("notes-qa-bob", base)
        assertEquals(job.serverIdentity, bob.serverIdentity)
        assertNotEquals(job.ownerId, bob.ownerId)
        try { runBlocking { reader().getNoteMaterialVersion(job.versionId) }; fail("Another account must not read the version") }
        catch (error: retrofit2.HttpException) { assertEquals(404, error.code()) }
        assertForeignEditorJobHidden(job, source)
        resumeEditorUploadAsOriginalOwner(job, source)
    }

    @Test fun openEditorMaterialVersionHidesOriginalUploadOnAnotherServerWithSameOwner() {
        val job = pauseUploadInEditor()
        val source = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(job.versionId)
        withSecondServerFor(job) { otherBase ->
            val other = signInWithoutLeavingPage(job.ownerName, otherBase)
            assertEquals(job.ownerId, other.ownerId)
            assertNotEquals(job.serverIdentity, other.serverIdentity)
            assertForeignEditorJobHidden(job, source)
            resumeEditorUploadAsOriginalOwner(job, source)
        }
    }

    private fun pauseUploadInEditor(): NoteUploadJob {
        login("notes-qa-alice")
        val (_, versionId) = prepare(false)
        qa("fault?kind=part&versionId=$versionId&count=0")
        submit(versionId)
        val waiting = awaitPhase(versionId, NoteUploadPhase.WaitingForNetwork)
        openMaterialVersions()
        compose.onNodeWithTag("note-upload-pause-${waiting.id}").performScrollTo().assertIsEnabled().performClick()
        val paused = awaitPhase(versionId, NoteUploadPhase.Paused)
        awaitText("note-upload-${paused.id}", "r${paused.revision} · 后续上传已暂停")
        compose.onNodeWithTag("note-upload-resume-${paused.id}").performScrollTo().assertIsEnabled()
        return paused
    }

    private fun assertForeignEditorJobHidden(job: NoteUploadJob, source: NoteUploadSnapshot) {
        val version = hasTestTag("material-version-${job.versionId}")
        compose.onNodeWithTag("material-version-sheet").performScrollToNode(version)
        // The local version still has its own revision. No upload row may expose a second one.
        val withinVersion = hasAnyAncestor(version)
        compose.onNode(hasText("r${job.revision} · 本机材料已齐备") and withinVersion, useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("note-upload-${job.id}", useUnmergedTree = true).assertCountEquals(0)
        compose.onNode(hasText("r${job.revision} · 任务绑定原账号和服务器") and withinVersion, useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(hasText("本机材料已齐备 · 尚未加入服务器上传队列") and withinVersion, useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("note-upload-resume-${job.id}").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-pause-${job.id}").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-receipt-refresh-${job.id}").assertDoesNotExist()
        assertEquals(job, jobs.read(job.id))
        assertEquals(source, NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(job.versionId))
    }

    private fun resumeEditorUploadAsOriginalOwner(job: NoteUploadJob, source: NoteUploadSnapshot) {
        val original = signInWithoutLeavingPage(job.ownerName, base)
        assertEquals(job.ownerId, original.ownerId)
        assertEquals(job.serverIdentity, original.serverIdentity)
        awaitText("note-upload-${job.id}", "r${job.revision} · 后续上传已暂停")
        assertEquals(job, jobs.read(job.id))
        qa("fault?kind=none")
        compose.onNodeWithTag("note-upload-resume-${job.id}").performScrollTo().assertIsEnabled().performClick()
        val uploaded = awaitPhase(job.versionId, NoteUploadPhase.Uploaded)
        assertEquals(job.id, uploaded.id)
        assertEquals(listOf(job.id), jobs.jobs().filter { it.versionId == job.versionId }.map { it.id })
        val current = readCurrent(job.noteId)
        assertEquals(job.versionId, current.upload.currentVersionId)
        assertEquals(source.inputJson, current.inputJson)
        assertEquals(source.manifestJson, current.manifestJson)
        assertEquals(source.files.map { it.sha256 }, current.upload.files.map { it.sha256 })
    }

    // Use the production settings actions while the library dialog or editor sheet stays open.
    private fun signInWithoutLeavingPage(username: String, url: String): AuthSessionSnapshot {
        val sessions = EntryPointAccessors.fromApplication(context, NotesQaEntryPoint::class.java).tokens()
        compose.runOnUiThread {
            val settings = ViewModelProvider(compose.activity)[SettingsViewModel::class.java]
            settings.updateApiAddress(url)
            settings.login(username, "password123")
        }
        val origin = PimServerEndpoints.from(url).trustedOrigin
        compose.waitUntil(20_000) {
            val session = sessions.snapshot()
            session.serverIdentity == origin && session.ownerName == username
        }
        return sessions.snapshot()
    }

    private fun withSecondServerFor(job: NoteUploadJob, test: (String) -> Unit) {
        MockWebServer().use { other ->
            other.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "POST" || request.path != "/api/v1/auth/login") return MockResponse().setResponseCode(404)
                    val username = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.string("username")
                    if (username != job.ownerName) return MockResponse().setResponseCode(401)
                    return MockResponse().setHeader("Content-Type", "application/json").setBody(
                        """{"code":0,"message":"OK","timestamp":"2026-01-01T00:00:00Z","data":{"accessToken":"qa-b-access","refreshToken":"qa-b-refresh","expiresAt":"2099-01-01T00:00:00Z","user":{"id":"${job.ownerId}","username":"$username","role":"User"}}}""",
                    )
                }
            }
            other.start()
            val otherBase = other.url("/api/v1/").toString()
            assertNotEquals(job.serverIdentity, PimServerEndpoints.from(otherBase).trustedOrigin)
            test(otherBase)
        }
    }

    @Test fun uploadHistoryReadFailureKeepsOwnersRowAndReloadsSameFixedMaterialFromTheDialog() {
        login("notes-qa-alice")
        val (model, versionId) = prepare(false)
        val materials = NoteMaterialStore.at(context.noBackupFilesDir)
        val snapshot = materials.uploadSnapshot(versionId)
        submit(versionId)
        val job = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        showLibrary()
        runBlocking { model.uploads.reload() }
        showUploadHistory()
        val card = "note-upload-${job.id}"
        fun checkOwnerRow() {
            compose.onNodeWithTag(card).performScrollTo().assertIsDisplayed()
            assertTrue(textOf(card).contains("r${job.revision}"))
            assertTrue(textOf(card).contains("服务器已接收完整材料"))
        }
        val directory = File(context.noBackupFilesDir, "note-uploads").toPath()
        val original = Files.getPosixFilePermissions(directory)
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("--x------"))
            runBlocking { model.uploads.reload() }
            assertTrue(model.uploads.state.value.loadFailed)
            checkOwnerRow()
            compose.onNodeWithTag("note-upload-reload").performScrollTo().assertIsDisplayed()
        } finally {
            Files.setPosixFilePermissions(directory, original)
        }
        compose.onNodeWithTag("note-upload-reload").performClick()
        compose.waitUntil(15_000) { !model.uploads.state.value.loadFailed }
        checkOwnerRow()
        assertEquals(job, jobs.read(job.id))
        assertEquals(snapshot, materials.uploadSnapshot(versionId))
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
        val (_, r1) = prepare(false)
        val r1Snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(r1)
        val noteId = r1Snapshot.noteId
        val beforeHold = summary()
        event("hold-arm version=$r1 note=$noteId")
        qa("hold?versionId=$r1")
        assertEquals(r1, summary().getValue("holdVersionId").jsonPrimitive.content)
        event("r1-submit version=$r1")
        submit(r1)
        awaitHeld(r1, beforeHold.getValue("heldCalls").jsonPrimitive.int)
        event("r1-complete-held version=$r1")
        val heldCurrent = runBlocking { reader().getCurrentNativeNoteVersion(noteId).data!! }
        assertEquals("扣留成功应答时服务端当前版本应为 R1", r1, heldCurrent.upload.versionId)
        assertEquals(noteId, heldCurrent.upload.noteId)
        assertEquals(r1Snapshot.inputJson, heldCurrent.inputJson)
        assertEquals(r1Snapshot.manifestJson, heldCurrent.manifestJson)
        event("held-current version=${heldCurrent.upload.versionId} phase=${heldCurrent.upload.phase} current=${heldCurrent.upload.currentVersionId}")
        shot("r1-held-current")

        // 放行之前在正式编辑页输入不同正文，等本机磁盘保存完成后再冻结 R2。
        event("r2-edit-start")
        editBodyThroughProductionEditor("R2 正文与 R1 不同，由正式编辑页写入。")
        val files = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val edited = files.read(noteId)
        assertTrue("R2 正文应已落盘", edited.blocks.any { it.string("text").contains("由正式编辑页写入") })
        assertTrue("R2 磁盘修订应晚于 R1", edited.revision > r1Snapshot.revision)
        event("r2-disk revision=${edited.revision} r1=${r1Snapshot.revision}")
        val r2 = finishThroughProductionPage(noteId)
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val r2Snapshot = store.uploadSnapshot(r2)
        val r2Document = files.read(noteId)
        assertEquals(noteId, r2Snapshot.noteId)
        assertNotEquals(r1, r2)
        assertTrue("R2 修订应晚于 R1", r2Snapshot.revision > r1Snapshot.revision)
        assertEquals("结束并保存应保留刚输入的正文", edited.blocks, r2Document.blocks)
        assertEquals("R2 冻结稿应取刚由正式编辑页落盘的正文", r2Document.blocks, store.read(r2).document.blocks)
        assertEquals(r2Document.revision, r2Snapshot.revision)
        event("r2-frozen version=$r2 revision=${r2Snapshot.revision} jobs=${jobs.jobs().count { it.versionId == r2 }}")
        assertTrue("放行前 R2 不得已入上传队列", jobs.jobs().none { it.versionId == r2 })

        event("r1-release-start")
        qa("release?versionId=$r1")
        assertEquals(beforeHold.getValue("releasedCalls").jsonPrimitive.int + 1,
            summary().getValue("releasedCalls").jsonPrimitive.int)
        val uploaded = awaitPhase(r1, NoteUploadPhase.Uploaded)
        assertEquals(r1, uploaded.versionId)
        assertEquals(r1Snapshot.revision, uploaded.revision)
        event("r1-released job=${uploaded.id} version=${uploaded.versionId} phase=${uploaded.phase} failures=${uploaded.consecutiveFailures}")
        assertTrue("R1 晚到成功不得覆盖 R2 的待同步状态", jobs.jobs().none { it.versionId == r2 })
        val current = readCurrent(noteId)
        assertEquals("服务端当前版本仍是 R1", r1, current.upload.versionId)
        assertEquals(r1Snapshot.inputJson, current.inputJson)
        assertEquals(r1Snapshot.manifestJson, current.manifestJson)
        assertEquals(digest(r1Snapshot.inputJson), digest(current.inputJson))
        assertEquals(digest(r1Snapshot.manifestJson), digest(current.manifestJson))

        // 在保留 R1 历史回执的同时检查 R2 的列表和编辑页。
        showLibrary()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        val listNotice = textOf("note-sync-line-$noteId")
        event("library-notice '$listNotice'")
        val details = "note-list-status-details-$noteId"
        expandLibraryStatus(noteId)
        awaitText(details, "上传：正文待同步")
        awaitText(details, "转写：等待当前版本上传")
        awaitText(details, "整理：等待当前版本上传")
        compose.onNodeWithTag("note-list-upload-receipt-${uploaded.id}", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("notes-sort-created").performClick()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        compose.onNodeWithTag(details, useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("notes-sort-edited").performClick()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        compose.onNodeWithTag(details, useUnmergedTree = true).assertExists()
        shot("r2-library-after-release")
        showUploadHistory()
        compose.onNodeWithTag("note-upload-${uploaded.id}").performScrollTo().assertIsDisplayed()
        val historyText = textOf("note-upload-${uploaded.id}")
        event("history-card job=${uploaded.id} version=${uploaded.versionId} text='$historyText'")
        assertTrue("上传记录应把成功归属给 R1", historyText.contains("服务器已接收完整材料"))
        assertTrue("上传记录不得出现 R2 任务", jobs.jobs().none { it.versionId == r2 })
        shot("r1-history-after-release")
        compose.onNodeWithTag("note-upload-history-close").performClick()
        openFromLibrary(noteId)
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("材料已备好 · 未上传", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        event("editor-material-status '${textOf("note-material-status")}'")
        val editorNotice = textOf("note-body-sync-status")
        event("editor-body-sync '$editorNotice'")
        shot("r2-still-pending")
        val localNow = files.read(noteId)
        assertEquals("本机现稿仍是 R2", r2Document.revision, localNow.revision)
        assertTrue(localNow.blocks.any { it.string("text").contains("由正式编辑页写入") })
        assertEquals(r2Snapshot.inputJson, store.uploadSnapshot(r2).inputJson)
        assertTrue("R1 晚到后，R2 列表行应显示待同步，实际内容为 $listNotice", listNotice.contains("待同步"))
        assertTrue("R2 编辑页应显示正文待同步，实际内容为 $editorNotice", editorNotice.contains("待同步"))

        qa("fault?kind=part-unavailable&versionId=$r2&count=0")
        submit(r2)
        val failed = awaitPhase(r2, NoteUploadPhase.WaitingForNetwork)
        assertEquals(noteId, failed.noteId)
        assertEquals(r2Snapshot.revision, failed.revision)
        assertEquals(r1, readCurrent(noteId).upload.versionId)
        assertEquals(r1, readListPointer(noteId))

        showLibrary()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        awaitText("note-sync-line-$noteId", "同步需重试")
        expandLibraryStatus(noteId)
        awaitText(details, "上传：等待网络或服务器确认")
        awaitText(details, "服务器暂时未确认保存")
        compose.onNodeWithTag("note-list-upload-receipt-${uploaded.id}", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("note-upload-issue-$noteId").performScrollTo().performClick()
        val card = "note-upload-${failed.id}"
        compose.onNodeWithTag(card).performScrollTo().assertIsDisplayed()
        assertTrue(textOf(card).contains("服务器暂时未确认保存"))
        shot("r2-before-retry")

        val workManager = WorkManager.getInstance(context)
        fun workIds() = workManager.getWorkInfosForUniqueWork("note-upload-${failed.id}")
            .get(5, TimeUnit.SECONDS).map { it.id }.toSet()
        val originalWork = workIds()
        assertTrue(originalWork.isNotEmpty())
        compose.onNodeWithTag("note-upload-resume-${failed.id}")
            .performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(20_000) { (workIds() - originalWork).isNotEmpty() }
        qa("fault?kind=none")
        val confirmed = awaitPhase(r2, NoteUploadPhase.Uploaded)
        assertEquals(failed.id, confirmed.id)
        assertEquals(noteId, confirmed.noteId)
        assertEquals(r2, confirmed.versionId)
        assertEquals(r2Snapshot.revision, confirmed.revision)
        assertEquals(listOf(failed.id), jobs.jobs().filter { it.versionId == r2 }.map { it.id })
        val r2Current = readCurrent(noteId)
        assertEquals(noteId, r2Current.upload.noteId)
        assertEquals(r2, r2Current.upload.versionId)
        assertEquals(r2, r2Current.upload.currentVersionId)
        assertTrue(r2Current.upload.isCurrent)
        assertEquals(r2Snapshot.inputJson, r2Current.inputJson)
        assertEquals(r2Snapshot.manifestJson, r2Current.manifestJson)
        assertEquals(digest(r2Current.inputJson), confirmed.inputSha256)
        assertEquals(digest(r2Current.manifestJson), confirmed.manifestSha256)
        assertEquals(r2, readListPointer(noteId))
        event("r2-confirmed job=${confirmed.id} version=$r2 revision=${confirmed.revision} note=$noteId")
        compose.onNodeWithTag("note-upload-history-close").performClick()
        awaitText("note-sync-line-$noteId", "正文已同步")
        expandLibraryStatus(noteId)
        val processing = runBlocking { reader().getNoteProcessingStatus(noteId, r2).data!! }
            .toNoteProcessingStatusView(noteId, r2)
        awaitText("note-list-upload-receipt-${confirmed.id}", "整版已确认")
        awaitText(details, noteProcessingChainLine("转写", processing.asr))
        awaitText(details, noteProcessingChainLine("整理", processing.derived))
        compose.onNodeWithTag("note-list-upload-receipt-${uploaded.id}", useUnmergedTree = true).assertDoesNotExist()
        shot("r2-confirmed-library")
        compose.onNodeWithTag("note-list-status-toggle-$noteId", useUnmergedTree = true)
            .performScrollTo().performClick()
        openFromLibrary(noteId)
        awaitText("note-body-sync-status", "正文已同步")
        shot("r2-confirmed-editor")
        assertEquals(r2Document.revision, files.read(noteId).revision)
    }

    // A02-07: retry from the affected upload card while the original failure is still active.
    @Test fun recoverableFailureShowsReasonAndInPlaceRetry() {
        login("notes-qa-alice")
        val (_, r2) = prepare(false)
        val snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(r2)
        // 持续 503 直到用例显式清除：避免自动退避重试在页面观察前把故障次数耗尽。
        qa("fault?kind=part&versionId=$r2&count=0")
        submit(r2)
        showLibrary()
        val waiting = awaitPhase(r2, NoteUploadPhase.WaitingForNetwork)
        showUploadHistory()
        val card = "note-upload-${waiting.id}"
        compose.onNodeWithTag(card).performScrollTo().assertIsDisplayed()
        val problem = textOf(card)
        assertTrue("任务卡片应显示等待状态，实际内容为 $problem", problem.contains("等待网络或服务器确认"))
        assertTrue("任务卡片应显示失败原因，实际内容为 $problem", problem.contains("服务器暂时未确认保存"))
        assertTrue("等待期间应记录失败尝试：${waiting.consecutiveFailures}", waiting.consecutiveFailures >= 1)
        shot("waiting-before-user-action")
        val originalWork = uploadWorkIds(waiting.id)
        assertTrue(originalWork.isNotEmpty())
        compose.onNodeWithTag("note-upload-resume-${waiting.id}")
            .performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(20_000) { (uploadWorkIds(waiting.id) - originalWork).isNotEmpty() }
        event("direct-retry job=${waiting.id} version=$r2 revision=${snapshot.revision}")
        qa("fault?kind=none")

        val uploaded = awaitPhase(r2, NoteUploadPhase.Uploaded)
        assertEquals(waiting.id, uploaded.id)
        assertEquals(snapshot.noteId, uploaded.noteId)
        assertEquals(snapshot.revision, uploaded.revision)
        assertEquals(listOf(waiting.id), jobs.jobs().filter { it.versionId == r2 }.map { it.id })
        val current = runBlocking { reader().getCurrentNativeNoteVersion(snapshot.noteId).data!! }
        assertEquals(snapshot.noteId, current.upload.noteId)
        assertEquals(r2, current.upload.versionId)
        assertEquals(r2, current.upload.currentVersionId)
        assertEquals(snapshot.inputJson, current.inputJson)
        assertEquals(snapshot.manifestJson, current.manifestJson)
        assertEquals(digest(snapshot.inputJson), uploaded.inputSha256)
    }

    // A03/E02: the same-note sync detail must open only this note's upload records, and its retry
    // entry must reuse the existing job/version while the original failure reason stays visible.
    @Test fun sameNoteFailureOpensAssociatedUploadHistoryAndRetriesTheSameJob() {
        login("notes-qa-alice")
        val (_, versionId) = prepare(false)
        val snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(versionId)
        val noteId = snapshot.noteId
        qa("fault?kind=part&versionId=$versionId&count=0")
        submit(versionId)
        showLibrary()
        val waiting = awaitPhase(versionId, NoteUploadPhase.WaitingForNetwork)
        assertEquals(noteId, waiting.noteId)

        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        awaitText("note-sync-line-$noteId", "同步需重试")
        expandLibraryStatus(noteId)
        val details = "note-list-status-details-$noteId"
        awaitText(details, "上传：等待网络或服务器确认")
        awaitText(details, "服务器暂时未确认保存")
        compose.onNodeWithTag("note-list-status-upload-history-$noteId")
            .performScrollTo().performClick()

        compose.onNodeWithTag("note-upload-history-note-$noteId").assertIsDisplayed()
        compose.onNodeWithText("仅显示《上传验收固定稿A》关联的上传任务").assertExists()
        compose.onNodeWithTag("note-upload-${waiting.id}").performScrollTo().assertIsDisplayed()
        val jobsForNote = jobs.jobs().filter { it.noteId == noteId }
        assertEquals("关联记录应只包含本篇任务", listOf(waiting.id), jobsForNote.map { it.id })

        val originalWork = uploadWorkIds(waiting.id)
        assertTrue("等待重试时应存在原工作请求", originalWork.isNotEmpty())
        compose.onNodeWithTag("note-upload-resume-${waiting.id}")
            .performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(20_000) { (uploadWorkIds(waiting.id) - originalWork).isNotEmpty() }
        qa("fault?kind=none")
        val uploaded = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        assertEquals("重试必须沿用同一 noteId", noteId, uploaded.noteId)
        assertEquals("重试必须沿用同一 jobId", waiting.id, uploaded.id)
        assertEquals("重试必须沿用同一 versionId", versionId, uploaded.versionId)
        assertEquals(snapshot.revision, uploaded.revision)
        assertEquals(listOf(waiting.id), jobs.jobs().filter { it.versionId == versionId }.map { it.id })

        val current = runBlocking { reader().getCurrentNativeNoteVersion(noteId).data!! }
        assertEquals(noteId, current.upload.noteId)
        assertEquals(versionId, current.upload.versionId)
        assertEquals(versionId, current.upload.currentVersionId)
        assertEquals(snapshot.inputJson, current.inputJson)
        assertEquals(snapshot.manifestJson, current.manifestJson)
        assertEquals(digest(snapshot.inputJson), uploaded.inputSha256)
        assertEquals(digest(snapshot.manifestJson), uploaded.manifestSha256)
        event("same-note-retry note=$noteId job=${uploaded.id} version=$versionId revision=${uploaded.revision}")
        shot("same-note-associated-retry")
    }

    // A02-07: pause during the recoverable failure, clear it, then resume from the page with the same
    // job/version; /current reads back R2's body, revision and material digests.
    @Test fun pausedFailureResumesSameJobAndVersionAndReadsBackCurrent() {
        login("notes-qa-alice")
        val term = "materialphoto${newNoteId().take(8)}"
        val title = "照片首存 $term"
        val (model, initialVersion) = prepare(false, includePhoto = false, title = title)
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val before = store.read(initialVersion).document
        val files = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val beforeDisk = files.read(before.id)
        val text = beforeDisk.blocks.first { it.string("kind") == "markdown" }
        val bytes = syntheticPhoto()
        val photoImportStartedAt = System.currentTimeMillis()
        // Supply deterministic picker-result bytes to the same import callback used by the editor.
        compose.runOnUiThread {
            model.prepareMaterial(before.id, NoteInsertion(text.string("id"), text.string("text").length))
            model.importPhoto({ bytes.inputStream() })
        }
        compose.waitUntil(20_000) {
            model.notes.state.value.let { state ->
                val note = state.documents[before.id]
                note != null && state.savedRevisions[note.id] == note.revision &&
                    note.blocks.any { it.string("kind") == "photo" }
            }
        }
        val imported = files.read(before.id)
        val editedAt = checkNotNull(imported.lastEditedAtMillis)
        assertTrue(editedAt > checkNotNull(beforeDisk.lastEditedAtMillis))
        assertTrue(editedAt in photoImportStartedAt..System.currentTimeMillis())
        assertEquals(beforeDisk.createdAtMillis, imported.createdAtMillis)
        val photo = imported.blocks.single { it.string("kind") == "photo" }
        assertArrayEquals(bytes, model.notes.photoFile(imported.id, photo.string("assetId")).readBytes())
        event("photo-saved note=${imported.id} block=${photo.string("id")} created=${imported.createdAtMillis} edited=$editedAt")
        val activity = checkNotNull(editor)
        instrumentation.runOnMainSync { activity.finish() }
        editor = null
        runBlocking { model.notes.reload() }
        showLibrary()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-${imported.id}"))
        awaitText("note-open-${imported.id}", "最后编辑 ${noteTime(editedAt)}")
        openFromLibrary(imported.id)
        assertEquals(imported, checkNotNull(editor).model.notes.state.value.documents[imported.id])
        val r2 = finishThroughProductionPage(imported.id)
        val snapshot = store.uploadSnapshot(r2)
        val materialSavedAt = Json.parseToJsonElement(snapshot.inputJson).jsonObject
            .getValue("createdAtMillis").jsonPrimitive.long
        val noteId = snapshot.noteId
        assertEquals(imported.id, noteId)
        assertNotEquals(initialVersion, r2)
        val packagedNote = Json.parseToJsonElement(snapshot.inputJson).jsonObject.getValue("note").jsonObject
        assertEquals(editedAt, packagedNote.getValue("updatedAtMillis").jsonPrimitive.long)
        assertEquals(imported.createdAtMillis, packagedNote.getValue("createdAtMillis").jsonPrimitive.long)
        val manifest = Json.decodeFromString(NoteMaterialManifest.serializer(), snapshot.manifestJson)
        assertEquals(digest(snapshot.inputJson), manifest.inputSha256)
        val photoFile = manifest.files.single { it.kind == NoteMaterialKind.Photo }
        assertEquals(photo.string("id"), photoFile.blockId)
        assertEquals(photo.string("sha256"), photoFile.sha256)
        qa("fault?kind=part&versionId=$r2&count=0")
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
        assertEquals(title, Json.parseToJsonElement(current.inputJson).jsonObject.getValue("note").jsonObject.string("title"))
        val listRow = runBlocking {
            reader().listNativeNotes(offset = 0, limit = 50).data!!.items
                .single { it.noteId == noteId }
        }
        val searchRow = runBlocking {
            reader(forSearch = true).search(query = term, scope = "note", sort = "recent_edited").data!!.items
                .single { it.id == noteId }
        }
        fun String?.millis() = OffsetDateTime.parse(checkNotNull(this)).toInstant().toEpochMilli()
        assertEquals(r2, listRow.currentVersionId)
        assertEquals(imported.createdAtMillis, listRow.createdAt.millis())
        assertEquals(imported.createdAtMillis, searchRow.createdAt.millis())
        assertEquals(materialSavedAt, listRow.lastModifiedAt.millis())
        assertNotNull(searchRow.updatedAt)
        assertTrue(searchRow.updatedAt.millis() >= materialSavedAt)
        assertEquals(editedAt, files.read(noteId).lastEditedAtMillis)
        assertEquals(snapshot.manifestJson, store.uploadSnapshot(r2).manifestJson)
        event("photo-replayed note=$noteId version=$r2 job=${uploaded.id} edited=$editedAt")
        shot("uploaded-after-pause-resume")
    }

    @Test fun savedRecordingKeepsBothClocksAndAudioAcrossSameVersionRetry() {
        login("notes-qa-alice")
        val term = "materialaudio${newNoteId().take(8)}"
        val (model, initialVersion) = prepare(false, includePhoto = false, title = "录音首存 $term")
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val noteId = store.read(initialVersion).document.id
        val files = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val before = files.read(noteId)
        val recordings = model.recordings
        val automation = instrumentation.uiAutomation
        val accessibility = checkNotNull(automation.serviceInfo)
        val originalFlags = accessibility.flags

        val sessionId: String
        val stopClickedAt: Long
        try {
            accessibility.flags = originalFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = accessibility
            compose.onNodeWithTag("note-start-recording").assertIsEnabled().performClick()
            compose.waitUntil(20_000) {
                recordings.state.value.session?.let { it.noteId == noteId && it.active && it.samples >= 3200 } == true
            }
            sessionId = checkNotNull(recordings.state.value.session).id
            clickRecordingControl("更多文档操作")
            clickRecordingControl("本篇录音")
            stopClickedAt = clickRecordingControl("停止这次录音")
            compose.waitUntil(20_000) {
                val state = model.notes.state.value
                val saved = state.documents[noteId]
                !recordings.state.value.active && saved != null &&
                    state.savedRevisions[noteId] == saved.revision && sessionId in saved.materialSavedRecordings
            }
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("note-recordings-sheet").fetchSemanticsNodes().isEmpty()
            }
        } finally {
            recordings.state.value.session?.takeIf { it.noteId == noteId && it.active }?.let { active ->
                instrumentation.runOnMainSync { RecordingController.finish(context, active.id) }
            }
            accessibility.flags = originalFlags
            automation.serviceInfo = accessibility
        }
        val session = checkNotNull(recordings.state.value.session)
        assertEquals(sessionId, session.id)
        assertEquals(noteId, session.noteId)
        assertEquals(RecordingPhase.Completed, session.phase)
        assertTrue("录音应已持久落盘并可纳入材料", session.materializable)
        val originalAudio = recordings.audioFiles(session).single().readBytes()
        val afterStop = files.read(noteId)
        val stoppedAt = checkNotNull(afterStop.lastEditedAtMillis)
        assertTrue("编辑时间应来自材料页停止操作", stoppedAt in stopClickedAt..System.currentTimeMillis())
        assertFalse("停止录音阶段整篇尚未结束", afterStop.source.containsKey("endedAtMillis"))
        assertEquals(before.createdAtMillis, afterStop.createdAtMillis)
        assertEquals(before.blocks, afterStop.blocks)
        assertEquals(before.revision + 1, afterStop.revision)
        assertEquals(stoppedAt, afterStop.materialSavedRecordings[session.id])

        val versionId = finishThroughProductionPage(noteId)
        val frozen = store.read(versionId)
        val snapshot = store.uploadSnapshot(versionId)
        val materialSavedAt = Json.parseToJsonElement(snapshot.inputJson).jsonObject
            .getValue("createdAtMillis").jsonPrimitive.long
        assertEquals(listOf(session.id), frozen.recordings.map { it.id })
        assertEquals(before.blocks, frozen.document.blocks)
        assertEquals(before.createdAtMillis, frozen.document.createdAtMillis)
        assertEquals(stoppedAt, frozen.note.getValue("updatedAtMillis").jsonPrimitive.long)
        val audioIndex = snapshot.files.indexOfFirst { it.kind == NoteMaterialKind.AudioChunk }
        assertTrue("固定包应包含录音字节", audioIndex >= 0)
        val audio = snapshot.files[audioIndex]
        assertEquals(session.id, audio.recordingId)
        assertEquals(materialDigest(originalAudio.inputStream()), audio.sha256)
        event("recording-saved note=$noteId session=${session.id} version=$versionId created=${before.createdAtMillis} edited=$stoppedAt")

        val beforeUpload = summary()
        qa("fault?kind=part-unavailable&versionId=$versionId&count=0")
        submit(versionId)
        showLibrary()
        val waiting = awaitPhase(versionId, NoteUploadPhase.WaitingForNetwork)
        val blocked = summary()
        assertEquals(beforeUpload.getValue("receivedParts"), blocked.getValue("receivedParts"))
        assertEquals(beforeUpload.getValue("completedCalls"), blocked.getValue("completedCalls"))
        assertTrue(blocked.getValue("faultedCalls").jsonPrimitive.int > beforeUpload.getValue("faultedCalls").jsonPrimitive.int)
        showUploadHistory()
        val originalWork = uploadWorkIds(waiting.id)
        assertTrue(originalWork.isNotEmpty())
        compose.onNodeWithTag("note-upload-resume-${waiting.id}").performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(20_000) { (uploadWorkIds(waiting.id) - originalWork).isNotEmpty() }
        qa("fault?kind=none")
        val uploaded = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        assertEquals(waiting.id, uploaded.id)
        assertEquals(versionId, uploaded.versionId)
        assertEquals(snapshot.revision, uploaded.revision)
        assertEquals(digest(snapshot.inputJson), uploaded.inputSha256)
        assertEquals(digest(snapshot.manifestJson), uploaded.manifestSha256)
        val afterRetry = summary()
        assertTrue(afterRetry.getValue("receivedParts").jsonPrimitive.int > blocked.getValue("receivedParts").jsonPrimitive.int)
        assertEquals(blocked.getValue("completedCalls").jsonPrimitive.int + 1, afterRetry.getValue("completedCalls").jsonPrimitive.int)

        val current = readCurrent(noteId)
        assertEquals(versionId, current.upload.currentVersionId)
        assertEquals(snapshot.inputJson, current.inputJson)
        assertEquals(snapshot.manifestJson, current.manifestJson)
        val download = runBlocking { reader().downloadNoteMaterialFile(versionId, audioIndex) }
        assertTrue("原录音字节应能从当前版下载", download.isSuccessful)
        val recoveredAudio = checkNotNull(download.body()).use { it.bytes() }
        assertArrayEquals(originalAudio, recoveredAudio)
        val listRow = runBlocking { reader().listNativeNotes(offset = 0, limit = 50).data!!.items.single { it.noteId == noteId } }
        val searchRow = runBlocking { reader(forSearch = true).search(query = term, scope = "note").data!!.items.single { it.id == noteId } }
        fun String?.millis() = OffsetDateTime.parse(checkNotNull(this)).toInstant().toEpochMilli()
        assertEquals(versionId, listRow.currentVersionId)
        assertEquals(before.createdAtMillis, listRow.createdAt.millis())
        assertEquals(before.createdAtMillis, searchRow.createdAt.millis())
        assertEquals(materialSavedAt, listRow.lastModifiedAt.millis())
        assertNotNull(searchRow.updatedAt)
        assertTrue(searchRow.updatedAt.millis() >= materialSavedAt)
        assertEquals(stoppedAt, files.read(noteId).lastEditedAtMillis)
        event("recording-replayed note=$noteId session=${session.id} version=$versionId job=${uploaded.id} sha256=${audio.sha256}")
    }

    // A02-09/e139 §10: the first save of a new recording owns the note's edit clock. The real
    // processing entry points may only advance the transcription and organization task clocks;
    // the creation clock, first-save clock, original body and frozen manifest stay unchanged.
    @Test fun processedRecordingAdvancesOnlyTheTwoTaskClocks() {
        login("notes-qa-alice")
        val term = "e139process${newNoteId().take(8)}"
        val (_, initialVersion) = prepare(false, includePhoto = false, title = "处理后读回 $term")
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val noteId = store.read(initialVersion).document.id
        val files = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val before = files.read(noteId)
        val recordings = checkNotNull(editor).model.recordings

        val samples = ShortArray(RecordingPolicy.SAMPLE_RATE) { (it % 1024 - 512).toShort() }
        val session = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            recordings.start(noteId)
            recordings.append(samples, samples.size)
            recordings.finish()
            checkNotNull(recordings.state.value.session)
        }
        val stoppedAt = System.currentTimeMillis()
        val materialSaves = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java).materialSaves()
        assertTrue("首次停止录音应记账一次", runBlocking { materialSaves.accountStopped(noteId, session.id, stoppedAt) })
        val versionId = finishThroughProductionPage(noteId)
        val frozen = store.read(versionId)
        val snapshot = store.uploadSnapshot(versionId)
        val materialSavedAt = Json.parseToJsonElement(snapshot.inputJson).jsonObject
            .getValue("createdAtMillis").jsonPrimitive.long
        assertEquals(listOf(session.id), frozen.recordings.map { it.id })
        assertEquals(before.createdAtMillis, frozen.document.createdAtMillis)
        assertEquals(before.blocks, frozen.document.blocks)
        assertEquals(stoppedAt, frozen.note.getValue("updatedAtMillis").jsonPrimitive.long)

        val models = configureLoopbackModels()
        event("processing-models note=$noteId text=${models.getValue("textModelId").jsonPrimitive.content} asr=${models.getValue("transcriptionModelId").jsonPrimitive.content}")
        submit(versionId)
        val uploaded = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        val currentBefore = readCurrent(noteId)
        assertEquals(versionId, currentBefore.upload.versionId)
        assertEquals(snapshot.inputJson, currentBefore.inputJson)
        assertEquals(snapshot.manifestJson, currentBefore.manifestJson)
        val listBefore = runBlocking { reader().listNativeNotes(offset = 0, limit = 50).data!!.items.single { it.noteId == noteId } }
        val searchBefore = runBlocking { reader(forSearch = true).search(query = term, scope = "note").data!!.items.single { it.id == noteId } }
        fun String?.millis() = OffsetDateTime.parse(checkNotNull(this)).toInstant().toEpochMilli()
        assertEquals(before.createdAtMillis, listBefore.createdAt.millis())
        assertEquals(before.createdAtMillis, searchBefore.createdAt.millis())
        assertEquals(materialSavedAt, listBefore.lastModifiedAt.millis())
        assertNotNull(searchBefore.updatedAt)
        assertTrue(searchBefore.updatedAt.millis() >= materialSavedAt)

        val accepted = apiJson("POST", "native-notes/processing/start", buildJsonObject {
            put("noteId", noteId)
            put("versionId", versionId)
        }).getValue("data").jsonObject
        val processingId = accepted.getValue("processingId").jsonPrimitive.content
        val asrTaskId = accepted.getValue("asr").jsonObject.getValue("taskId").jsonPrimitive.content
        val derivedTaskId = accepted.getValue("derived").jsonObject.getValue("taskId").jsonPrimitive.content
        assertEquals(noteId, accepted.getValue("noteId").jsonPrimitive.content)
        assertEquals(versionId, accepted.getValue("versionId").jsonPrimitive.content)
        val owner = checkNotNull(freshTokens().snapshot().ownerId)
        event("processing-accepted note=$noteId version=$versionId processing=$processingId asr=$asrTaskId derived=$derivedTaskId")

        var status = runBlocking { reader().getNoteProcessingStatus(noteId, versionId).data!! }
        val deadline = System.currentTimeMillis() + 180_000
        while (status.state != NoteProcessingState.COMPLETED && System.currentTimeMillis() < deadline) {
            val receipt = driveProcessing(owner, asrTaskId, derivedTaskId)
            event("processing-drive note=$noteId receipt=$receipt")
            status = runBlocking { reader().getNoteProcessingStatus(noteId, versionId).data!! }
            if (status.state == NoteProcessingState.COMPLETED) break
            Thread.sleep(1_000)
        }
        assertEquals("处理应以两条链路成功结束：$status", NoteProcessingState.COMPLETED, status.state)
        assertEquals(NoteProcessingChainState.SUCCEEDED, status.asr.state)
        assertEquals(NoteProcessingChainState.SUCCEEDED, status.derived.state)
        assertEquals(asrTaskId, status.asr.taskId)
        assertEquals(derivedTaskId, status.derived.taskId)

        val asr = runBlocking { reader().getNoteAsrTask(asrTaskId).data!! }
        assertEquals("Succeeded", asr.phase)
        assertEquals(noteId, asr.noteId)
        assertEquals(versionId, asr.versionId)
        assertTrue("转写应处理实际录音分片", asr.totalSamples > 0)
        assertEquals(asr.totalSamples, asr.completedSamples)
        val segments = runBlocking { reader().getNoteAsrSegments(asrTaskId, offset = 0, limit = 20).data!!.items }
        assertTrue(
            "同一 recordingId 的转写分片应成功并带固定回环文本",
            segments.any {
                it.recordingId == session.id && it.status == "Succeeded" &&
                    (it.transcript ?: "").contains("真实浏览器核对")
            }
        )
        val derived = runBlocking { reader().getNoteDerivedTask(derivedTaskId).data!! }
        assertEquals("Succeeded", derived.phase)
        assertEquals(noteId, derived.noteId)
        assertEquals(versionId, derived.sourceVersionId)
        assertEquals(asrTaskId, derived.asrTaskId)
        assertNotEquals(stoppedAt, asr.updatedAt.millis())
        assertNotEquals(stoppedAt, derived.updatedAt.millis())
        assertNotEquals(stoppedAt, status.updatedAt.millis())

        val currentAfter = readCurrent(noteId)
        assertEquals(versionId, currentAfter.upload.versionId)
        assertEquals(snapshot.inputJson, currentAfter.inputJson)
        assertEquals(snapshot.manifestJson, currentAfter.manifestJson)
        assertEquals(digest(snapshot.manifestJson), digest(currentAfter.manifestJson))
        val localAfter = files.read(noteId)
        assertEquals(before.createdAtMillis, localAfter.createdAtMillis)
        assertEquals(stoppedAt, localAfter.lastEditedAtMillis)
        assertEquals(before.blocks, localAfter.blocks)
        val listAfter = runBlocking { reader().listNativeNotes(offset = 0, limit = 50).data!!.items.single { it.noteId == noteId } }
        val searchAfter = runBlocking {
            reader(forSearch = true).search(query = "真实浏览器核对", scope = "note").data!!.items.single { it.id == noteId }
        }
        assertEquals(versionId, listAfter.currentVersionId)
        assertEquals(before.createdAtMillis, listAfter.createdAt.millis())
        assertEquals(before.createdAtMillis, searchAfter.createdAt.millis())
        assertEquals(materialSavedAt, listAfter.lastModifiedAt.millis())
        assertEquals(searchBefore.updatedAt, searchAfter.updatedAt)
        assertTrue(
            "全文搜索应命中转写字段而不是只回写终态",
            searchAfter.fieldLocations.orEmpty().any { it.field == "transcript" }
        )
        event(
            "processing-readback note=$noteId version=$versionId job=${uploaded.id} processing=$processingId " +
                "asr=$asrTaskId@${asr.updatedAt} derived=$derivedTaskId@${derived.updatedAt} " +
                "created=${before.createdAtMillis} edited=$stoppedAt transcriptHit=${searchAfter.snippet.take(80)}"
        )
    }

    // F06: read the same fixed version from the production library row. The complete upload
    // receipt is separate from ASR and derived state; ASR can advance while derived still waits.
    @Test fun f06LibraryShowsUploadReceiptAndIndependentProcessingProgress() {
        val marker = "f06${newNoteId().take(8)}"
        val originalToken = "F06-ORIGINAL-$marker"
        val (noteId, versionId, sessionId) = prepareRecordingMaterial(
            "F06 同篇状态 $marker",
            "# F06 固定原文 $marker\n\n$originalToken",
        )
        configureLoopbackModels()
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val files = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val original = store.read(versionId)
        val snapshot = store.uploadSnapshot(versionId)
        val uploaded = submitAndAwaitUploaded(versionId)
        event(
            "f06-source android=${Build.MANUFACTURER}/${Build.MODEL} sdk=${Build.VERSION.SDK_INT} " +
                "app=${context.packageManager.getPackageInfo(context.packageName, 0).versionName} " +
                "api=$base note=$noteId version=$versionId revision=${snapshot.revision} " +
                "job=${uploaded.id} session=$sessionId"
        )

        showLibrary()
        expandLibraryStatus(noteId)
        val details = "note-list-status-details-$noteId"
        awaitText("note-list-upload-receipt-${uploaded.id}", "整版已确认")
        val beforeStart = readProcessing(noteId, versionId)
        assertEquals("上传完整时处理任务尚未完成", NoteProcessingState.PENDINGPROCESSING, beforeStart.state)
        assertEquals(NoteProcessingChainState.PENDINGSTART, beforeStart.asr.state)
        assertEquals(NoteProcessingChainState.PENDINGSTART, beforeStart.derived.state)
        val beforeStartView = beforeStart.toNoteProcessingStatusView(noteId, versionId)
        awaitText(details, noteProcessingChainLine("转写", beforeStartView.asr))
        awaitText(details, noteProcessingChainLine("整理", beforeStartView.derived))
        shot("f06-upload-complete-tasks-pending")

        val owner = checkNotNull(freshTokens().snapshot().ownerId)
        val (processingId, asrTaskId, derivedTaskId) = startManualProcessing(noteId, versionId)
        val queued = awaitProcessing(noteId, versionId) {
            it.asr.state == NoteProcessingChainState.QUEUED &&
                it.derived.state == NoteProcessingChainState.WAITINGFORASR
        }
        assertEquals(NoteProcessingState.PROCESSING, queued.state)
        event(
            "f06-started note=$noteId version=$versionId processing=$processingId " +
                "asr=$asrTaskId derived=$derivedTaskId state=${queued.state} " +
                "asrState=${queued.asr.state} derivedState=${queued.derived.state}"
        )
        refreshLibraryProcessing(noteId)
        val queuedView = queued.toNoteProcessingStatusView(noteId, versionId)
        awaitText(details, noteProcessingChainLine("转写", queuedView.asr))
        awaitText(details, noteProcessingChainLine("整理", queuedView.derived))
        shot("f06-tasks-queued")

        val asrReceipt = driveProcessing(owner, asrTaskId, derivedTaskId, stage = "asr")
        val asrDone = awaitProcessing(noteId, versionId) {
            it.asr.state == NoteProcessingChainState.SUCCEEDED &&
                it.derived.state == NoteProcessingChainState.WAITINGFORASR
        }
        assertEquals("转写完成时整理仍未开始", NoteProcessingState.PARTIALLYCOMPLETED, asrDone.state)
        event(
            "f06-asr-advanced note=$noteId receipt=$asrReceipt state=${asrDone.state} " +
                "asrState=${asrDone.asr.state} derivedState=${asrDone.derived.state}"
        )
        refreshLibraryProcessing(noteId)
        val asrDoneView = asrDone.toNoteProcessingStatusView(noteId, versionId)
        awaitText(details, noteProcessingChainLine("转写", asrDoneView.asr))
        awaitText(details, noteProcessingChainLine("整理", asrDoneView.derived))
        awaitText("note-list-upload-receipt-${uploaded.id}", "整版已确认")
        shot("f06-asr-done-derived-waiting")

        val derivedReceipt = driveProcessing(owner, asrTaskId, derivedTaskId, stage = "derived")
        val complete = awaitProcessing(noteId, versionId) { it.state == NoteProcessingState.COMPLETED }
        event(
            "f06-derived-advanced note=$noteId receipt=$derivedReceipt state=${complete.state} " +
                "asrState=${complete.asr.state} derivedState=${complete.derived.state} " +
                "artifacts=${complete.artifacts.map { it.artifactId }}"
        )
        refreshLibraryProcessing(noteId)
        val completeView = complete.toNoteProcessingStatusView(noteId, versionId)
        awaitText(details, noteProcessingChainLine("转写", completeView.asr))
        awaitText(details, noteProcessingChainLine("整理", completeView.derived))
        awaitText("note-list-upload-receipt-${uploaded.id}", "整版已确认")
        shot("f06-both-complete")

        // A newer fixed version owns a different task identity. The earlier success must not be
        // displayed as the current material's completed processing.
        showLibrary()
        openFromLibrary(noteId)
        editBodyThroughProductionEditor("F06 新版本正文 $marker")
        val edited = files.read(noteId)
        assertTrue("新版本磁盘修订应晚于固定版本", edited.revision > snapshot.revision)
        val newerVersion = finishThroughProductionPage(noteId, notVersion = versionId)
        val newerSnapshot = store.uploadSnapshot(newerVersion)
        assertEquals(noteId, newerSnapshot.noteId)
        assertNotEquals(versionId, newerVersion)
        assertTrue(newerSnapshot.revision > snapshot.revision)
        assertEquals("旧固定包在编辑后应保持输入字节", snapshot.inputJson, store.uploadSnapshot(versionId).inputJson)
        assertEquals("旧固定包在编辑后应保持清单字节", snapshot.manifestJson, store.uploadSnapshot(versionId).manifestJson)
        assertEquals("旧固定包在编辑后应保持正文", original.document.blocks, store.read(versionId).document.blocks)
        val newerUpload = submitAndAwaitUploaded(newerVersion)
        val newerStatus = readProcessing(noteId, newerVersion)
        assertNotEquals("旧版本成功不得填成新版本完成", NoteProcessingState.COMPLETED, newerStatus.state)
        assertNotEquals(NoteProcessingChainState.SUCCEEDED, newerStatus.asr.state)
        assertNotEquals(complete.asr.taskId, newerStatus.asr.taskId)
        assertNotEquals(complete.derived.taskId, newerStatus.derived.taskId)
        val stillOld = readProcessing(noteId, versionId)
        assertEquals(NoteProcessingState.COMPLETED, stillOld.state)
        assertEquals(asrTaskId, stillOld.asr.taskId)
        assertEquals(derivedTaskId, stillOld.derived.taskId)
        showLibrary()
        expandLibraryStatus(noteId)
        awaitText("note-list-upload-receipt-${newerUpload.id}", "整版已确认")
        val newerView = newerStatus.toNoteProcessingStatusView(noteId, newerVersion)
        awaitText(details, noteProcessingChainLine("转写", newerView.asr))
        awaitText(details, noteProcessingChainLine("整理", newerView.derived))
        assertFalse("新版本行不得显示旧版本完成态", textOf(details).contains("转写：已完成"))
        event(
            "f06-version-isolation note=$noteId fixed=$versionId newer=$newerVersion " +
                "fixedRev=${snapshot.revision} newerRev=${newerSnapshot.revision} " +
                "fixedState=${stillOld.state} newerState=${newerStatus.state} newerUpload=${newerUpload.id}"
        )
        shot("f06-newer-version-isolated")
    }

    // F06 failure: the upload receipt stays complete while ASR exposes its actual failure and the
    // derived chain remains waiting; the list must not synthesize a completed state.
    @Test fun f06LibraryShowsAsrFailureWhileUploadReceiptStaysComplete() {
        val marker = "f06fail${newNoteId().take(8)}"
        val (noteId, versionId, _) = prepareRecordingMaterial(
            "F06 失败状态 $marker",
            "# F06 失败原文 $marker",
        )
        configureLoopbackModels()
        val uploaded = submitAndAwaitUploaded(versionId)
        val owner = checkNotNull(freshTokens().snapshot().ownerId)
        val (processingId, asrTaskId, derivedTaskId) = startManualProcessing(noteId, versionId)
        setModelAudioFailure(true)
        try {
            val receipt = runCatching { driveProcessing(owner, asrTaskId, derivedTaskId) }
                .getOrElse { error ->
                    event("f06-failure-drive-error ${error.message}")
                    "error:${error.message}"
                }
            val failed = awaitProcessing(noteId, versionId, timeoutMillis = 120_000) {
                it.asr.state == NoteProcessingChainState.NEEDSATTENTION ||
                    it.asr.state == NoteProcessingChainState.STOPPED
            }
            assertEquals(NoteProcessingState.NEEDSATTENTION, failed.state)
            assertTrue("ASR 失败应带可读原因", failed.asr.errors.isNotEmpty())
            assertEquals(NoteProcessingChainState.WAITINGFORASR, failed.derived.state)
            event(
                "f06-failure note=$noteId version=$versionId processing=$processingId " +
                    "asr=$asrTaskId derived=$derivedTaskId receipt=$receipt state=${failed.state} " +
                    "asrState=${failed.asr.state} errors=${failed.asr.errors}"
            )
            showLibrary()
            expandLibraryStatus(noteId)
            val details = "note-list-status-details-$noteId"
            awaitText("note-list-upload-receipt-${uploaded.id}", "整版已确认")
            refreshLibraryProcessing(noteId)
            val view = failed.toNoteProcessingStatusView(noteId, versionId)
            awaitText(details, noteProcessingChainLine("转写", view.asr))
            awaitText(details, noteProcessingChainLine("整理", view.derived))
            assertTrue("列表应显示失败原因", textOf(details).contains(failed.asr.errors.first()))
            shot("f06-asr-failure")
        } finally {
            setModelAudioFailure(false)
            setModelDelays(0, 50)
        }
    }

    // B13: keep a real ASR job running (and the pipeline held before derived), save a different
    // revision of the same note through the production editor, then release. The fixed A package
    // and A's outputs stay on A; B reopens with the new body.
    @Test fun b13EditingDuringProcessingKeepsFixedInputAndOutputOnOriginal() {
        val marker = "b13${newNoteId().take(8)}"
        val originalToken = "B13-ORIGINAL-$marker"
        val editToken = "B13-EDITED-$marker"
        val (noteId, versionId, sessionId) = prepareRecordingMaterial(
            "B13 处理期间续编 $marker",
            "# B13 固定原文 $marker\n\n$originalToken",
        )
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val files = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val original = store.read(versionId)
        val snapshot = store.uploadSnapshot(versionId)
        assertTrue("固定原文应包含 A 标记", original.document.blocks.any { it.string("text").contains(originalToken) })
        val uploaded = submitAndAwaitUploaded(versionId)
        configureLoopbackModels()
        val owner = checkNotNull(freshTokens().snapshot().ownerId)
        val (processingId, asrTaskId, derivedTaskId) = startManualProcessing(noteId, versionId)
        setModelDelays(audioMs = 20_000, textMs = 50)
        val heldBefore = summary().getValue("processingHeld").jsonPrimitive.int
        val executor = Executors.newSingleThreadExecutor()
        val releaseFuture = executor.submit<String> {
            driveProcessing(owner, asrTaskId, derivedTaskId, holdAfterAsr = true)
        }
        try {
            val running = awaitProcessing(noteId, versionId, timeoutMillis = 90_000) {
                it.asr.state == NoteProcessingChainState.RUNNING
            }
            event(
                "b13-asr-running note=$noteId version=$versionId processing=$processingId " +
                    "asr=$asrTaskId derived=$derivedTaskId state=${running.state} " +
                    "uploadJob=${uploaded.id} session=$sessionId"
            )
            showLibrary()
            openFromLibrary(noteId)
            editBodyThroughProductionEditor("$editToken 处理期间新增正文")
            val edited = files.read(noteId)
            assertEquals(noteId, edited.id)
            assertTrue("编辑后的本机修订应晚于固定版本", edited.revision > snapshot.revision)
            assertTrue("编辑正文应已落盘", edited.blocks.any { it.string("text").contains(editToken) })
            val newerVersion = finishThroughProductionPage(noteId, notVersion = versionId)
            val newerSnapshot = store.uploadSnapshot(newerVersion)
            val newerDocument = files.read(noteId)
            assertEquals(noteId, newerSnapshot.noteId)
            assertNotEquals(versionId, newerVersion)
            assertTrue(newerSnapshot.revision > snapshot.revision)
            assertEquals(newerDocument.revision, newerSnapshot.revision)
            assertTrue("B 包应含新增正文", newerSnapshot.inputJson.contains(editToken))
            assertEquals("处理期间编辑不得改写固定包输入", snapshot.inputJson, store.uploadSnapshot(versionId).inputJson)
            assertEquals("处理期间编辑不得改写固定包清单", snapshot.manifestJson, store.uploadSnapshot(versionId).manifestJson)
            assertEquals("处理期间编辑不得改写固定包正文", original.document.blocks, store.read(versionId).document.blocks)
            val serverDuring = readCurrent(noteId)
            assertEquals("服务器当前仍应指向固定版本 A", versionId, serverDuring.upload.versionId)
            assertEquals(versionId, serverDuring.upload.currentVersionId)
            assertEquals(snapshot.inputJson, serverDuring.inputJson)
            assertEquals(snapshot.manifestJson, serverDuring.manifestJson)
            assertTrue("B 在释放前不得自动入上传队列", jobs.jobs().none { it.versionId == newerVersion })
            awaitProcessingHeld(heldBefore)
            val during = readProcessing(noteId, versionId)
            assertEquals(NoteProcessingChainState.SUCCEEDED, during.asr.state)
            assertEquals(NoteProcessingChainState.WAITINGFORASR, during.derived.state)
            assertEquals(NoteProcessingState.PARTIALLYCOMPLETED, during.state)
            event(
                "b13-edited note=$noteId fixed=$versionId newer=$newerVersion " +
                    "fixedRev=${snapshot.revision} newerRev=${newerSnapshot.revision} " +
                    "during=${during.state} asrState=${during.asr.state} derivedState=${during.derived.state}"
            )
            qa("processing-release")
            val receipt = releaseFuture.get(3, TimeUnit.MINUTES)
            event("b13-released note=$noteId receipt=$receipt")
            val completed = awaitProcessing(noteId, versionId, timeoutMillis = 180_000) {
                it.state == NoteProcessingState.COMPLETED
            }
            assertEquals(NoteProcessingChainState.SUCCEEDED, completed.asr.state)
            assertEquals(NoteProcessingChainState.SUCCEEDED, completed.derived.state)
            assertEquals(versionId, completed.versionId)
            event(
                "b13-complete note=$noteId version=$versionId processing=${completed.processingId} " +
                    "asr=$asrTaskId derived=$derivedTaskId artifacts=${completed.artifacts.map { it.artifactId }}"
            )
        } finally {
            runCatching { qa("processing-release") }
            setModelDelays(0, 50)
            setModelAudioFailure(false)
            executor.shutdownNow()
        }

        val asr = runBlocking { reader().getNoteAsrTask(asrTaskId).data!! }
        assertEquals(noteId, asr.noteId)
        assertEquals(versionId, asr.versionId)
        assertEquals(digest(snapshot.inputJson), asr.inputSha256)
        assertEquals(digest(snapshot.manifestJson), asr.manifestSha256)
        val segments = runBlocking { reader().getNoteAsrSegments(asrTaskId, offset = 0, limit = 20).data!!.items }
        assertTrue(
            "A 的转写分片仍应关联 A 的录音",
            segments.any {
                it.recordingId == sessionId && it.status == "Succeeded" &&
                    (it.transcript ?: "").contains("真实浏览器核对")
            }
        )
        val derived = runBlocking { reader().getNoteDerivedTask(derivedTaskId).data!! }
        assertEquals(noteId, derived.noteId)
        assertEquals(versionId, derived.sourceVersionId)
        assertEquals(asrTaskId, derived.asrTaskId)
        assertEquals(digest(snapshot.inputJson), derived.inputSha256)
        assertEquals(digest(snapshot.manifestJson), derived.manifestSha256)
        val serverAfter = readCurrent(noteId)
        assertEquals(versionId, serverAfter.upload.versionId)
        assertEquals(snapshot.inputJson, serverAfter.inputJson)
        assertEquals(snapshot.manifestJson, serverAfter.manifestJson)
        assertEquals(original.document.blocks, store.read(versionId).document.blocks)

        showLibrary()
        openFromLibrary(noteId)
        val reopened = files.read(noteId)
        assertTrue("B 重开应读到新增正文", reopened.blocks.any { it.string("text").contains(editToken) })
        compose.waitUntil(10_000) {
            editor?.model?.notes?.state?.value?.documents?.get(noteId)
                ?.blocks?.any { it.string("text").contains(editToken) } == true
        }
        event(
            "b13-readback note=$noteId fixed=$versionId asr=$asrTaskId@${asr.updatedAt} " +
                "derived=$derivedTaskId@${derived.updatedAt} recording=$sessionId reopenedRev=${reopened.revision}"
        )
        shot("b13-b-reopened")
    }

    private fun prepareRecordingMaterial(title: String, body: String): Triple<String, String, String> {
        login("notes-qa-alice")
        disableAutoProcessing()
        val (_, initialVersion) = prepare(false, includePhoto = false, title = title, body = body)
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val noteId = store.read(initialVersion).document.id
        val recordings = checkNotNull(editor).model.recordings
        val samples = ShortArray(RecordingPolicy.SAMPLE_RATE) { (it % 1024 - 512).toShort() }
        val session = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            recordings.start(noteId)
            recordings.append(samples, samples.size)
            recordings.finish()
            checkNotNull(recordings.state.value.session)
        }
        val stoppedAt = System.currentTimeMillis()
        val materialSaves = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java).materialSaves()
        assertTrue("首次停止录音应记账一次", runBlocking { materialSaves.accountStopped(noteId, session.id, stoppedAt) })
        val versionId = finishThroughProductionPage(noteId)
        return Triple(noteId, versionId, session.id)
    }

    private fun disableAutoProcessing() {
        val current = apiJson("GET", "native-notes/processing/preferences").getValue("data").jsonObject
        if (current.getValue("autoProcessingEnabled").jsonPrimitive.content == "false") return
        apiJson("PUT", "native-notes/processing/preferences", buildJsonObject {
            put("autoProcessingEnabled", false)
            put("expectedRevision", current.getValue("revision").jsonPrimitive.content)
        })
    }

    private fun submitAndAwaitUploaded(versionId: String): NoteUploadJob {
        submit(versionId)
        return awaitPhase(versionId, NoteUploadPhase.Uploaded)
    }

    private fun startManualProcessing(noteId: String, versionId: String): Triple<String, String, String> {
        val accepted = apiJson("POST", "native-notes/processing/start", buildJsonObject {
            put("noteId", noteId)
            put("versionId", versionId)
        }).getValue("data").jsonObject
        return Triple(
            accepted.getValue("processingId").jsonPrimitive.content,
            accepted.getValue("asr").jsonObject.getValue("taskId").jsonPrimitive.content,
            accepted.getValue("derived").jsonObject.getValue("taskId").jsonPrimitive.content,
        )
    }

    private fun readProcessing(noteId: String, versionId: String): NoteProcessingStatusDto =
        checkNotNull(runBlocking { reader().getNoteProcessingStatus(noteId, versionId).data })

    private fun awaitProcessing(
        noteId: String,
        versionId: String,
        timeoutMillis: Long = 90_000,
        predicate: (NoteProcessingStatusDto) -> Boolean,
    ): NoteProcessingStatusDto {
        val deadline = System.currentTimeMillis() + timeoutMillis
        var last: NoteProcessingStatusDto? = null
        while (System.currentTimeMillis() < deadline) {
            last = readProcessing(noteId, versionId)
            if (predicate(last)) return last
            Thread.sleep(250)
        }
        fail("处理状态未达预期，最后状态：$last")
        return checkNotNull(last)
    }

    private fun refreshLibraryProcessing(noteId: String) {
        val details = "note-list-status-details-$noteId"
        expandLibraryStatus(noteId)
        val refresh = (hasText("刷新处理状态") or hasText("重试读取处理状态")) and
            hasAnyAncestor(hasTestTag(details))
        compose.onNode(refresh, useUnmergedTree = true).performScrollTo().performClick()
    }

    private fun awaitProcessingHeld(previous: Int) {
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            if (summary().getValue("processingHeld").jsonPrimitive.int > previous) return
            Thread.sleep(250)
        }
        fail("隔离宿主未进入处理窗口")
    }

    private fun setModelDelays(audioMs: Int, textMs: Int) {
        modelControl("delay", buildJsonObject {
            put("audioDelayMs", audioMs)
            put("textDelayMs", textMs)
        })
    }

    private fun setModelAudioFailure(enabled: Boolean) {
        modelControl("audio-fail", buildJsonObject { put("enabled", enabled) })
    }

    private fun modelControl(path: String, body: JsonObject) {
        val modelUrl = checkNotNull(InstrumentationRegistry.getArguments().getString("nativeNotesQaModelUrl")) {
            "No isolated loopback model URL supplied"
        }
        val request = Request.Builder()
            .url("$modelUrl/control/$path")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        qaClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { "model control $path -> HTTP ${response.code}: $text" }
        }
    }

    private fun configureLoopbackModels(): JsonObject {
        val modelUrl = InstrumentationRegistry.getArguments().getString("nativeNotesQaModelUrl")
        require(!modelUrl.isNullOrBlank()) { "No isolated loopback model URL supplied" }
        val admin = rawLogin("notes-qa-root")
        fun saveModel(name: String, model: String, capabilities: List<String>, preset: String? = null): String {
            val body = buildJsonObject {
                put("name", name)
                put("baseUrl", "$modelUrl/v1/")
                put("model", model)
                put("enabled", true)
                putJsonArray("capabilities") { capabilities.forEach { add(JsonPrimitive(it)) } }
                put("timeoutSeconds", 30)
                put("maxOutputTokens", 1024)
                put("apiKey", UUID.randomUUID().toString())
                if (preset != null) put("asrPresetId", preset)
            }
            return apiJsonAs(admin, "POST", "ai/models", body)
                .getValue("data").jsonObject.getValue("id").jsonPrimitive.content
        }
        val suffix = newNoteId().take(8)
        val textId = saveModel("e139 Android processing $suffix", "e139-android-vision", listOf("Text", "Vision"))
        val asrId = saveModel("e139 Android transcription $suffix", "mimo-v2.5-asr", listOf("Transcription"), "mimo-asr")
        val revision = apiJsonAs(admin, "GET", "ai/model-settings")
            .getValue("data").jsonObject.getValue("revision").jsonPrimitive.content
        apiJsonAs(admin, "PUT", "ai/model-settings", buildJsonObject {
            put("expectedRevision", revision)
            put("enabled", true)
            put("textModelId", textId)
            put("visionModelId", textId)
            put("transcriptionModelId", asrId)
            put("noteOrganizationModelId", textId)
        })
        val configured = apiJsonAs(admin, "GET", "ai/model-settings").getValue("data").jsonObject
        assertEquals(asrId, configured.getValue("transcriptionModelId").jsonPrimitive.content)
        assertEquals(textId, configured.getValue("noteOrganizationModelId").jsonPrimitive.content)
        return buildJsonObject {
            put("textModelId", textId)
            put("transcriptionModelId", asrId)
        }
    }

    private fun rawLogin(username: String): String {
        val origin = PimServerEndpoints.from(base).trustedOrigin
        val request = Request.Builder()
            .url("$origin/api/v1/auth/login")
            .post(buildJsonObject {
                put("username", username)
                put("password", "password123")
            }.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return qaClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { "login $username -> HTTP ${response.code}: $text" }
            val root = Json.parseToJsonElement(text).jsonObject
            check(root.getValue("code").jsonPrimitive.int == 0) { "login $username -> $text" }
            root.getValue("data").jsonObject.getValue("accessToken").jsonPrimitive.content
        }
    }

    private fun apiJson(method: String, path: String, body: JsonObject? = null): JsonObject =
        apiJsonAs(checkNotNull(freshTokens().getAccessToken()), method, path, body)

    private fun apiJsonAs(token: String, method: String, path: String, body: JsonObject? = null): JsonObject {
        val origin = PimServerEndpoints.from(base).trustedOrigin
        val builder = Request.Builder().url("$origin/api/v1/$path").header("Authorization", "Bearer $token")
        when (method) {
            "GET" -> builder.get()
            "POST" -> builder.post((body ?: buildJsonObject { }).toString().toRequestBody("application/json".toMediaType()))
            "PUT" -> builder.put((body ?: buildJsonObject { }).toString().toRequestBody("application/json".toMediaType()))
            else -> error("Unsupported API method $method")
        }
        return qaClient.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { "$method $path -> HTTP ${response.code}: $text" }
            val root = Json.parseToJsonElement(text).jsonObject
            check(root.getValue("code").jsonPrimitive.int == 0) { "$method $path -> $text" }
            root
        }
    }

    private fun driveProcessing(
        owner: String,
        asrTaskId: String,
        derivedTaskId: String,
        stage: String = "both",
        holdAfterAsr: Boolean = false,
    ): String {
        val origin = PimServerEndpoints.from(base).trustedOrigin
        val url = buildString {
            append("$origin/__qa/processing-run?owner=$owner&asrTaskId=$asrTaskId&derivedTaskId=$derivedTaskId")
            if (stage != "both") append("&stage=$stage")
            if (holdAfterAsr) append("&holdAfterAsr=true")
        }
        val request = Request.Builder()
            .url(url)
            .get()
            .build()
        val client = qaClient.newBuilder()
            .readTimeout(5, TimeUnit.MINUTES)
            .callTimeout(6, TimeUnit.MINUTES)
            .build()
        return client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { "processing-run -> HTTP ${response.code}: $text" }
            text
        }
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

    // Audio frames can keep Compose busy while these controls remain usable.
    private fun clickRecordingControl(label: String): Long {
        val automation = instrumentation.uiAutomation
        val appPackage = context.packageName
        fun findLabel(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isVisibleToUser && node.packageName?.toString() == appPackage &&
                (node.text?.toString() == label || node.contentDescription?.toString() == label)
            ) return node
            for (index in 0 until node.childCount) {
                val match = node.getChild(index)?.let(::findLabel)
                if (match != null) return match
            }
            return null
        }

        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            compose.mainClock.advanceTimeByFrame()
            val roots = automation.windows.mapNotNull { it.root }
            val match = roots.firstNotNullOfOrNull(::findLabel)
            var control = match
            while (control != null && !control.isClickable) control = control.parent
            if (control != null && control.isVisibleToUser && control.isEnabled) {
                val clickedAt = System.currentTimeMillis()
                if (control.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return clickedAt
            }
            SystemClock.sleep(100)
        }
        val visibleLabels = automation.windows.mapNotNull { it.root }.flatMap { root ->
            buildList {
                fun collect(node: AccessibilityNodeInfo) {
                    if (node.isVisibleToUser && node.packageName?.toString() == appPackage) {
                        node.text?.toString()?.takeIf(String::isNotBlank)?.let(::add)
                        node.contentDescription?.toString()?.takeIf(String::isNotBlank)?.let(::add)
                    }
                    for (index in 0 until node.childCount) node.getChild(index)?.let(::collect)
                }
                collect(root)
            }
        }.distinct().take(80)
        error("录音期间未能点击可见控件：$label；当前窗口可见文本：$visibleLabels")
    }

    private fun finishThroughProductionPage(noteId: String, notVersion: String? = null): String {
        val model = checkNotNull(editor).model
        compose.onNodeWithTag("note-finish").assertIsEnabled().performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("note-confirm-finish").assertIsDisplayed().performClick()
        compose.waitUntil(30_000) {
            val completion = model.completion.value ?: return@waitUntil false
            completion.versionId != notVersion &&
                model.materials.state.value.entries.any { it.id == completion.versionId && it.phase == NoteMaterialPhase.Ready }
        }
        val completion = checkNotNull(model.completion.value)
        assertEquals(noteId, completion.noteId)
        compose.onNodeWithTag("note-continue-editing").performClick()
        return completion.versionId
    }

    private fun textOf(tag: String): String {
        val node = hasTestTag(tag)
        return compose.onAllNodes(node or hasAnyAncestor(node), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            .joinToString(" ") { it.text }
    }

    private fun awaitText(tag: String, text: String) {
        compose.waitUntil(20_000) { textOf(tag).contains(text) }
    }

    private fun expandLibraryStatus(noteId: String) {
        val toggle = "note-list-status-toggle-$noteId"
        val details = "note-list-status-details-$noteId"
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag(toggle))
        if (compose.onAllNodesWithTag(details, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithTag(toggle, useUnmergedTree = true).performClick()
        }
        compose.onNodeWithTag(details, useUnmergedTree = true).assertExists()
    }

    private fun openFromLibrary(noteId: String) {
        val previous = editor
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
        compose.onNodeWithTag("note-open-$noteId").performClick()
        compose.waitUntil(10_000) {
            instrumentation.runOnMainSync {
                editor = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<NativeNotesActivity>().firstOrNull()
            }
            editor?.model?.selectedId?.value == noteId
        }
        if (previous != null && previous !== editor) instrumentation.runOnMainSync { previous.finish() }
    }

    private fun readCurrent(noteId: String) = runBlocking { reader().getCurrentNativeNoteVersion(noteId).data!! }

    private fun readListPointer(noteId: String) = runBlocking {
        reader().listNativeNotes(offset = 0, limit = 50).data!!.items.single { it.noteId == noteId }.currentVersionId
    }

    private fun awaitHeld(version: String, previousCalls: Int) {
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            val summary = summary()
            val held = summary.getValue("heldCalls").jsonPrimitive.int
            val heldVersion = summary.getValue("holdVersionId").let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonPrimitive.content }
            if (held > previousCalls && heldVersion == version) return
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
        compose.onNodeWithTag("settings-entry-account-server").performScrollTo().performClick()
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

    private fun prepare(
        largeAudio: Boolean,
        includePhoto: Boolean = true,
        title: String = "上传验收固定稿A",
        body: String = "# 合成课堂\n\n保留全部原文和材料。",
    ): Pair<NotesViewModel, String> {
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
        val blocks = buildList {
            add(markdownBlock(body))
            if (includePhoto) add(files.importPhoto(noteId, syntheticPhoto().inputStream()))
            add(withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(10f, 20f), InkPoint(80f, 90f)))))))
        }
        compose.runOnUiThread {
            model.notes.update(noteId) { it.withTitle(title).withBlocks(blocks) }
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

    private fun syntheticPhoto(): ByteArray = ByteArrayOutputStream().also { output ->
        val bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLUE)
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
    }.toByteArray()

    private fun openMaterialVersions() {
        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithTag("note-material-versions").performClick()
    }

    private fun submit(versionId: String) {
        openMaterialVersions()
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
    private fun uploadWorkIds(jobId: String): Set<UUID> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork("note-upload-$jobId")
            .get(5, TimeUnit.SECONDS).map { it.id }.toSet()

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
    private fun reader(forSearch: Boolean = false): ApiService {
        val tokens = freshTokens(); val settings = ServerSettingsStore(context, tokens)
        val identity = tokens.snapshot(); val binding = BoundUploadSession(checkNotNull(identity.serverIdentity), checkNotNull(identity.ownerId))
        val client = OkHttpClient.Builder().addInterceptor(AuthInterceptor(tokens, AuthRefreshCoordinator(tokens, AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }), settings)).build()
        val provider = ApiClientProvider(client, Json { ignoreUnknownKeys = true }, settings)
        return if (forSearch) provider.noteSearchApiService(binding) else provider.noteUploadApiService(binding)
    }
    private fun summary() = Json.parseToJsonElement(qa("summary")).jsonObject

    private fun event(message: String) { qa("event", message) }

    private fun qa(path: String, body: String? = null): String {
        val origin = PimServerEndpoints.from(base).trustedOrigin
        val request = Request.Builder().url("$origin/__qa/$path")
        if (body != null) request.post(body.toRequestBody())
        return qaClient.newCall(request.build()).execute().use { response ->
            check(response.isSuccessful); response.body!!.string()
        }
    }
    private fun shot(name: String) {
        compose.waitForIdle()
        val profile = InstrumentationRegistry.getArguments().getString("nativeNotesQaProfile", "phone").replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val folder = File(context.filesDir, "native-note-upload-qa").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(folder, "$profile-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
