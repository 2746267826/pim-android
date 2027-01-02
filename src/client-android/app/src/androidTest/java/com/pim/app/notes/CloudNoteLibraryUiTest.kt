package com.pim.app.notes

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.NativeNoteProcessingSummaryDto
import com.pim.core.contract.NativeNoteRecordingSummaryDto
import com.pim.core.contract.NativeNoteSummaryDto
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState
import org.junit.Rule
import org.junit.Test
import com.pim.app.RequiresDevice

class CloudNoteLibraryUiTest {
    @get:Rule val compose = createComposeRule()

    @RequiresDevice
    @Test fun cloudDownloadAndOfflinePackageAreClearlyDifferentFlows() {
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
                    cloudNotes = CloudNotesState(loaded = true),
                )
            }
        }

        compose.onNodeWithText("云端笔记").assertExists()
        compose.onNodeWithText("列表会自动查找云端副本；点选后才下载并校验到本机。本机已有同一笔记时不会自动覆盖。").assertExists()
        compose.onNodeWithText("导入可编辑文档包").assertDoesNotExist()
        compose.onNodeWithTag("notes-library")
            .performScrollToNode(hasTestTag("notes-more-toggle"))
        compose.onNodeWithTag("notes-more-toggle").performClick()
        compose.onNodeWithText("离线文档包仅用于文件交换、备份或恢复旧包，不是日常云端笔记列表的同步步骤。包内可能含录音；网页端导入不支持录音，不能作为通用互导格式。").assertExists()
        compose.onNodeWithText("导入可编辑文档包").assertExists()
    }

    @Test fun cloudCardUnlocksAfterRestoreFinishesAndMoreActionsStartCollapsed() {
        val noteId = "00000000-0000-0000-0000-000000000001"
        var restoreCalls = 0
        var finishRestore: (() -> Unit)? = null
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
                    cloudNotes = CloudNotesState(
                        loaded = true,
                        entries = listOf(CloudNoteEntry(cloudNoteSummary("v1", noteId, "云端测试笔记"))),
                    ),
                    onOpenCloudNote = { _, onFinished ->
                        restoreCalls++
                        finishRestore = onFinished
                    },
                )
            }
        }
        compose.onNodeWithTag("notes-library")
            .performScrollToNode(hasTestTag("notes-more-toggle"))
        compose.onNodeWithTag("notes-more-toggle").assertExists()
        compose.onNodeWithTag("note-asr-open").assertDoesNotExist()
        compose.onNodeWithTag("cloud-note-open-$noteId").performClick()
        compose.onNodeWithTag("cloud-note-open-$noteId").assertIsNotEnabled()
        compose.runOnIdle { checkNotNull(finishRestore).invoke() }
        compose.waitForIdle()
        compose.onNodeWithTag("cloud-note-open-$noteId").assertIsEnabled()
        compose.runOnIdle { assert(restoreCalls == 1) }
    }
}


// 契约里的 NativeNoteSummaryDto 带完整 processing/audio 摘要（A02 列表摘要，pim-api #625）。
// 这里只造测试需要的那几个字段，避免每次契约加字段都要改一堆位置参数。
private fun cloudNoteSummary(versionId: String, noteId: String, title: String) =
    NativeNoteSummaryDto(
        audio = NativeNoteRecordingSummaryDto(
            recordingCount = 0,
            sampleRate = 16_000,
            totalDurationMilliseconds = 0,
            totalSamples = 0,
        ),
        createdAt = "2026-11-05T00:00:00Z",
        currentVersionId = versionId,
        hasConflict = false,
        lastModifiedAt = "2026-11-05T00:00:00Z",
        noteId = noteId,
        processing = NativeNoteProcessingSummaryDto(
            organizationState = NoteProcessingChainState.NOTAPPLICABLE,
            state = NoteProcessingState.COMPLETED,
            transcriptionState = NoteProcessingChainState.SUCCEEDED,
            uploadCreatedAt = "2026-11-05T00:00:00Z",
            uploadPhase = "Completed",
        ),
        title = title,
    )
