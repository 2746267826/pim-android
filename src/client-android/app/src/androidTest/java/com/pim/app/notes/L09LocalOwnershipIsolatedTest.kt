package com.pim.app.notes

import android.content.Context
import android.util.Log
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToLog
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingNotifications
import com.pim.app.ui.root.RootSessionTestEntryPoint
import com.pim.app.ui.settings.SettingsViewModel
import com.pim.core.auth.TokenManager
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * L09 本机归属回归：正式首启、登录、笔记页和录音页都走真实入口，服务器使用
 * 隔离 Test API。测试只使用宿主预置的合成账号，不记录密码或令牌。
 *
 * 覆盖：账号 A 的本机草稿与可播放录音、待传任务只归 A；同服账号 B 的列表、
 * 直达入口和上传记录都看不到 A；切回 A 重开同一 noteId 恢复正文与录音；
 * 设置取消保留旧会话；退出后从门禁登录第二账号时设置页重新显示退出；
 * 成功换服后旧待传任务仍归原账号/服务器，根导航回到登录。
 */
class L09LocalOwnershipIsolatedTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = compose.activity.applicationContext
    private val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
    private lateinit var base: String
    private var editor: NativeNotesActivity? = null
    private var secondServer: MockWebServer? = null

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val supplied = InstrumentationRegistry.getArguments().getString("nativeNotesQaApi")
            assumeTrue("No isolated L09 API supplied", supplied != null)
            base = checkNotNull(supplied)
            val target = PimServerEndpoints.from(base)
            require(target.webOrigin.host == "127.0.0.1" && target.webOrigin.port != 5858) {
                "L09 QA must use its own loopback port"
            }
            clearServerAndSession()
            qaText("reset")
        }

        override fun after() {
            runCatching { qaText("reset") }
            runCatching { clearServerAndSession() }
        }
    }).around(compose)

    @After
    fun closeEditorAndSecondServer() {
        editor?.let { activity -> instrumentation.runOnMainSync { activity.finish() } }
        editor = null
        secondServer?.shutdown()
        secondServer = null
    }

    @Test
    fun localDraftRecordingAndPendingQueueStayWithAliceAndBobOnlySeesOwnIdentity() {
        val marker = "L09L" + UUID.randomUUID().toString().replace("-", "").take(10)
        val aliceTitle = "合成甲本机草稿 $marker"
        val aliceBody = "合成甲的正文 $marker"
        val bobTitle = "合成乙本机草稿 $marker"
        val bobBody = "合成乙的正文 $marker"

        connectFirstRunAndLogin("notes-qa-alice")
        val aliceSession = tokenManager().snapshot()
        assertEquals("notes-qa-alice", aliceSession.ownerName)
        val aliceId = checkNotNull(aliceSession.ownerId) { "正式登录后必须有账号 ID" }
        assertEquals("首启登录必须绑定隔离服务器", origin(), aliceSession.serverIdentity)

        openNotes()
        val noteId = createDraft(aliceTitle, aliceBody)
        val recording = recordPlayableClip(noteId)
        assertTrue(
            "草稿尚未提交时不得出现上传任务",
            NoteUploadStore.at(context.noBackupFilesDir).jobs().none { it.noteId == noteId },
        )
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-recordings").fetchSemanticsNodes().isNotEmpty()
        }

        val pending = createPendingUpload(noteId, recording)
        assertEquals(aliceId.lowercase(), pending.ownerId)
        assertEquals(origin(), pending.serverIdentity)
        assertNotEquals("待传任务不得在上传前完成", NoteUploadPhase.Uploaded, pending.phase)
        val aliceTarget = checkNotNull(editor!!.model.uploads.target()) {
            "甲仍应是当前上传目标"
        }
        assertTrue(
            "甲的上传记录必须包含自己的待传任务",
            editor!!.model.uploads.state.value.forTarget(aliceTarget).jobs.any { it.id == pending.id },
        )
        qaEvent(
            "alice-local-draft",
            mapOf(
                "noteId" to noteId,
                "ownerId" to aliceId,
                "server" to origin(),
                "recordingId" to recording.id,
                "audioBytes" to editor!!.model.recordings.audioFiles(recording).sumOf { it.length() }.toString(),
                "uploadPhase" to pending.phase.name,
            ),
        )
        finishEditor()

        // 设置里取消未保存的地址修改，必须保留已提交的服务器和旧会话。
        openSettings()
        val persistedBeforeCancel = serverSettingsStore().getBaseUrl()
        val accessBeforeCancel = tokenManager().snapshot().tokens?.accessToken
        compose.onNodeWithTag("settings-api-address").performScrollTo()
            .performTextReplacement("http://127.0.0.1:9/api/v1/")
        compose.onNodeWithTag("settings-api-cancel").performScrollTo().performClick()
        compose.waitUntil(20_000) { serverSettingsStore().getBaseUrl() == persistedBeforeCancel }
        compose.onNodeWithTag("settings-api-address").assertTextContains(persistedBeforeCancel)
        compose.onNodeWithText("已取消未保存的地址修改。").assertExists()
        assertEquals("取消地址修改不得更换服务器", origin(), aliceSession.serverIdentity)
        assertTrue(
            "取消地址修改不得更换 access",
            accessBeforeCancel != null && accessBeforeCancel == tokenManager().snapshot().tokens?.accessToken,
        )

        // 同一服务器的第二个账号：列表、直达入口和上传记录都不得看到甲的本机内容。
        logoutToLoginGate()
        loginAtGate("notes-qa-bob")
        val bobSession = tokenManager().snapshot()
        assertEquals("notes-qa-bob", bobSession.ownerName)
        val bobId = checkNotNull(bobSession.ownerId)
        assertNotEquals("乙不得继承甲的账号 ID", aliceId, bobId)
        openNotes()
        assertNoText(aliceTitle)
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-search"))
        compose.onNodeWithTag("notes-search").performTextReplacement(marker)
        assertNoText(aliceTitle)
        compose.onNodeWithTag("notes-search").performTextReplacement("")
        val bobTarget = checkNotNull(mainNotesModel().uploads.target()) { "乙登录后必须有当前上传目标" }
        assertEquals(origin(), bobTarget.binding.serverIdentity)
        assertEquals(bobId.lowercase(), bobTarget.binding.ownerId)
        val bobJobs = NoteUploadsState(
            loaded = true,
            jobs = NoteUploadStore.at(context.noBackupFilesDir).load().jobs,
        ).forTarget(bobTarget)
        assertTrue(
            "乙的上传记录不得包含甲的任务",
            bobJobs.jobs.none { it.id == pending.id },
        )
        openUploadHistory()
        assertTrue(
            "乙的上传记录页面不得显示甲的待传任务",
            compose.onAllNodesWithTag("note-upload-${pending.id}").fetchSemanticsNodes().isEmpty(),
        )
        compose.onNodeWithTag("note-upload-history-close").performClick()

        // 乙的正式列表不能打开甲的 noteId；直达编辑页也只能显示当前身份的内容。
        instrumentation.runOnMainSync {
            context.startActivity(
                NativeNotesActivity.intent(context, noteId, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            )
        }
        editor = awaitEditor()
        compose.waitForIdle()
        assertNull("乙不得通过直达入口打开甲的本机草稿", editor!!.model.selectedId.value)
        assertTrue(
            "乙的直达页不得显示甲的标题",
            compose.onAllNodesWithText(aliceTitle).fetchSemanticsNodes().isEmpty(),
        )
        finishEditor()

        val bobNoteId = createDraft(bobTitle, bobBody)
        assertNotEquals(noteId, bobNoteId)
        assertNoText(aliceTitle)
        finishEditor()

        // 切回甲：同一 noteId、标题、正文和音频都必须恢复，待传任务仍绑定原账号/服务器。
        logoutToLoginGate()
        loginAtGate("notes-qa-alice")
        openNotes()
        awaitText(aliceTitle, 120_000)
        compose.onNodeWithTag("note-open-$noteId").performScrollTo().performClick()
        editor = awaitEditor()
        compose.waitUntil(30_000) {
            editor!!.model.notes.state.value.documents[noteId]?.title == aliceTitle
        }
        val reopened = editor!!.model.notes.state.value.documents.getValue(noteId)
        assertTrue("重开同一 noteId 必须保留正文", reopened.blocks.any { it.string("text") == aliceBody })
        assertEquals("重开同一 noteId 必须保留标题", aliceTitle, reopened.title)
        val recordings = editor!!.model.recordings.materialSessions(noteId)
        assertTrue("重开时必须能重新列出已有录音", recordings.any { it.id == recording.id })
        assertPlayable(recording)
        val afterSwitch = NoteUploadStore.at(context.noBackupFilesDir).jobs().firstOrNull { it.id == pending.id }
        assertEquals("待传任务必须继续绑定原账号", aliceId.lowercase(), afterSwitch?.ownerId)
        assertEquals("待传任务必须继续绑定原服务器", origin(), afterSwitch?.serverIdentity)
        assertNotEquals("待传任务不得因切号而变成已上传", NoteUploadPhase.Uploaded, afterSwitch?.phase)
        val aliceTargetAfterSwitch = checkNotNull(editor!!.model.uploads.target())
        assertTrue(
            "甲切回后应重新看到自己的待传任务",
            editor!!.model.uploads.state.value.forTarget(aliceTargetAfterSwitch).jobs.any { it.id == pending.id },
        )
        finishEditor()
        openUploadHistory()
        compose.onNodeWithTag("note-upload-${pending.id}").performScrollTo()
        assertTrue(
            "甲的上传记录必须显示自己的待传任务",
            compose.onAllNodesWithTag("note-upload-${pending.id}").fetchSemanticsNodes().isNotEmpty(),
        )
        compose.onNodeWithTag("note-upload-history-close").performClick()

        // 成功保存不同服务器后，根导航必须清除旧认证并回到登录。
        val secondBase = startSecondServer()
        openSettings()
        compose.onNodeWithTag("settings-api-address").performScrollTo().performTextReplacement(secondBase)
        closeSoftKeyboard()
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("成功换服必须保存新地址", secondBase, serverSettingsStore().getBaseUrl())
        assertNull("成功换服必须清除旧认证", tokenManager().snapshot().tokens)
        assertTrue(
            "成功换服后必须回到登录页",
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty(),
        )
        val pendingAfterServerSwitch =
            NoteUploadStore.at(context.noBackupFilesDir).jobs().firstOrNull { it.id == pending.id }
        assertEquals("换服后待传任务必须继续绑定甲账号", aliceId.lowercase(), pendingAfterServerSwitch?.ownerId)
        assertEquals("换服后待传任务必须继续绑定原服务器", origin(), pendingAfterServerSwitch?.serverIdentity)
        assertNotEquals(
            "换服后待传任务不得变成已上传",
            NoteUploadPhase.Uploaded,
            pendingAfterServerSwitch?.phase,
        )
        qaEvent(
            "server-switch",
            mapOf(
                "from" to origin(),
                "to" to secondBase,
                "loginGate" to "true",
                "oldTokensCleared" to "true",
                "pendingOwnerId" to (pendingAfterServerSwitch?.ownerId ?: ""),
                "pendingServer" to (pendingAfterServerSwitch?.serverIdentity ?: ""),
                "pendingPhase" to (pendingAfterServerSwitch?.phase?.name ?: ""),
            ),
        )

        // A recording notification can open the direct editor without a verified
        // identity. It must not resurrect Alice's note or retained upload jobs.
        instrumentation.runOnMainSync {
            context.startActivity(
                RecordingNotifications.openIntent(context, noteId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        editor = awaitEditor()
        compose.waitUntil(30_000) { editor?.model?.selectedId?.value == null }
        assertNull("无身份通知入口不得重新打开甲的本机草稿", editor!!.model.selectedId.value)
        assertNoText(aliceTitle)
        assertNoText(aliceBody)
        openUploadHistory()
        assertTrue(
            "无身份通知入口不得显示甲的上传任务",
            compose.onAllNodesWithTag("note-upload-${pending.id}").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "无身份通知入口的上传记录必须为空",
            compose.onAllNodesWithText("暂无上传记录").fetchSemanticsNodes().isNotEmpty(),
        )
        compose.onNodeWithTag("note-upload-history-close").performClick()
        finishEditor()
    }

    @Test
    fun lateFormalListReloadCannotRebindOrPublishAliceAfterBobLogin() {
        val marker = "L09R" + UUID.randomUUID().toString().replace("-", "").take(10)
        val aliceTitle = "迟到重载甲稿 $marker"
        val aliceBody = "迟到重载甲的正文 $marker"

        connectFirstRunAndLogin("notes-qa-alice")
        val aliceSession = tokenManager().snapshot()
        val aliceId = checkNotNull(aliceSession.ownerId) { "正式登录后必须有账号 ID" }
        openNotes()
        val noteId = createDraft(aliceTitle, aliceBody)
        val recording = recordPlayableClip(noteId)
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-recordings").fetchSemanticsNodes().isNotEmpty()
        }
        val pending = createPendingUpload(noteId, recording)
        finishEditor()
        openNotes()

        val notes = mainNotesModel().notes
        val reloadEntered = CompletableDeferred<Unit>()
        val releaseReload = CompletableDeferred<Unit>()
        val lateDiskRead = CompletableDeferred<Unit>()
        val releaseLateDiskRead = CompletableDeferred<Unit>()
        try {
            // The formal list retry enters reload() while Alice is still current. Hold it
            // before the repository reads the current identity, then let Bob load fully.
            notes.identityCaptureGate = {
                reloadEntered.complete(Unit)
                releaseReload.await()
            }
            compose.runOnUiThread { mainNotesModel().retryNotesLoad() }
            runBlocking { withTimeout(30_000) { reloadEntered.await() } }
            notes.identityCaptureGate = null

            logoutToLoginGate()
            loginAtGate("notes-qa-bob")
            val bobSession = tokenManager().snapshot()
            assertEquals("notes-qa-bob", bobSession.ownerName)
            val bobId = checkNotNull(bobSession.ownerId)
            assertNotEquals("乙不得继承甲的账号 ID", aliceId, bobId)
            openNotes()
            val bobTarget = checkNotNull(mainNotesModel().uploads.target()) {
                "乙登录后必须有当前上传目标"
            }
            assertEquals(origin(), bobTarget.binding.serverIdentity)
            assertEquals(bobId.lowercase(), bobTarget.binding.ownerId)

            // Until the late request is released, Bob already sees none of Alice's data.
            assertNoText(aliceTitle)
            assertNoText(aliceBody)
            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-search"))
            compose.onNodeWithTag("notes-search").performTextReplacement(marker)
            assertNoText(aliceTitle)
            assertNoText(aliceBody)
            compose.onNodeWithTag("notes-search").performTextReplacement("")

            instrumentation.runOnMainSync {
                context.startActivity(
                    NativeNotesActivity.intent(context, noteId, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                )
            }
            editor = awaitEditor()
            compose.waitUntil(30_000) { editor?.model?.selectedId?.value == null }
            assertNull("乙的直达入口不得打开甲的迟到重载稿", editor!!.model.selectedId.value)
            assertNoText(aliceTitle)
            assertNoText(aliceBody)
            finishEditor()

            val bobJobs = NoteUploadsState(
                loaded = true,
                jobs = NoteUploadStore.at(context.noBackupFilesDir).load().jobs,
            ).forTarget(bobTarget)
            assertTrue(
                "乙的上传记录不得包含甲的任务",
                bobJobs.jobs.none { it.id == pending.id },
            )

            // Let the late reload resume after Bob's snapshot. It must capture Bob as the
            // current identity; the disk-read gate proves it reached the load path.
            notes.diskReadGate = {
                lateDiskRead.complete(Unit)
                releaseLateDiskRead.await()
            }
            val bobProjectionBeforeLateReload = notes.state.value
            releaseReload.complete(Unit)
            runBlocking { withTimeout(30_000) { lateDiskRead.await() } }

            assertEquals("迟到重载不得把仓库切回甲", bobTarget.binding, notes.state.value.binding)
            assertEquals("迟到重载不得把账号切回甲", "notes-qa-bob", notes.state.value.ownerName)
            // #118 made reload() an in-place refresh when the same identity is already
            // loaded, so loaded stays true here. The invariant is that the blocked
            // refresh must not publish anything, least of all Alice's projection.
            assertSame(
                "迟到重载在磁盘读取完成前不得发布新投影",
                bobProjectionBeforeLateReload,
                notes.state.value,
            )
            assertFalse("迟到重载不得发布甲的文档", notes.state.value.documents.containsKey(noteId))
            assertFalse("迟到重载不得发布甲的列表项", notes.state.value.entries.any { it.id == noteId })

            releaseLateDiskRead.complete(Unit)
            compose.waitUntil(60_000) {
                val state = notes.state.value
                state !== bobProjectionBeforeLateReload &&
                    state.loaded &&
                    state.binding == bobTarget.binding &&
                    state.ownerName == "notes-qa-bob"
            }
            notes.diskReadGate = null

            assertEquals("迟到重载后认证仍必须是乙", "notes-qa-bob", tokenManager().snapshot().ownerName)
            assertEquals("迟到重载后仓库绑定仍必须是乙", bobTarget.binding, notes.state.value.binding)
            assertFalse("乙的列表不得出现甲的文档", notes.state.value.documents.containsKey(noteId))
            assertFalse("乙的列表不得出现甲的列表项", notes.state.value.entries.any { it.id == noteId })
            assertNoText(aliceTitle)
            assertNoText(aliceBody)

            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-search"))
            compose.onNodeWithTag("notes-search").performTextReplacement(marker)
            assertNoText(aliceTitle)
            assertNoText(aliceBody)
            compose.onNodeWithTag("notes-search").performTextReplacement("")

            val pendingAfterLateReload =
                NoteUploadStore.at(context.noBackupFilesDir).jobs().firstOrNull { it.id == pending.id }
            assertEquals("迟到重载不得改变待传任务原账号", aliceId.lowercase(), pendingAfterLateReload?.ownerId)
            assertEquals("迟到重载不得改变待传任务原服务器", origin(), pendingAfterLateReload?.serverIdentity)
            assertNotEquals(
                "迟到重载不得把待传任务改成已上传",
                NoteUploadPhase.Uploaded,
                pendingAfterLateReload?.phase,
            )
            qaEvent(
                "late-formal-list-reload",
                mapOf(
                    "noteId" to noteId,
                    "aliceId" to aliceId,
                    "bobId" to bobId,
                    "bindingOwner" to (notes.state.value.ownerName ?: ""),
                    "aliceVisible" to "false",
                    "pendingOwnerId" to (pendingAfterLateReload?.ownerId ?: ""),
                    "pendingServer" to (pendingAfterLateReload?.serverIdentity ?: ""),
                    "pendingPhase" to (pendingAfterLateReload?.phase?.name ?: ""),
                ),
            )
        } finally {
            notes.identityCaptureGate = null
            notes.diskReadGate = null
            releaseReload.complete(Unit)
            releaseLateDiskRead.complete(Unit)
        }
    }

    @Test
    fun damagedOwnerSidecarHidesDraftFromEveryIdentityAndPreservesBytes() {
        val marker = "L09S" + UUID.randomUUID().toString().replace("-", "").take(10)
        val title = "损坏归属本机草稿 $marker"
        val body = "损坏归属正文 $marker"

        connectFirstRunAndLogin("notes-qa-alice")
        openNotes()
        val noteId = createDraft(title, body)
        finishEditor()

        val notesRoot = File(context.noBackupFilesDir, "notes")
        val folder = File(notesRoot, noteId)
        val owner = File(folder, "owner.json")
        val manifest = File(folder, "note.json")
        val material = File(folder, "recording.m4a").apply { writeBytes(byteArrayOf(11, 12, 13, 14)) }
        assertTrue("正式创建必须留下归属 sidecar", owner.isFile)
        val noteBytes = manifest.readBytes()
        val materialBytes = material.readBytes()
        val damagedOwnerBytes = "{damaged owner".toByteArray()
        owner.writeBytes(damagedOwnerBytes)
        assertTrue(NoteFileStore(notesRoot).ownerState(noteId) is NoteOwnerState.Damaged)

        compose.runOnUiThread { mainNotesModel().retryNotesLoad() }
        compose.waitUntil(30_000) {
            val state = mainNotesModel().notes.state.value
            state.loaded && !state.documents.containsKey(noteId) && !state.entries.any { it.id == noteId }
        }
        // Recreate the LazyColumn with a fresh semantics tree. Compose 1.5.4 can
        // retain a removed keyed item in the old list's semantics after the data
        // already moved to the empty state.
        compose.onNodeWithTag("pim-nav-today").performClick()
        compose.waitForIdle()
        openNotes()
        awaitNoListTitle(title, noteId)

        instrumentation.runOnMainSync {
            context.startActivity(
                NativeNotesActivity.intent(context, noteId, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            )
        }
        editor = awaitEditor()
        compose.waitUntil(30_000) { editor?.model?.selectedId?.value == null }
        assertNull("损坏归属的直达入口不得打开正文", editor!!.model.selectedId.value)
        assertNoText(title)
        finishEditor()

        logoutToLoginGate()
        loginAtGate("notes-qa-bob")
        openNotes()
        awaitNoListTitle(title, noteId)
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-search"))
        compose.onNodeWithTag("notes-search").performTextReplacement(marker)
        awaitNoListTitle(title, noteId)
        compose.onNodeWithTag("notes-search").performTextReplacement("")
        qaEvent(
            "damaged-owner-sidecar",
            mapOf(
                "noteId" to noteId,
                "aliceHidden" to "true",
                "bobHidden" to "true",
                "ownerState" to "Damaged",
            ),
        )

        assertArrayEquals("损坏的 owner sidecar 必须原字节保留", damagedOwnerBytes, owner.readBytes())
        assertArrayEquals("note.json 必须原字节保留", noteBytes, manifest.readBytes())
        assertArrayEquals("材料文件必须原字节保留", materialBytes, material.readBytes())
    }

    @Test
    fun regularCheckpointAndPendingSaverRevalidateDamagedOwnerSidecar() {
        val marker = "L09C" + UUID.randomUUID().toString().replace("-", "").take(10)
        val titleV1 = "待写归属 v1 $marker"
        val bodyV1 = "已落盘正文 v1 $marker"
        val titleV2 = "待写归属 v2 $marker"
        val bodyV2 = "未落盘正文 v2 $marker"
        val ownershipProblem = "本机归属文件不可读或身份不符，原文保留且未写入。"

        connectFirstRunAndLogin("notes-qa-alice")
        openNotes()
        val noteId = createDraft(titleV1, bodyV1)
        val activity = checkNotNull(editor)
        val notes = activity.model.notes
        val savedV1 = notes.state.value.savedRevisions.getValue(noteId)

        val folder = File(context.noBackupFilesDir, "notes/$noteId")
        val owner = File(folder, "owner.json")
        val manifest = File(folder, "note.json")
        val material = File(folder, "recording.m4a").apply { writeBytes(byteArrayOf(21, 22, 23, 24)) }
        val noteV1Bytes = manifest.readBytes()
        val materialFiles = folder.listFiles().orEmpty()
            .filter { it.isFile && it.name !in setOf("owner.json", "note.json") }
            .associate { it.name to it.readBytes() }
        assertTrue("正式创建必须留下归属 sidecar", owner.isFile)

        val checkpointEntered = CompletableDeferred<Unit>()
        val releaseCheckpoint = CompletableDeferred<Unit>()
        val damagedOwnerBytes = "{damaged owner during checkpoint".toByteArray()
        try {
            notes.checkpointGate = { pending ->
                if (pending.title == titleV2) {
                    checkpointEntered.complete(Unit)
                    releaseCheckpoint.await()
                }
            }
            compose.runOnUiThread {
                notes.update(noteId) {
                    it.withTitle(titleV2).withBlocks(listOf(markdownBlock(bodyV2)))
                }
            }
            runBlocking { withTimeout(30_000) { checkpointEntered.await() } }

            // The editor and its in-memory pending revision stay live while the
            // sidecar is damaged. The automatic pending consumer is already inside
            // checkpoint and must re-read ownership before touching note.json.
            owner.writeBytes(damagedOwnerBytes)
            assertTrue(NoteFileStore(File(context.noBackupFilesDir, "notes")).ownerState(noteId) is NoteOwnerState.Damaged)
            notes.checkpointGate = null
            releaseCheckpoint.complete(Unit)

            compose.waitUntil(30_000) {
                notes.state.value.saveProblems[noteId] == ownershipProblem
            }
            assertEquals("失败修订仍保留供诊断", titleV2, notes.state.value.documents.getValue(noteId).title)
            assertEquals("失败不得推进 savedRevisions", savedV1, notes.state.value.savedRevisions[noteId])

            compose.onNodeWithTag("note-document").performScrollToNode(
                hasText("保存失败", substring = true),
            )
            compose.onAllNodesWithText("保存失败", substring = true).printToLog("L09CheckpointFailure")
            assertTrue(
                "正式编辑页必须显示保存失败",
                compose.onAllNodesWithText("保存失败", substring = true).fetchSemanticsNodes().isNotEmpty(),
            )
            assertTrue(
                "正式编辑页必须显示明确归属错误",
                compose.onAllNodesWithText(ownershipProblem, substring = true).fetchSemanticsNodes().isNotEmpty(),
            )
            assertTrue(
                "保存失败后必须提供可重试入口",
                compose.onAllNodesWithText("重试本地保存").fetchSemanticsNodes().isNotEmpty(),
            )
            compose.onNodeWithText("重试本地保存").performClick()
            compose.waitForIdle()
            assertTrue(
                "重试仍必须显示归属错误",
                compose.onAllNodesWithText(ownershipProblem, substring = true).fetchSemanticsNodes().isNotEmpty(),
            )

            val explicit = runBlocking { runCatching { notes.checkpoint(noteId) } }
            assertTrue("普通 checkpoint 也必须 fail closed", explicit.isFailure)
            assertEquals(ownershipProblem, explicit.exceptionOrNull()?.message)

            assertArrayEquals("损坏的 owner.json 必须原字节保留", damagedOwnerBytes, owner.readBytes())
            assertArrayEquals("note.json 必须保持 v1", noteV1Bytes, manifest.readBytes())
            materialFiles.forEach { (name, bytes) ->
                assertArrayEquals("材料 $name 必须原字节保留", bytes, File(folder, name).readBytes())
            }
            assertArrayEquals(
                "已建立的录音材料也必须原字节保留",
                materialFiles.getValue(material.name),
                material.readBytes(),
            )
            qaEvent(
                "checkpoint-owner-sidecar",
                mapOf(
                    "noteId" to noteId,
                    "savedRevision" to notes.state.value.savedRevisions.getValue(noteId).toString(),
                    "pendingTitle" to notes.state.value.documents.getValue(noteId).title,
                    "problem" to notes.state.value.saveProblems.getValue(noteId),
                ),
            )
        } finally {
            notes.checkpointGate = null
            releaseCheckpoint.complete(Unit)
        }

        // Formal retry-load and direct-entry paths remain fail closed.
        finishEditor()
        compose.runOnUiThread { mainNotesModel().retryNotesLoad() }
        compose.waitUntil(30_000) {
            val state = mainNotesModel().notes.state.value
            state.loaded && !state.documents.containsKey(noteId) && !state.entries.any { it.id == noteId }
        }
        compose.onNodeWithTag("pim-nav-today").performClick()
        compose.waitForIdle()
        openNotes()
        awaitNoListTitle(titleV1, noteId)

        instrumentation.runOnMainSync {
            context.startActivity(
                NativeNotesActivity.intent(context, noteId, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            )
        }
        editor = awaitEditor()
        compose.waitUntil(30_000) { editor?.model?.selectedId?.value == null }
        assertNull("损坏归属后的直达入口不得打开正文", editor!!.model.selectedId.value)
        assertNoText(titleV1)
        assertNoText(bodyV1)
        finishEditor()

        logoutToLoginGate()
        loginAtGate("notes-qa-bob")
        openNotes()
        awaitNoListTitle(titleV1, noteId)
        awaitNoListTitle(titleV2, noteId)
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-search"))
        compose.onNodeWithTag("notes-search").performTextReplacement(marker)
        awaitNoListTitle(titleV1, noteId)
        awaitNoListTitle(titleV2, noteId)
        compose.onNodeWithTag("notes-search").performTextReplacement("")

        assertArrayEquals("最终 owner.json 仍须为损坏原字节", damagedOwnerBytes, owner.readBytes())
        assertArrayEquals("最终 note.json 仍须为 v1", noteV1Bytes, manifest.readBytes())
        materialFiles.forEach { (name, bytes) ->
            assertArrayEquals("最终材料 $name 仍须原字节", bytes, File(folder, name).readBytes())
        }
    }

    private fun connectFirstRunAndLogin(username: String) {
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("first-run-server").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("first-run-server").performTextReplacement(base)
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("first-run-connect").performScrollTo().performClick()
        runCatching {
            compose.waitUntil(90_000) {
                compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty() ||
                    compose.onAllNodesWithTag("first-run-error").fetchSemanticsNodes().isNotEmpty()
            }
        }
        assertTrue(
            "首启连接失败：persisted=${serverSettingsStore().getBaseUrl()}",
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "Android 正式入口不得提供注册",
            compose.onAllNodesWithText("注册").fetchSemanticsNodes().isEmpty(),
        )
        submitLogin(username)
    }

    private fun loginAtGate(username: String) {
        submitLogin(username)
    }

    private fun submitLogin(username: String) {
        compose.onNodeWithTag("login-username").performTextReplacement(username)
        compose.onNodeWithTag("login-password").performTextReplacement(FIXTURE_PASSWORD)
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("login-submit").performScrollTo().performClick()
        compose.waitUntil(90_000) {
            tokenManager().snapshot().ownerName == username &&
                compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun logoutToLoginGate() {
        assertTrue("退出登录前必须仍有当前会话", tokenManager().snapshot().tokens != null)
        openSettings()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("settings-api-address").fetchSemanticsNodes().isNotEmpty()
        }
        val session = tokenManager().snapshot()
        assertEquals("退出登录前必须仍绑定当前隔离服务器", origin(), session.serverIdentity)
        val settingsViewModel = ViewModelProvider(compose.activity)[SettingsViewModel::class.java]
        val settingsLoggedIn = runCatching {
            compose.waitUntil(20_000) { settingsViewModel.state.value.isLoggedIn }
            true
        }.getOrDefault(false)
        assertTrue(
            "设置页登录态必须与当前 AuthSession 一致；owner=${session.ownerName.orEmpty()}, " +
                "authTokens=${session.tokens != null}, settingsIsLoggedIn=$settingsLoggedIn",
            settingsLoggedIn,
        )
        compose.waitUntil(60_000) {
            compose.onAllNodesWithText("退出登录").fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithTag("settings-login-username").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "正式设置页必须显示退出登录；owner=${session.ownerName.orEmpty()}, " +
                "server=${serverSettingsStore().getBaseUrl()}, hasTokens=${session.tokens != null}",
            compose.onAllNodesWithText("退出登录").fetchSemanticsNodes().isNotEmpty(),
        )
        compose.onNodeWithText("退出登录").performScrollTo().performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun openSettings() {
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("pim-nav-settings").fetchSemanticsNodes().isNotEmpty()
        }
        repeat(3) {
            if (compose.onAllNodesWithTag("settings-api-address").fetchSemanticsNodes().isNotEmpty()) return
            compose.onNodeWithTag("pim-nav-settings").performClick()
            compose.waitForIdle()
            val opened = runCatching {
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithTag("settings-api-address").fetchSemanticsNodes().isNotEmpty()
                }
                true
            }.getOrDefault(false)
            if (opened) return
        }
        throw AssertionError("正式设置页未打开；当前账号=${tokenManager().snapshot().ownerName.orEmpty()}")
    }

    private fun openNotes() {
        compose.onNodeWithTag("pim-nav-notes").performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("notes-library").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(30_000) {
            val model = mainNotesModel()
            val target = model.uploads.target()
            val notes = model.notes.state.value
            model.uploads.state.value.loaded && notes.loaded && notes.binding == target?.binding
        }
    }

    private fun mainNotesModel(): NotesViewModel =
        ViewModelProvider(compose.activity)[NotesViewModel::class.java]

    private fun createDraft(title: String, body: String): String {
        compose.onNodeWithTag("notes-create").performClick()
        editor = awaitEditor()
        val activity = checkNotNull(editor)
        compose.waitUntil(30_000) { activity.model.selectedId.value != null }
        val id = checkNotNull(activity.model.selectedId.value)
        compose.runOnUiThread {
            activity.model.notes.update(id) { it.withTitle(title).withBlocks(listOf(markdownBlock(body))) }
        }
        compose.waitUntil(30_000) {
            val note = activity.model.notes.state.value.documents[id]
            note != null && note.title == title &&
                activity.model.notes.state.value.savedRevisions[id] == note.revision
        }
        return id
    }

    private fun recordPlayableClip(noteId: String): RecordingSession {
        val activity = checkNotNull(editor)
        compose.runOnUiThread { activity.model.recordings.start(noteId) }
        compose.waitUntil(15_000) { activity.model.recordings.state.value.active }
        val pcm = ShortArray(32_000) { (it % 1000).toShort() }
        compose.runOnUiThread { activity.model.recordings.append(pcm, pcm.size) }
        compose.runOnUiThread { activity.model.recordings.finish() }
        compose.waitUntil(15_000) {
            activity.model.recordings.state.value.session?.let {
                it.noteId == noteId && it.phase == RecordingPhase.Completed
            } == true
        }
        val session = checkNotNull(activity.model.recordings.state.value.session)
        assertPlayable(session)
        return session
    }

    private fun assertPlayable(session: RecordingSession) {
        val activity = checkNotNull(editor)
        val files = activity.model.recordings.audioFiles(session)
        assertTrue("录音必须留下可播放的音频文件", files.isNotEmpty())
        files.forEach { file -> assertTrue("音频块不得为空：${file.name}", file.isFile && file.length() > 44) }
        val first = files.first()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(first.absolutePath)
            assertTrue("音频必须至少有一个可解析轨道", extractor.trackCount >= 1)
            assertEquals(16_000, extractor.getTrackFormat(0).getInteger(MediaFormat.KEY_SAMPLE_RATE))
        } finally {
            extractor.release()
        }
        val player = MediaPlayer()
        try {
            player.setDataSource(first.absolutePath)
            player.prepare()
            player.start()
            compose.waitUntil(5_000) { player.currentPosition > 0 }
        } finally {
            player.release()
        }
    }

    private fun createPendingUpload(noteId: String, recording: RecordingSession): NoteUploadJob {
        val activity = checkNotNull(editor)
        val versionId = runBlocking {
            activity.model.materials.freeze(
                activity.model.notes.state.value.documents.getValue(noteId),
                listOf(recording),
            )
        }
        compose.waitUntil(60_000) {
            activity.model.materials.state.value.entries.any {
                it.id == versionId && it.phase == NoteMaterialPhase.Ready
            }
        }
        // Keep the queued job pending while the account is switched.
        qaText("fault?kind=part&versionId=$versionId")
        val target = checkNotNull(activity.model.uploads.target()) { "当前登录必须能作为上传目标" }
        val jobId = runBlocking { activity.model.uploads.submit(versionId, target) }
        runBlocking { activity.model.uploads.pause(jobId) }
        return NoteUploadStore.at(context.noBackupFilesDir).jobs().first { it.id == jobId }
    }

    private fun openUploadHistory() {
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-top-more"))
        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithTag("notes-upload-history-open").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("note-upload-history").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitEditor(): NativeNotesActivity {
        compose.waitUntil(30_000) { resumedEditor() != null }
        return checkNotNull(resumedEditor())
    }

    private fun resumedEditor(): NativeNotesActivity? {
        var found: NativeNotesActivity? = null
        instrumentation.runOnMainSync {
            found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<NativeNotesActivity>()
                .firstOrNull()
        }
        return found
    }

    private fun finishEditor() {
        val activity = editor ?: return
        runCatching { closeSoftKeyboard() }
        instrumentation.runOnMainSync { activity.finish() }
        compose.waitUntil(30_000) { resumedEditor() == null }
        editor = null
        compose.waitUntil(30_000) { mainActivityResumed() }
        compose.waitForIdle()
    }

    private fun mainActivityResumed(): Boolean {
        var resumed = false
        instrumentation.runOnMainSync {
            resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .any { it is MainActivity && !it.isFinishing }
        }
        return resumed
    }

    private fun startSecondServer(): String {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path?.endsWith("/api/version") == true) {
                    MockResponse().setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"code":0,"data":{"version":"isolated"}}""")
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        secondServer = server
        return server.url("/api/v1/").toString()
    }

    private fun awaitText(text: String, timeoutMillis: Long) {
        compose.waitUntil(timeoutMillis) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertNoText(text: String) {
        assertTrue(
            "当前身份页面不应显示「$text」",
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty(),
        )
    }

    private fun awaitNoListTitle(
        text: String,
        noteId: String,
        timeoutMillis: Long = 30_000,
    ) {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMillis
        while (true) {
            // waitUntil only advances the Compose clock; the LazyColumn needs a real
            // measure/layout pass before its semantics drop the removed item.
            compose.waitForIdle()
            val visible = compose.onAllNodes(
                hasText(text) and hasAnyAncestor(hasTestTag("notes-library")),
            ).fetchSemanticsNodes()
            if (visible.isEmpty()) return
            if (android.os.SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(50)
                continue
            }
            val state = mainNotesModel().notes.state.value
            val ownerState = runCatching {
                NoteFileStore(File(context.noBackupFilesDir, "notes")).ownerState(noteId)
            }.getOrNull()
            Log.i(
                "L09NoListTitle",
                "timeout loaded=${state.loaded} entries=${state.entries.map { it.id to it.title }} " +
                    "documents=${state.documents.keys} binding=${state.binding} " +
                    "ownerName=${state.ownerName} loadFailed=${state.loadFailed} " +
                    "saveProblems=${state.saveProblems} ownerState=$ownerState",
            )
            compose.onAllNodesWithTag("notes-library").printToLog("L09ListFull", maxDepth = 10)
            compose.onAllNodesWithText(text).printToLog("L09NoListTitle")
            throw AssertionError("当前身份列表仍显示「$text」")
        }
    }
    private fun qaText(path: String): String {
        val request = Request.Builder().url("${origin()}/__qa/$path".toHttpUrl()).get().build()
        return http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA $path 失败 HTTP ${response.code}: $body" }
            body
        }
    }

    private fun qaEvent(phase: String, fields: Map<String, String>) {
        val payload = org.json.JSONObject().put("phase", phase)
        fields.forEach { (key, value) -> payload.put(key, value) }
        val request = Request.Builder()
            .url("${origin()}/__qa/event".toHttpUrl())
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA event 失败 HTTP ${response.code}: $body" }
        }
    }

    private fun origin(): String = PimServerEndpoints.from(base).trustedOrigin

    private fun tokenManager(): TokenManager = EntryPointAccessors.fromApplication(
        ApplicationProvider.getApplicationContext<Context>(),
        RootSessionTestEntryPoint::class.java,
    ).tokenManager()

    private fun serverSettingsStore(): ServerSettingsStore = EntryPointAccessors.fromApplication(
        ApplicationProvider.getApplicationContext<Context>(),
        RootSessionTestEntryPoint::class.java,
    ).serverSettingsStore()

    private fun clearServerAndSession() {
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        tokenManager().clear()
    }

    private companion object {
        const val FIXTURE_PASSWORD = "password123"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
