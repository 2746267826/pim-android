package com.pim.app.notes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NoteA03StateMatrixTest {
    @get:Rule val compose = createComposeRule()

    @Test fun emptyLibraryKeepsOnlyUsefulStartingCopy() {
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        compose.onNodeWithTag("notes-empty").assertIsDisplayed()
        compose.onNodeWithText("从一页空白开始").assertIsDisplayed()
        compose.onNodeWithText("写笔记、拍照片", substring = true).assertIsDisplayed()
        compose.onNodeWithText("本机 · 离线记录").assertDoesNotExist()
        compose.onNodeWithText("笔记").assertDoesNotExist()
        compose.onNodeWithText("1 篇记录，保存在这台设备").assertDoesNotExist()
        compose.onNode(hasText("全程可以离线", substring = true)).assertDoesNotExist()
        compose.onNodeWithTag("notes-create").assertIsEnabled()
    }

    @Test fun loadingLibraryShowsProgressAndBlocksCreation() {
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        compose.onNodeWithTag("notes-loading").assertIsDisplayed()
        compose.onNodeWithText("正在读取记录…").assertIsDisplayed()
        compose.onNodeWithTag("notes-create").assertIsNotEnabled()
    }

    @Test fun failedReadOffersRetryInsteadOfAskingForPageReopen() {
        var reloads = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loadFailed = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    onReloadNotes = { reloads++ },
                )
            }
        }

        compose.onNodeWithTag("notes-load-failed").assertIsDisplayed()
        compose.onNodeWithText("本地记录暂时无法读取，原文件保留。").assertIsDisplayed()
        compose.onNode(hasText("请重新打开页面", substring = true)).assertDoesNotExist()
        compose.onNodeWithTag("notes-reload").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, reloads) }
    }

    @Test fun searchMissUsesPlainNoteLanguage() {
        val note = document("课堂笔记")
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(note),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        compose.onNodeWithTag("notes-search").performTextInput("不存在的标题")
        compose.onNodeWithTag("notes-no-results").assertIsDisplayed()
        compose.onNodeWithText("没有匹配的笔记").assertIsDisplayed()
        compose.onNodeWithText("没有匹配的本机笔记").assertDoesNotExist()
    }

    @Test fun failedReloadWithAnEmptyPreviousListDoesNotShowTheEmptyState() {
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = true, loadFailed = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        compose.onNodeWithTag("notes-load-failed").assertIsDisplayed()
        compose.onNodeWithTag("notes-empty").assertDoesNotExist()
        compose.onNodeWithText("从一页空白开始").assertDoesNotExist()
    }

    @Test fun uploadHistoryReadFailureDoesNotClaimThereAreNoUploads() {
        var reloads = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(readState = NoteUploadReadState.Partial),
                    onReloadUploads = { reloads++ },
                )
            }
        }

        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithTag("notes-upload-history-open").performClick()
        compose.onNodeWithTag("note-upload-history").assertIsDisplayed()
        compose.onNodeWithText("部分上传任务无法读取，原文件保留；其余任务继续处理。").assertIsDisplayed()
        compose.onNodeWithText("暂无上传记录").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-reload").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, reloads) }
    }

    @Test fun uploadHistoryTotalReadFailureExplainsThatNothingCouldBeRead() {
        var reloads = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(readState = NoteUploadReadState.Failed),
                    onReloadUploads = { reloads++ },
                )
            }
        }

        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithTag("notes-upload-history-open").performClick()
        compose.onNodeWithText("上传记录暂时无法读取，原文件保留；恢复后会重新接上后台上传。")
            .assertIsDisplayed()
        compose.onNodeWithText("部分上传任务无法读取，原文件保留；其余任务继续处理。")
            .assertDoesNotExist()
        compose.onNodeWithText("暂无上传记录").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-reload").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, reloads) }
    }

    @Test fun uploadRecoveryFailureDoesNotClaimThereAreNoUploads() {
        var reloads = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(
                        readState = NoteUploadReadState.Ready,
                        recoveryStep = NoteUploadRecoveryStep.Failed,
                    ),
                    onReloadUploads = { reloads++ },
                )
            }
        }

        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithText("上传记录 · 恢复未完成").assertIsDisplayed()
        compose.onNodeWithTag("notes-upload-history-open").performClick()
        compose.onNodeWithText("上传记录已读取，但后台上传恢复未完成；本机任务仍保留。")
            .assertIsDisplayed()
        compose.onNodeWithText("暂无上传记录").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-reload").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, reloads) }
    }

    @Test fun loadingUploadHistoryShowsProgressInsteadOfAnEmptyClaim() {
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(),
                )
            }
        }

        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithTag("notes-upload-history-open").performClick()
        compose.onNodeWithTag("note-upload-loading").assertIsDisplayed()
        compose.onNodeWithText("正在读取上传记录…").assertIsDisplayed()
        compose.onNodeWithText("暂无上传记录").assertDoesNotExist()
    }

    @Test fun failedUploadCanRetryFromTheNotesOwnHistory() {
        val note = document("项目周会")
        val other = document("阅读随记")
        val job = uploadJob(note.id, NoteUploadPhase.Failed)
        var resumed: String? = null
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(note, other),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(readState = NoteUploadReadState.Ready, jobs = listOf(job)),
                    currentTarget = NoteUploadTarget(BoundUploadSession(job.serverIdentity, job.ownerId), "测试账号"),
                    onResumeUpload = { resumed = it },
                )
            }
        }

        compose.onNodeWithTag("note-upload-notice-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传未完成", substring = true)
        compose.onNodeWithTag("note-upload-issue-${note.id}").performClick()
        compose.onNodeWithText("仅显示《项目周会》关联的上传任务").assertIsDisplayed()
        compose.onNodeWithTag("note-upload-resume-${job.id}").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(job.id, resumed) }
        compose.onNodeWithTag("note-upload-notice-${other.id}").assertDoesNotExist()
    }

    @Test fun conflictNoticeOpensHistoryAndPointsAtExplicitResolution() {
        val note = document("访谈原稿")
        val job = uploadJob(note.id, NoteUploadPhase.Conflict)
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(note),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(readState = NoteUploadReadState.Ready, jobs = listOf(job)),
                    currentTarget = NoteUploadTarget(BoundUploadSession(job.serverIdentity, job.ownerId), "测试账号"),
                )
            }
        }

        compose.onNodeWithTag("note-upload-notice-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传冲突", substring = true)
        compose.onNodeWithTag("note-upload-issue-${note.id}").performClick()
        compose.onNodeWithText("服务器保留了双方完整材料；请在材料版本中查看双方摘要并显式选择保留版本。")
            .assertExists()
        compose.onNodeWithTag("note-conflict-keep-local-${job.id}").assertDoesNotExist()
    }

    @Test fun totalMaterialReadFailureOffersInlineReload() {
        var reloads = 0
        compose.setContent {
            PimTheme {
                MaterialReadFailureNotice(
                    materials = NoteMaterialsState(loadFailed = true),
                    onReload = { reloads++ },
                )
            }
        }

        compose.onNodeWithText("材料版本暂时无法读取，原文件保留。").assertIsDisplayed()
        compose.onNodeWithTag("material-read-failure-reload").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, reloads) }
    }

    @Test fun partialMaterialReadFailureUsesDistinctCopyAndOffersInlineReload() {
        var reloads = 0
        val unreadable = NoteMaterialEntry(
            id = newNoteId(),
            noteId = null,
            revision = null,
            createdAtMillis = null,
            phase = NoteMaterialPhase.Failed,
            problem = NoteMaterialProblem.Unreadable,
        )
        compose.setContent {
            PimTheme {
                MaterialReadFailureNotice(
                    materials = NoteMaterialsState(loaded = true, entries = listOf(unreadable)),
                    onReload = { reloads++ },
                )
            }
        }

        compose.onNodeWithText("部分材料版本无法读取或确定归属，原文件保留；其余版本仍可使用。")
            .assertIsDisplayed()
        compose.onNodeWithText("材料版本暂时无法读取，原文件保留。").assertDoesNotExist()
        compose.onNodeWithTag("material-read-failure-reload").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, reloads) }
    }

    private fun document(title: String): NoteDocument = NoteDocument.create().withTitle(title)

    private fun state(vararg documents: NoteDocument) = NotesState(
        loaded = true,
        entries = documents.map { NoteEntry(it.id, it.title) },
        documents = documents.associateBy { it.id },
    )

    private fun uploadJob(noteId: String, phase: NoteUploadPhase): NoteUploadJob = NoteUploadJob(
        id = newNoteId(),
        versionId = newNoteId(),
        noteId = noteId,
        revision = 1,
        serverIdentity = "https://pim.example.test",
        ownerId = "00000000-0000-0000-0000-0000000000aa",
        ownerName = "测试账号",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = 1,
        phase = phase,
        totalBytes = 1024,
    )
}
