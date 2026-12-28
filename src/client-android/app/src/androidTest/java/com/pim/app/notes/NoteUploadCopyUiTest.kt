package com.pim.app.notes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.fetchSemanticsNodes
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.ui.theme.PimTheme
import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteUploadCopyUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun failedUploadKeepsItsReasonAndRetryActionWhileDetailsStartCollapsed() {
        val job = failedJob()
        var retried: String? = null
        compose.setContent {
            PimTheme {
                NoteUploadJobs(
                    state = NoteUploadsState(loaded = true, jobs = listOf(job)),
                    target = targetFor(job),
                    onResume = { retried = it },
                    onPause = {},
                )
            }
        }

        val card = "note-upload-${job.id}"
        compose.onNodeWithTag(card).assertTextContains("上传未完成，可重试")
        compose.onNodeWithTag(card).assertTextContains("网络连接中断，请检查网络后重试。")
        assertTrue(compose.onAllNodesWithText("保存时版本：${job.revision} · 材料标识：${job.versionId}", useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty())
        compose.onNodeWithTag("note-upload-resume-${job.id}").assertIsDisplayed().performClick()
        compose.runOnIdle { assert(retried == job.id) }

        compose.onNodeWithTag("note-upload-receipt-toggle-${job.id}").performClick()
        compose.onNodeWithText("保存时版本：${job.revision} · 材料标识：${job.versionId}", useUnmergedTree = true)
            .assertIsDisplayed()
    }

    @Test
    fun uploadDetailsDisappearWhenTheSignedInAccountChanges() {
        val job = failedJob()
        val originalTarget = targetFor(job)
        var target by mutableStateOf(originalTarget)
        compose.setContent {
            PimTheme {
                NoteUploadJobs(
                    state = NoteUploadsState(loaded = true, jobs = listOf(job)),
                    target = target,
                    onResume = {},
                    onPause = {},
                )
            }
        }

        compose.onNodeWithTag("note-upload-receipt-toggle-${job.id}").performClick()
        compose.onNodeWithText("账号：测试账号 · 服务器：https://pim.example", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.runOnUiThread {
            target = NoteUploadTarget(
                binding = BoundUploadSession("https://pim.example", "22222222-2222-4222-8222-222222222222"),
                name = "另一个账号",
            )
        }
        compose.waitForIdle()

        compose.onNodeWithText("这次上传只属于原账号和服务器。请切回后查看原因并继续。").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithTag("note-upload-receipt-toggle-${job.id}")
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty())
        assertTrue(compose.onAllNodesWithText("账号：测试账号 · 服务器：https://pim.example", useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty())
        assertTrue(compose.onAllNodesWithText("上传记录：${job.id}", useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty())
        compose.onNodeWithTag("note-upload-resume-${job.id}").assertIsNotEnabled()
    }

    private fun failedJob() = NoteUploadJob(
        id = "00000000-0000-0000-0000-000000000001",
        versionId = "00000000-0000-0000-0000-000000000002",
        noteId = "00000000-0000-0000-0000-000000000003",
        revision = 7,
        serverIdentity = "https://pim.example",
        ownerId = "11111111-1111-4111-8111-111111111111",
        ownerName = "测试账号",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = 1,
        phase = NoteUploadPhase.Failed,
        totalBytes = 512,
        problem = "网络连接中断，请检查网络后重试。",
    )

    private fun targetFor(job: NoteUploadJob) = NoteUploadTarget(
        binding = BoundUploadSession(job.serverIdentity, job.ownerId),
        name = job.ownerName,
    )
}
