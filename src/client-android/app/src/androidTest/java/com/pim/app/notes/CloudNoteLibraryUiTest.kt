package com.pim.app.notes

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.NativeNoteProcessingSummaryDto
import com.pim.core.contract.NativeNoteRecordingSummaryDto
import com.pim.core.contract.NativeNoteSummaryDto
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import com.pim.app.RequiresDevice

class CloudNoteLibraryUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun cloudListShowsMarkersAndSendsSparseMarkerUpdates() {
        val noteId = "00000000-0000-0000-0000-000000000011"
        var cloudNotes by mutableStateOf(
            CloudNotesState(
                loaded = true,
                entries = listOf(CloudNoteEntry(cloudNoteSummary("v1", noteId, "完整列表标记回归", favorite = true))),
            ),
        )
        val markerUpdates = mutableListOf<Triple<String, Boolean?, Boolean?>>()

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
                    cloudNotes = cloudNotes,
                    organizationActions = NoteOrganizationActions(
                        setMarkers = { id, isPinned, isFavorite ->
                            markerUpdates += Triple(id, isPinned, isFavorite)
                            cloudNotes = cloudNotes.copy(
                                entries = cloudNotes.entries.map { entry ->
                                    if (entry.summary.noteId != id) entry else entry.copy(
                                        summary = entry.summary.copy(
                                            isPinned = isPinned ?: entry.summary.isPinned,
                                            isFavorite = isFavorite ?: entry.summary.isFavorite,
                                        ),
                                    )
                                },
                            )
                        },
                    ),
                )
            }
        }

        compose.onNodeWithTag("notes-library")
            .performScrollToNode(hasTestTag("cloud-note-markers-$noteId"))
        compose.onNodeWithText("收藏", substring = true).assertExists()
        compose.onNodeWithTag("cloud-note-markers-$noteId").performClick()
        compose.onNodeWithText("置顶").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(listOf(Triple(noteId, true, null)), markerUpdates)
        }
        compose.onNodeWithText("置顶 · 收藏").assertExists()

        compose.onNodeWithTag("cloud-note-markers-$noteId").performClick()
        compose.onNodeWithText("取消收藏").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(listOf(Triple(noteId, true, null), Triple(noteId, null, false)), markerUpdates)
        }
        compose.onNodeWithText("置顶").assertExists()
        compose.onNodeWithText("收藏").assertDoesNotExist()
    }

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
        compose.onNodeWithTag("notes-more-toggle").performClick()
        compose.onNodeWithText("离线文档包仅用于文件交换、备份或恢复旧包，不是日常云端笔记列表的同步步骤。包内可能含录音；网页端导入不支持录音，不能作为通用互导格式。").assertExists()
        compose.onNodeWithText("导入可编辑文档包").assertExists()
    }

    @RequiresDevice
    @Test fun cloudCardUnlocksAfterRestoreFinishesAndMoreActionsStartCollapsed() {
        val noteId = "00000000-0000-0000-0000-000000000001"
        var busy by mutableStateOf(false)
        var restoreCalls = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = busy,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    cloudNotes = CloudNotesState(
                        loaded = true,
                        entries = listOf(CloudNoteEntry(cloudNoteSummary("v1", noteId, "云端测试笔记"))),
                    ),
                    onOpenCloudNote = { restoreCalls++; busy = true },
                )
            }
        }
        compose.onNodeWithTag("notes-more-toggle").assertExists()
        compose.onNodeWithTag("note-asr-open").assertDoesNotExist()
        compose.onNodeWithTag("cloud-note-open-$noteId").performClick()
        compose.runOnIdle { busy = false }
        compose.waitForIdle()
        compose.onNodeWithTag("cloud-note-open-$noteId").assertIsEnabled()
        compose.runOnIdle { assert(restoreCalls == 1) }
    }
}


// 契约里的 NativeNoteSummaryDto 带完整 processing/audio 摘要（A02 列表摘要，pim-api #625）。
// 这里只造测试需要的那几个字段，避免每次契约加字段都要改一堆位置参数。
private fun cloudNoteSummary(
    versionId: String,
    noteId: String,
    title: String,
    pinned: Boolean = false,
    favorite: Boolean = false,
) =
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
        isFavorite = favorite,
        isPinned = pinned,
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
