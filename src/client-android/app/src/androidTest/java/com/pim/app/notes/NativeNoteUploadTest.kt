package com.pim.app.notes

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.Manifest
import android.os.Build
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.rule.GrantPermissionRule
import androidx.work.WorkManager
import com.pim.app.MainActivity
import com.pim.app.recording.*
import com.pim.core.auth.*
import com.pim.core.network.*
import com.pim.core.settings.*
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.OffsetDateTime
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
        NoteRetentionStaging.deletionOverrideForTest = null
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
        val workManager = WorkManager.getInstance(context)
        fun workIds() = workManager.getWorkInfosForUniqueWork("note-upload-${waiting.id}")
            .get(5, TimeUnit.SECONDS).map { it.id }.toSet()
        val originalWork = workIds()
        assertTrue(originalWork.isNotEmpty())
        compose.onNodeWithTag("note-upload-resume-${waiting.id}")
            .performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(20_000) { (workIds() - originalWork).isNotEmpty() }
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
        assertEquals(editedAt, listRow.lastModifiedAt.millis())
        assertEquals(editedAt, searchRow.updatedAt.millis())
        assertEquals(editedAt, files.read(noteId).lastEditedAtMillis)
        assertEquals(snapshot.manifestJson, store.uploadSnapshot(r2).manifestJson)
        event("photo-replayed note=$noteId version=$r2 job=${uploaded.id} edited=$editedAt")
        shot("uploaded-after-pause-resume")
    }

    // Q07/F03 普通分支：完整 Uploaded 后清理本机固定副本；服务器版本和逐文件摘要仍可独立读回。
    @Test fun uploadedVersionCleansLocalCopiesAndCloudVersionRemainsReadable() {
        login("notes-qa-alice")
        val (model, versionId) = prepare(false, audioSeconds = 1)
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val snapshot = store.uploadSnapshot(versionId)
        val noteId = snapshot.noteId
        val inputSha256 = digest(snapshot.inputJson)
        val manifestSha256 = digest(snapshot.manifestJson)
        val history = File(context.noBackupFilesDir, "notes/.edit-history/$noteId.json")
        val historyWasPresent = history.isFile
        event(
            "ordinary-identity account=notes-qa-alice server=${PimServerEndpoints.from(base).trustedOrigin} " +
                "note=$noteId version=$versionId input=$inputSha256 manifest=$manifestSha256",
        )

        submit(versionId)
        val uploaded = awaitPhase(versionId, NoteUploadPhase.Uploaded)
        assertEquals(versionId, uploaded.versionId)
        assertEquals(inputSha256, uploaded.inputSha256)
        assertEquals(manifestSha256, uploaded.manifestSha256)

        // 编辑页仍占用本机原件时不得清理；关闭正式编辑页后才允许尝试。
        val localNotes = File(context.noBackupFilesDir, "notes/$noteId")
        assertTrue("编辑期间原件必须保留", localNotes.isDirectory)
        instrumentation.runOnMainSync { checkNotNull(editor).finish() }
        editor = null
        showMain()
        showLibrary()
        compose.waitUntil(120_000) {
            jobs.read(uploaded.id).retention.state in setOf(NoteRetentionState.Cleaned, NoteRetentionState.Failed)
        }
        val retained = jobs.read(uploaded.id)
        assertEquals("普通 Uploaded 应完成本机清理：${retained.retention.reason}", NoteRetentionState.Cleaned, retained.retention.state)
        assertNull(retained.problem)
        assertNotNull("回执元数据必须保留", retained.serverUpload)
        assertEquals(inputSha256, retained.inputSha256)
        assertEquals(manifestSha256, retained.manifestSha256)
        assertNotNull(retained.retention.cloudVerifiedAtMillis)
        assertFalse("笔记正文应清理", localNotes.exists())
        assertFalse("固定版本应清理", File(context.noBackupFilesDir, "note-material-versions/$versionId").exists())
        snapshot.recordings.forEach { session ->
            assertFalse("本次录音应清理", File(context.noBackupFilesDir, "recordings/${session.id}").exists())
        }
        if (historyWasPresent) assertFalse("编辑历史应随正文清理", history.exists())
        event("ordinary-clean version=$versionId job=${uploaded.id} bytes=${retained.retention.releasedBytes} paths=${retained.retention.deletedPaths}")

        // 云端独立读回：版本字段逐字一致，且每个文件都能下载并通过固定 SHA-256。
        val remote = runBlocking { reader().getNoteMaterialVersion(versionId).data!! }
        assertEquals("Uploaded", remote.upload.phase)
        assertTrue(remote.upload.isCurrent)
        assertEquals(versionId, remote.upload.currentVersionId)
        assertEquals(snapshot.inputJson, remote.inputJson)
        assertEquals(snapshot.manifestJson, remote.manifestJson)
        assertEquals(inputSha256, digest(remote.inputJson))
        assertEquals(manifestSha256, digest(remote.manifestJson))
        assertEquals(snapshot.files.map { it.path to it.sha256 }, remote.upload.files.map { it.path to it.sha256 })
        val api = reader()
        snapshot.files.forEachIndexed { index, file ->
            val response = runBlocking { api.downloadNoteMaterialFile(versionId, index) }
            assertTrue("云端文件应可读回：${file.path} (HTTP ${response.code()})", response.isSuccessful)
            val bytes = checkNotNull(response.body()).bytes()
            assertEquals("云端文件长度：${file.path}", file.sizeBytes, bytes.size.toLong())
            assertEquals("云端文件摘要：${file.path}", file.sha256, digestBytes(bytes))
        }
        shot("uploaded-cleaned-cloud-readable")

        // 笔记库的云端入口仍可按需恢复整份笔记；不是只剩一个无法打开的回执。
        showLibrary()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-cloud-refresh"))
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("notes-cloud-refresh") and isEnabled())
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-cloud-refresh").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("cloud-note-open-$noteId")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("cloud-note-open-$noteId"))
        compose.onNodeWithTag("cloud-note-open-$noteId").performClick()
        compose.waitUntil(60_000) { File(context.noBackupFilesDir, "notes/$noteId/note.json").isFile }
        assertEquals("上传验收固定稿A", NoteFileStore(File(context.noBackupFilesDir, "notes")).read(noteId).title)
        shot("uploaded-cloud-restored")

        returnToMainSettings()
        compose.onNodeWithTag("settings-retention").performScrollTo().assertExists()
        compose.onNodeWithTag("settings-retention-record-$versionId").performScrollTo().assertExists()
        assertTrue(textOf("settings-retention-record-$versionId").contains("已清理"))
        shot("uploaded-retention-settings")
    }

    // Q07/F09 冲突分支：完整 Conflict 保留双方本机原件；只有本机显式选版并得到服务端
    // Uploaded/current 回执后，才清理被选为当前版的候选副本，另一版继续留存且云端可读。
    @Test fun completeConflictKeepsBothCopiesAndExplicitLocalResolutionCleansOnlyResolvedCandidate() {
        login("notes-qa-alice")
        val (model, versionA) = prepare(false, audioSeconds = 1)
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val snapshotA = store.uploadSnapshot(versionA)
        val noteId = snapshotA.noteId
        val inputA = digest(snapshotA.inputJson)
        val manifestA = digest(snapshotA.manifestJson)
        submit(versionA)
        awaitPhase(versionA, NoteUploadPhase.Uploaded)

        editBodyThroughProductionEditor("B 版本正文，用于制造另一当前版本。")
        val versionB = finishThroughProductionPage(noteId)
        val snapshotB = store.uploadSnapshot(versionB)
        val inputB = digest(snapshotB.inputJson)
        val manifestB = digest(snapshotB.manifestJson)
        editBodyThroughProductionEditor("C 版本正文，冲突候选保留本机原件。")
        val versionC = finishThroughProductionPage(noteId)
        val snapshotC = store.uploadSnapshot(versionC)
        val inputC = digest(snapshotC.inputJson)
        val manifestC = digest(snapshotC.manifestJson)
        val deps = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
        val target = checkNotNull(deps.uploads().target())
        val jobs = NoteUploadStore.at(context.noBackupFilesDir)
        // 在 B 成为当前版之前固定 C 的 stale base=A，之后才启动 C，服务端必须判为 Conflict。
        val conflictJob = jobs.create(snapshotC, target.binding.serverIdentity, target.binding.ownerId, target.name)
        assertEquals(versionA, conflictJob.baseVersionId)
        event(
            "conflict-identity account=notes-qa-alice server=${target.binding.serverIdentity} note=$noteId " +
                "a=$versionA inputA=$inputA manifestA=$manifestA " +
                "b=$versionB inputB=$inputB manifestB=$manifestB " +
                "c=$versionC inputC=$inputC manifestC=$manifestC job=${conflictJob.id}",
        )

        submit(versionB)
        awaitPhase(versionB, NoteUploadPhase.Uploaded)
        runBlocking { deps.uploads().resume(conflictJob.id) }
        val conflict = awaitPhase(versionC, NoteUploadPhase.Conflict)

        val noteFolder = File(context.noBackupFilesDir, "notes/$noteId")
        fun assertAllLocalCopiesPresent(stage: String) {
            assertTrue("$stage：本机正文必须保留", noteFolder.isDirectory)
            listOf(versionA, versionB, versionC).forEach { version ->
                assertTrue("$stage：固定版本 $version 必须保留",
                    File(context.noBackupFilesDir, "note-material-versions/$version").isDirectory)
            }
            snapshotC.recordings.forEach { session ->
                assertTrue("$stage：冲突候选录音必须保留",
                    File(context.noBackupFilesDir, "recordings/${session.id}").isDirectory)
            }
        }
        assertAllLocalCopiesPresent("收到完整 Conflict 后")
        assertEquals("Conflict", conflict.serverUpload?.phase)
        assertTrue(conflict.serverUpload?.hasConflict == true)

        fun assertCloudVersionReadable(snapshot: NoteUploadSnapshot, expectedPhase: String) {
            val remote = runBlocking { reader().getNoteMaterialVersion(snapshot.versionId).data!! }
            assertEquals(snapshot.inputJson, remote.inputJson)
            assertEquals(snapshot.manifestJson, remote.manifestJson)
            assertEquals(digest(snapshot.inputJson), digest(remote.inputJson))
            assertEquals(digest(snapshot.manifestJson), digest(remote.manifestJson))
            assertEquals(snapshot.versionId, remote.upload.versionId)
            assertEquals(snapshot.noteId, remote.upload.noteId)
            assertEquals(expectedPhase, remote.upload.phase)
            assertEquals(snapshot.files.map { it.path to it.sha256 }, remote.upload.files.map { it.path to it.sha256 })
            val api = reader()
            snapshot.files.forEachIndexed { index, file ->
                val response = runBlocking { api.downloadNoteMaterialFile(snapshot.versionId, index) }
                assertTrue("${snapshot.versionId} ${file.path} 应可独立读回", response.isSuccessful)
                val bytes = checkNotNull(response.body()).bytes()
                assertEquals(file.sizeBytes, bytes.size.toLong())
                assertEquals(file.sha256, digestBytes(bytes))
            }
        }
        assertCloudVersionReadable(snapshotA, "Uploaded")
        assertCloudVersionReadable(snapshotB, "Uploaded")
        assertCloudVersionReadable(snapshotC, "Conflict")
        event("conflict-readback a=$versionA b=$versionB c=$versionC job=${conflict.id}")
        shot("conflict-both-copies")

        // 多次核对/重启式重试仍必须保护冲突双方与共享引用。
        repeat(2) {
            runBlocking { deps.retention().attemptNow(conflict.id) }
            assertAllLocalCopiesPresent("重复核对第 ${it + 1} 次后")
        }
        assertEquals(versionB, runBlocking { reader().getCurrentNativeNoteVersion(noteId).data!! }.upload.versionId)
        assertEquals("Conflict", runBlocking { reader().getNoteMaterialVersion(versionC).data!! }.upload.phase)

        // 关闭编辑页后重试：未解决冲突仍保护所有本机副本。
        instrumentation.runOnMainSync { checkNotNull(editor).finish() }
        editor = null
        showMain()
        showLibrary()
        runBlocking { deps.retention().retryNow() }
        assertAllLocalCopiesPresent("关闭编辑页并重试后")

        // 本机显式选择 C。服务端 promote 回执确认 C 为 Uploaded/current 后才允许清理 C。
        val message = runBlocking { deps.uploads().promoteConflict(conflict.id, versionC) }
        assertTrue(message.contains("已保留本机固定版本"))
        val resolved = jobs.read(conflict.id)
        assertEquals(NoteUploadPhase.Uploaded, resolved.phase)
        assertNotNull(resolved.localResolutionEvidence)
        assertFalse(resolved.serverUpload?.hasConflict ?: true)
        assertTrue(resolved.serverUpload?.isCurrent == true)
        assertEquals(versionC, resolved.serverUpload?.currentVersionId)
        runBlocking { deps.retention().retryNow() }
        compose.waitUntil(30_000) { jobs.read(conflict.id).retention.state == NoteRetentionState.Cleaned }

        assertFalse("显式选中的候选副本应清理", File(context.noBackupFilesDir, "note-material-versions/$versionC").exists())
        assertFalse("候选正文对应已上传修订，可随该版本清理", noteFolder.exists())
        assertTrue("未选中的历史版本本机副本应继续保留",
            File(context.noBackupFilesDir, "note-material-versions/$versionA").isDirectory)
        assertTrue("未选中的历史版本本机副本应继续保留",
            File(context.noBackupFilesDir, "note-material-versions/$versionB").isDirectory)
        snapshotC.recordings.forEach { session ->
            assertTrue("仍被历史版本引用的录音不得清理",
                File(context.noBackupFilesDir, "recordings/${session.id}").isDirectory)
        }
        assertEquals(versionC, runBlocking { reader().getCurrentNativeNoteVersion(noteId).data!! }.upload.versionId)
        assertCloudVersionReadable(snapshotA, "Uploaded")
        assertCloudVersionReadable(snapshotB, "Uploaded")
        assertCloudVersionReadable(snapshotC, "Uploaded")
        event("conflict-resolved-cleaned c=$versionC retained=$versionA,$versionB")
        shot("conflict-resolution-cleaned")
    }

    // Q07 隔离：旧候选集合确定后，另一固定版本才登记相同 SHA-256；清理的最终引用
    // 复核与删除必须在同一临界区完成，保留新版本仍需要的 Blob 并支持逐块读回。
    @Test fun lateBlobReferenceAtCleanupGateKeepsSharedMaterial() {
        login("notes-qa-alice")
        val uniquePhotoColor = 0xFF000000.toInt() or (System.nanoTime().toInt() and 0x00FFFFFF)
        val (_, versionA) = prepare(false, audioSeconds = 1, photoColor = uniquePhotoColor)
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val snapshotA = store.uploadSnapshot(versionA)
        val noteId = snapshotA.noteId
        submit(versionA)
        val job = awaitPhase(versionA, NoteUploadPhase.Uploaded)
        compose.waitUntil(30_000) { jobs.read(job.id).retention.state == NoteRetentionState.Protected }
        // 编辑页占用仍在，自动清理被挡住；这里固定清理入口拿到的旧候选集合。
        val staleCandidates = snapshotA.files.map { it.sha256 }
        val oldScan = store.blobHashesReferencedElsewhere(versionA)
        val later = NoteFileStore(File(context.noBackupFilesDir, "notes")).read(noteId).nextRevision()
        val input = store.create(later, snapshotA.recordings)
        store.prepare(input.id)
        val late = input.id
        val snapshotLate = store.uploadSnapshot(late)
        val shared = snapshotA.files.map { it.sha256 }.toSet()
            .intersect(snapshotLate.files.map { it.sha256 }.toSet())
        assertTrue("晚到固定版本必须与已清理版本共享材料", shared.isNotEmpty())
        val uniquePhoto = snapshotA.files.first { it.kind == NoteMaterialKind.Photo }.sha256
        assertTrue("晚到固定版本必须共享本次唯一照片：$uniquePhoto", uniquePhoto in shared)
        assertTrue("旧引用扫描必须发生在晚到版本登记之前", uniquePhoto !in oldScan)
        event("late-blob-registered version=$late note=$noteId shared=${shared.size}")

        val cleanup = store.deleteUnreferencedBlobsForVersion(versionA, staleCandidates)

        assertTrue("原子复核后共享 Blob 不应报告删除失败：${cleanup.failures}", cleanup.failures.isEmpty())
        assertEquals(emptyList<String>(), cleanup.failedHashes)
        shared.forEach { hash ->
            assertTrue("晚到登记引用的 Blob 必须保留：$hash",
                File(context.noBackupFilesDir, "note-material-versions/blobs/$hash").isFile)
        }
        snapshotLate.files.forEachIndexed { index, file ->
            if (file.sha256 in shared) {
                val part = store.uploadPart(late, index, 0, 1_048_576)
                assertEquals("晚到固定版本应能读回共享材料：${file.path}",
                    minOf(file.sizeBytes, 1_048_576L), part.size.toLong())
            }
        }
        event("late-blob-kept a=$versionA late=$late shared=${shared.size} job=${job.id}")
        shot("late-blob-kept")
    }

    // Q07 隔离：最终复核之后、删除提交之前仍允许登记编辑占用；该占用必须保留原件，
    // 释放后同一任务的正式手动入口仍能完成清理。
    @Test fun lateEditorHoldAtCleanupGateProtectsUntilManualRetry() {
        login("notes-qa-alice")
        val (_, versionA) = prepare(false, audioSeconds = 1)
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val snapshot = store.uploadSnapshot(versionA)
        val noteId = snapshot.noteId
        submit(versionA)
        val job = awaitPhase(versionA, NoteUploadPhase.Uploaded)
        compose.waitUntil(30_000) { jobs.read(job.id).retention.state == NoteRetentionState.Protected }
        val deps = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
        val guard = deps.usage().acquire("version:$versionA")
        val attemptsBeforeClose = jobs.read(job.id).retention.attempts
        var late: java.io.Closeable? = null
        try {
            finishEditorAndAwaitHoldRelease(noteId)
            awaitBackgroundRetentionAttempt(job.id, attemptsBeforeClose)
            val guarded = jobs.read(job.id)
            assertEquals(NoteRetentionState.Protected, guarded.retention.state)
            assertTrue("自动清理必须被版本占用挡住：${guarded.retention.reason}",
                guarded.retention.reason.orEmpty().contains("固定版本"))
        } finally {
            guard.close()
        }
        val engine = retentionEngine(
            usage = deps.usage(),
            beforeRetirement = { late = deps.usage().acquire("note:$noteId") },
        )
        val protected = runBlocking { engine.attempt(job.id) }

        try {
            assertEquals(NoteRetentionState.Protected, protected.retention.state)
            assertNotNull("最终复核边界必须允许登记晚到占用", late)
            assertTrue(protected.retention.reason.orEmpty().contains("占用"))
            assertTrue(File(context.noBackupFilesDir, "notes/$noteId").isDirectory)
            assertTrue(File(context.noBackupFilesDir, "note-material-versions/$versionA").isDirectory)
            assertTrue(File(context.noBackupFilesDir, "recordings/${snapshot.recordings.first().id}").isDirectory)
            event("late-hold-protected job=${job.id} version=$versionA reason=${protected.retention.reason}")

            late!!.close()
            runBlocking { deps.retention().retryNow() }
            compose.waitUntil(30_000) { jobs.read(job.id).retention.state == NoteRetentionState.Cleaned }
            val cleaned = jobs.read(job.id)
            assertFalse(File(context.noBackupFilesDir, "notes/$noteId").exists())
            assertFalse(File(context.noBackupFilesDir, "note-material-versions/$versionA").exists())
            val remote = runBlocking { reader().getNoteMaterialVersion(versionA).data!! }
            assertEquals("Uploaded", remote.upload.phase)
            assertEquals(snapshot.inputJson, remote.inputJson)
            assertEquals(snapshot.manifestJson, remote.manifestJson)
            event("late-hold-retry-cleaned job=${job.id} bytes=${cleaned.retention.releasedBytes}")
            shot("late-hold-retry-cleaned")
        } finally {
            late?.close()
        }
    }

    // Q07 隔离：固定版本和本机副本已删、仅 Blob 删除失败时必须保持 Failed 与待删清单；
    // 正式手动入口重试只追加实际删除的字节并完成。
    @Test fun partialBlobDeletionStaysFailedAndManualEntryFinishes() {
        login("notes-qa-alice")
        val (_, versionA) = prepare(false, audioSeconds = 1)
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val snapshot = store.uploadSnapshot(versionA)
        val noteId = snapshot.noteId
        submit(versionA)
        val job = awaitPhase(versionA, NoteUploadPhase.Uploaded)
        compose.waitUntil(30_000) { jobs.read(job.id).retention.state == NoteRetentionState.Protected }
        val deps = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
        val guard = deps.usage().acquire("version:$versionA")
        val attemptsBeforeClose = jobs.read(job.id).retention.attempts
        try {
            finishEditorAndAwaitHoldRelease(noteId)
            awaitBackgroundRetentionAttempt(job.id, attemptsBeforeClose)
            val guarded = jobs.read(job.id)
            assertEquals(NoteRetentionState.Protected, guarded.retention.state)
            assertTrue("自动清理必须被版本占用挡住：${guarded.retention.reason}",
                guarded.retention.reason.orEmpty().contains("固定版本"))
        } finally {
            guard.close()
        }
        val failed = runBlocking {
            retentionEngine(usage = deps.usage(), deleteBlobFile = { false }).attempt(job.id)
        }

        assertEquals(NoteRetentionState.Failed, failed.retention.state)
        assertTrue(failed.retention.versionCopyReleased)
        assertTrue("失败必须保留待删 Blob 清单", failed.retention.pendingBlobHashes.isNotEmpty())
        assertTrue(failed.retention.failures.any { it.contains("共享材料") })
        assertFalse("固定版本目录已释放",
            File(context.noBackupFilesDir, "note-material-versions/$versionA").exists())
        assertFalse("本机正文已删除", File(context.noBackupFilesDir, "notes/$noteId").exists())
        snapshot.recordings.forEach { session ->
            assertFalse("本机录音已删除", File(context.noBackupFilesDir, "recordings/${session.id}").exists())
        }
        snapshot.files.map { it.sha256 }.distinct().forEach { hash ->
            assertTrue("删除失败的 Blob 仍在：$hash",
                File(context.noBackupFilesDir, "note-material-versions/blobs/$hash").isFile)
        }
        val persistedFailure = NoteUploadStore.at(context.noBackupFilesDir).read(job.id)
        assertEquals("新 Store 实例必须读回失败状态", NoteRetentionState.Failed, persistedFailure.retention.state)
        assertEquals("待删 Blob 清单必须跨实例保留",
            failed.retention.pendingBlobHashes, persistedFailure.retention.pendingBlobHashes)
        val firstReleased = failed.retention.releasedBytes
        assertTrue("部分失败仍按实际删除量记账", firstReleased > 0)
        event("partial-blob-failed job=${job.id} pending=${failed.retention.pendingBlobHashes.size} " +
            "bytes=$firstReleased failures=${failed.retention.failures.size}")

        showMain()
        compose.onNodeWithTag("pim-nav-settings").performClick()
        val recordTag = "settings-retention-record-$versionA"
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(recordTag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(recordTag).performScrollTo().assertExists()
        assertTrue("设置页必须显示可重试的失败原因：${textOf(recordTag)}",
            textOf(recordTag).contains("清理失败"))
        compose.onNodeWithTag("settings-retention-check").performScrollTo()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("settings-retention-check") and isEnabled())
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("settings-retention-check").performClick()
        compose.waitUntil(30_000) { jobs.read(job.id).retention.state == NoteRetentionState.Cleaned }
        compose.waitUntil(20_000) { textOf(recordTag).contains("已清理") }
        val cleaned = jobs.read(job.id)
        assertTrue("手动入口重试后释放字节增加：${cleaned.retention.releasedBytes}",
            cleaned.retention.releasedBytes > firstReleased)
        failed.retention.pendingBlobHashes.forEach { hash ->
            assertFalse("重试后待删 Blob 应回收：$hash",
                File(context.noBackupFilesDir, "note-material-versions/blobs/$hash").exists())
        }
        assertTrue("重试完成后不应残留待删 Blob", cleaned.retention.pendingBlobHashes.isEmpty())
        val remote = runBlocking { reader().getNoteMaterialVersion(versionA).data!! }
        assertEquals("Uploaded", remote.upload.phase)
        val api = reader()
        snapshot.files.take(3).forEachIndexed { index, file ->
            val response = runBlocking { api.downloadNoteMaterialFile(versionA, index) }
            assertTrue("清理后云端文件仍可读回：${file.path}", response.isSuccessful)
            val bytes = checkNotNull(response.body()).bytes()
            assertEquals(file.sizeBytes, bytes.size.toLong())
            assertEquals(file.sha256, digestBytes(bytes))
        }
        event("partial-blob-retried job=${job.id} bytes=${cleaned.retention.releasedBytes}")
        shot("partial-blob-retried")
    }

    // Q07 隔离：正文已改名成 .deleting 且持续删不掉时，自动清理写 Failed 后，正式设置入口
    // 必须保留失败原因和残件；解除故障后同一入口只按实际剩余字节续清并完成。
    @Test fun committedStagingDeletionFailureSurvivesSettingsRetryThenRecovers() {
        login("notes-qa-alice")
        val (_, versionA) = prepare(false, audioSeconds = 1)
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val snapshot = store.uploadSnapshot(versionA)
        val noteId = snapshot.noteId
        val notesRoot = File(context.noBackupFilesDir, "notes")
        val deletingFolder = { deletedNoteFolder(notesRoot, noteId) }
        submit(versionA)
        val job = awaitPhase(versionA, NoteUploadPhase.Uploaded)
        compose.waitUntil(30_000) { jobs.read(job.id).retention.state == NoteRetentionState.Protected }
        var residual: File? = null
        try {
            // 只阻止正文 .deleting 的删除，固定版本与录音按真实路径先完成回收。
            NoteRetentionStaging.deletionOverrideForTest = { file ->
                if (file.parentFile?.parentFile == notesRoot &&
                    file.name.startsWith("$noteId.") && file.name.endsWith(".deleting")) false else null
            }
            finishEditorAndAwaitHoldRelease(noteId)
            compose.waitUntil(60_000) {
                jobs.read(job.id).retention.state == NoteRetentionState.Failed && deletingFolder() != null
            }
            val failed = jobs.read(job.id)
            val residualFolder = checkNotNull(deletingFolder())
            residual = residualFolder
            val residualFiles = folderFiles(residualFolder)
            val residualBytes = folderBytes(residualFolder)
            assertTrue("持续失败必须保留真实暂存残件", residualFiles > 0 && residualBytes > 0)
            assertTrue("固定版本目录必须先释放", failed.retention.versionCopyReleased)
            assertTrue("录音待清字段不得干扰本用例", failed.retention.pendingRecordingIds.isEmpty())
            assertTrue("Blob 待清字段不得干扰本用例", failed.retention.pendingBlobHashes.isEmpty())
            assertFalse("历史待清字段不得干扰本用例", failed.retention.pendingHistoryDelete)
            assertTrue("失败原因必须明确", failed.retention.reason.orEmpty().contains("删除"))
            assertTrue("失败详情必须保留", failed.retention.failures.any { it.contains("删除") })
            assertFalse("已提交删除的正文不能回到正式目录", File(notesRoot, noteId).exists())
            assertFalse("固定版本正式目录已释放",
                File(context.noBackupFilesDir, "note-material-versions/$versionA").exists())
            snapshot.recordings.forEach { session ->
                assertFalse("录音正式目录已释放",
                    File(context.noBackupFilesDir, "recordings/${session.id}").exists())
            }
            val firstReleased = failed.retention.releasedBytes
            assertTrue("首次失败必须记录实际已释放字节", firstReleased > 0)
            event(
                "staging-failure-created job=${job.id} version=$versionA note=$noteId " +
                    "files=$residualFiles bytes=$residualBytes released=$firstReleased " +
                    "reason=${failed.retention.reason}",
            )

            showMain()
            compose.onNodeWithTag("pim-nav-settings").performClick()
            val recordTag = "settings-retention-record-$versionA"
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag(recordTag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(recordTag).performScrollTo().assertExists()
            assertTrue("设置页必须显示可重试的失败原因：${textOf(recordTag)}",
                textOf(recordTag).contains("清理失败"))
            val attemptsBeforeCheck = jobs.read(job.id).retention.attempts
            compose.onNodeWithTag("settings-retention-check").performScrollTo()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("settings-retention-check") and isEnabled())
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("settings-retention-check").performClick()
            compose.waitUntil(30_000) { jobs.read(job.id).retention.attempts > attemptsBeforeCheck }
            val stillFailed = jobs.read(job.id)

            assertEquals(
                "持续删除失败不能被设置重试记成已清理：${stillFailed.retention.reason}",
                NoteRetentionState.Failed,
                stillFailed.retention.state,
            )
            assertTrue("设置重试后失败原因必须保留：${stillFailed.retention.reason}",
                stillFailed.retention.reason.orEmpty().contains("删除"))
            assertEquals("未实际删除的字节不能重复计量", firstReleased, stillFailed.retention.releasedBytes)
            assertTrue("设置重试后残件必须仍在", residualFolder.isDirectory)
            assertEquals("设置重试不得删除残件文件", residualFiles, folderFiles(residualFolder))
            assertEquals("设置重试不得改变残件字节", residualBytes, folderBytes(residualFolder))
            assertEquals("设置重试不得清空待清身份", emptyList<String>(), stillFailed.retention.pendingRecordingIds)
            assertEquals("设置重试不得清空待清身份", emptyList<String>(), stillFailed.retention.pendingBlobHashes)
            assertFalse("设置重试不得清空历史待清标记", stillFailed.retention.pendingHistoryDelete)
            compose.waitUntil(20_000) {
                textOf("settings-retention-message").contains("仍有")
            }
            assertTrue("设置页必须保持清理失败：${textOf(recordTag)}",
                textOf(recordTag).contains("清理失败"))
            event(
                "staging-retry-failed job=${job.id} attempts=${stillFailed.retention.attempts} " +
                    "state=${stillFailed.retention.state} released=${stillFailed.retention.releasedBytes} " +
                    "reason=${stillFailed.retention.reason}",
            )
            shot("staging-retry-failed")

            NoteRetentionStaging.deletionOverrideForTest = null
            val attemptsBeforeRecovery = stillFailed.retention.attempts
            compose.onNodeWithTag("settings-retention-check").performScrollTo()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("settings-retention-check") and isEnabled())
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("settings-retention-check").performClick()
            compose.waitUntil(60_000) {
                val current = jobs.read(job.id).retention
                current.state == NoteRetentionState.Cleaned && current.attempts > attemptsBeforeRecovery
            }
            val cleaned = jobs.read(job.id)

            assertNull("续删完成后暂存残件必须消失", deletingFolder())
            assertFalse("残件目录必须真正回收", residualFolder.exists())
            assertEquals(
                "续删只应追加实际剩余回收字节",
                firstReleased + residualBytes,
                cleaned.retention.releasedBytes,
            )
            assertEquals(
                "续删只应追加实际剩余回收路径",
                residualFiles,
                cleaned.retention.deletedPaths - failed.retention.deletedPaths,
            )
            assertEquals("完成后不得残留录音待清身份", emptyList<String>(), cleaned.retention.pendingRecordingIds)
            assertEquals("完成后不得残留 Blob 待清身份", emptyList<String>(), cleaned.retention.pendingBlobHashes)
            assertFalse("完成后不得残留历史待清标记", cleaned.retention.pendingHistoryDelete)
            compose.waitUntil(20_000) { textOf(recordTag).contains("已清理") }
            val remote = runBlocking { reader().getNoteMaterialVersion(versionA).data!! }
            assertEquals("Uploaded", remote.upload.phase)
            assertEquals(snapshot.inputJson, remote.inputJson)
            assertEquals(snapshot.manifestJson, remote.manifestJson)
            assertEquals(snapshot.files.map { it.path to it.sha256 }, remote.upload.files.map { it.path to it.sha256 })
            val api = reader()
            snapshot.files.forEachIndexed { index, file ->
                val response = runBlocking { api.downloadNoteMaterialFile(versionA, index) }
                assertTrue("清理后云端文件仍可读回：${file.path}", response.isSuccessful)
                val bytes = checkNotNull(response.body()).bytes()
                assertEquals(file.sizeBytes, bytes.size.toLong())
                assertEquals(file.sha256, digestBytes(bytes))
            }
            event(
                "staging-retry-cleaned job=${job.id} bytes=${cleaned.retention.releasedBytes} " +
                    "paths=${cleaned.retention.deletedPaths} recoveredBytes=$residualBytes",
            )
            shot("staging-retry-cleaned")
        } finally {
            NoteRetentionStaging.deletionOverrideForTest = null
            val leftover = residual ?: runCatching { deletingFolder() }.getOrNull()
            runCatching { leftover?.setWritable(true) }
            runCatching { leftover?.deleteRecursively() }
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

    private fun finishThroughProductionPage(noteId: String): String {
        val model = checkNotNull(editor).model
        compose.onNodeWithTag("note-finish").assertIsEnabled().performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("note-confirm-finish").assertIsDisplayed().performClick()
        compose.waitUntil(30_000) {
            val completion = model.completion.value ?: return@waitUntil false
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

    private fun deletedNoteFolder(notesRoot: File, noteId: String): File? =
        File(notesRoot, ".retention-staging").listFiles().orEmpty()
            .firstOrNull { it.isDirectory && it.name.startsWith("$noteId.") && it.name.endsWith(".deleting") }

    private fun folderFiles(folder: File): Int = folder.walkTopDown().count { it.isFile }

    private fun folderBytes(folder: File): Long =
        folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }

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

    private fun finishEditorAndAwaitHoldRelease(noteId: String) {
        instrumentation.runOnMainSync { checkNotNull(editor).finish() }
        editor = null
        compose.waitUntil(10_000) {
            EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
                .usage().firstHeld(listOf("note:$noteId")) == null
        }
    }

    private fun awaitBackgroundRetentionAttempt(jobId: String, attemptsBefore: Int) {
        compose.waitUntil(30_000) {
            val retention = jobs.read(jobId).retention
            retention.attempts > attemptsBefore && retention.state == NoteRetentionState.Protected
        }
    }

    private fun retentionEngine(
        usage: NoteMaterialUsage,
        deleteBlobFile: (File) -> Boolean = { it.delete() },
        beforeRetirement: () -> Unit = {},
    ): NoteRetentionEngine {
        val deps = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
        return NoteRetentionEngine(
            jobs = jobs,
            materials = NoteMaterialStore.at(context.noBackupFilesDir),
            notes = NoteFileStore(File(context.noBackupFilesDir, "notes")),
            recordings = RecordingFileStore(File(context.noBackupFilesDir, "recordings")),
            history = NoteEditHistoryStore(File(context.noBackupFilesDir, "notes/.edit-history")),
            usage = usage,
            api = reader(),
            boundTarget = { deps.uploads().target()?.binding },
            deleteBlobFile = deleteBlobFile,
            beforeRetirement = beforeRetirement,
        )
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

    private fun digestBytes(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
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

    private fun prepare(
        largeAudio: Boolean,
        includePhoto: Boolean = true,
        title: String = "上传验收固定稿A",
        audioSeconds: Int = if (largeAudio) 150 else 0,
        photoColor: Int = android.graphics.Color.BLUE,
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
        compose.waitUntil(10_000) {
            EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
                .usage().firstHeld(listOf("note:$noteId")) != null
        }
        val files = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val blocks = buildList {
            add(markdownBlock("# 合成课堂\n\n保留全部原文和材料。"))
            if (includePhoto) add(files.importPhoto(noteId, syntheticPhoto(photoColor).inputStream()))
            add(withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(10f, 20f), InkPoint(80f, 90f)))))))
        }
        compose.runOnUiThread {
            model.notes.update(noteId) { it.withTitle(title).withBlocks(blocks) }
        }
        compose.waitUntil(10_000) { val note = model.notes.state.value.documents[noteId]; note != null && model.notes.state.value.savedRevisions[noteId] == note.revision }
        val sessions = if (audioSeconds > 0) {
            val recording = RecordingEngine(RecordingFileStore(File(context.noBackupFilesDir, "recordings")), RecordingPolicy(), noteId = noteId)
            val pcm = ShortArray(16_000 * audioSeconds) { (it % 1000).toShort() }
            recording.append(pcm, pcm.size)
            recording.finish()
            listOf(recording.session)
        } else emptyList()
        val versionId = runBlocking { model.materials.freeze(model.notes.state.value.documents.getValue(noteId), sessions) }
        compose.waitUntil(30_000) { model.materials.state.value.entries.any { it.id == versionId && it.phase == NoteMaterialPhase.Ready } }
        return model to versionId
    }

    private fun syntheticPhoto(color: Int = android.graphics.Color.BLUE): ByteArray = ByteArrayOutputStream().also { output ->
        val bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
    }.toByteArray()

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

    /** 云端卡片打开的是正式编辑页；先按真实退出时序关闭，再等主导航完成重组。 */
    private fun returnToMainSettings() {
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<NativeNotesActivity>()
                .forEach { it.finish() }
        }
        editor = null
        showMain()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasTestTag("pim-nav-settings"), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("pim-nav-settings").performClick()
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
