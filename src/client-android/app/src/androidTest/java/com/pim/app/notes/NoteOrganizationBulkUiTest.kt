package com.pim.app.notes

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput

import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.NativeNoteBulkItem
import com.pim.core.contract.NativeNoteBulkPreviewDto
import com.pim.core.contract.NativeNoteBulkPreviewItemDto
import com.pim.core.contract.NativeNoteBulkPreviewStatus
import com.pim.core.contract.NativeNoteBulkReceiptDto
import com.pim.core.contract.NativeNoteBulkReceiptStatus
import com.pim.core.contract.NativeNoteDirectoryItemDto
import com.pim.core.contract.NativeNoteFolderDto
import com.pim.core.contract.NativeNoteFolderPathSegmentDto
import com.pim.core.contract.NativeNoteProcessingSummaryDto
import com.pim.core.contract.NativeNoteRecordingSummaryDto
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NoteOrganizationBulkUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun longPressAddsFolderAndNoteToBulkSelection() {
        val folderId = "00000000-0000-0000-0000-000000000101"
        val noteId = "00000000-0000-0000-0000-000000000102"
        val bulk = mutableStateOf(NoteBulkState())
        compose.setContent {
            PimTheme {
                NoteOrganizationPanel(
                    state = NoteOrganizationState(
                        loaded = true,
                        folders = listOf(organizationFolder(folderId)),
                        items = listOf(organizationItem(noteId)),
                    ),
                    busy = false,
                    bulk = bulk.value,
                    actions = NoteOrganizationActions(
                        toggleBulkSelection = { kind, id ->
                            val current = bulk.value
                            val alreadySelected = current.selection.any { it.kind == kind && it.id == id }
                            val selection = if (alreadySelected) {
                                current.selection.filterNot { it.kind == kind && it.id == id }
                            } else {
                                current.selection + NativeNoteBulkItem(kind = kind, id = id)
                            }
                            bulk.value = current.copy(selection = selection, selectionMode = true)
                        },
                    ),
                )
            }
        }

        compose.onNodeWithTag("note-organization-toggle").performClick()
        compose.onNodeWithTag("note-folder-$folderId").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("已选 1 项").assertExists()
        compose.onNodeWithTag("note-item-selection-$noteId").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(NativeNoteBulkItem(kind = "folder", id = folderId), NativeNoteBulkItem(kind = "note", id = noteId)),
                bulk.value.selection,
            )
            assertEquals(true, bulk.value.selectionMode)
        }
        compose.onNodeWithText("已选 2 项").assertExists()
    }

    @Test
    fun offlineDirectoryDisablesNavigationAndBulkSelection() {
        val folderId = "00000000-0000-0000-0000-000000000104"
        val openedFolders = mutableListOf<String?>()
        compose.setContent {
            PimTheme {
                NoteOrganizationPanel(
                    state = NoteOrganizationState(
                        loaded = true,
                        folders = listOf(organizationFolder(folderId)),
                    ),
                    busy = false,
                    actions = NoteOrganizationActions(openFolder = { openedFolders += it }),
                    offline = true,
                )
            }
        }

        compose.onNodeWithTag("note-organization-toggle").performClick()
        compose.onNodeWithTag("note-bulk-enter").assertIsNotEnabled()
        compose.onNodeWithTag("note-folder-$folderId").performClick()
        compose.onNodeWithText("更多").performClick()
        compose.onNodeWithText("加入批量选择").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(emptyList<String?>(), openedFolders) }
    }

    @Test
    fun offlineRecycleBinShowsOfflineStateInsteadOfLoading() {
        compose.setContent {
            PimTheme {
                NoteOrganizationPanel(
                    state = NoteOrganizationState(),
                    busy = false,
                    actions = NoteOrganizationActions(),
                    offline = true,
                )
            }
        }

        compose.onNodeWithTag("note-recycle-bin-open").performClick()
        compose.onNodeWithText("离线时无法读取回收站，联网后可重试").assertExists()
    }

    @Test
    fun favoriteListShowsMarkerAndSendsSparsePinAndFavoriteUpdates() {
        val noteId = "00000000-0000-0000-0000-000000000106"
        val markerUpdates = mutableListOf<Triple<String, Boolean?, Boolean?>>()
        compose.setContent {
            PimTheme {
                NoteOrganizationPanel(
                    state = NoteOrganizationState(
                        favoritesLoaded = true,
                        favoritesItems = listOf(organizationItem(noteId).copy(isFavorite = true)),
                    ),
                    busy = false,
                    actions = NoteOrganizationActions(
                        setMarkers = { id, isPinned, isFavorite ->
                            markerUpdates += Triple(id, isPinned, isFavorite)
                        },
                    ),
                )
            }
        }

        compose.onNodeWithTag("note-favorites-open").performClick()
        compose.onNodeWithText("批量选择测试").assertExists()
        compose.onNodeWithText("收藏", substring = false).assertExists()
        compose.onNodeWithText("更多").performClick()
        compose.onNodeWithText("置顶").performClick()
        compose.onNodeWithText("更多").performClick()
        compose.onNodeWithText("取消收藏").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(Triple(noteId, true, null), Triple(noteId, null, false)),
                markerUpdates,
            )
        }
    }

    @Test
    fun unresolvedAttemptOffersReceiptQueryAndBlocksASecondExecute() {
        val noteId = "00000000-0000-0000-0000-000000000103"
        compose.setContent {
            PimTheme {
                NoteBulkDialog(
                    folders = emptyList(),
                    busy = false,
                    state = NoteBulkState(
                        selection = listOf(NativeNoteBulkItem(kind = "note", id = noteId)),
                        selectionMode = true,
                        preview = NativeNoteBulkPreviewDto(
                            canSubmit = true,
                            folderCount = 0,
                            items = listOf(
                                NativeNoteBulkPreviewItemDto(
                                    folderCount = 0,
                                    id = "00000000-0000-0000-0000-000000000105",
                                    kind = "folder",
                                    members = emptyList(),
                                    name = "项目",
                                    newName = "项目-2",
                                    noteCount = 1,
                                    path = listOf(NativeNoteFolderPathSegmentDto(folderId = "parent", name = "原位置")),
                                    status = NativeNoteBulkPreviewStatus.RENAME,
                                ),
                            ),
                            noteCount = 1,
                            previewToken = "preview-token",
                            targetPath = emptyList(),
                        ),
                        action = "move",
                        operationId = "operation-id",
                        attemptId = "attempt-id",
                    ),
                    onDismiss = {},
                    onPreview = { _, _ -> },
                    onExecute = {},
                    onRefreshReceipt = {},
                    onRetryFailed = {},
                    onRenameFolder = { _, _ -> },
                    onRemove = {},
                )
            }
        }

        compose.onNodeWithText("当前位置：原位置").assertExists()
        compose.onNodeWithText("移动后名称：项目-2").assertExists()
        compose.onNodeWithTag("note-bulk-reconcile").assertExists().assertIsEnabled()
        compose.onNodeWithTag("note-bulk-execute").assertDoesNotExist()
    }

    @Test
    fun completedReceiptRemainsAccessibleAfterAllSuccessfulRootsAreRemoved() {
        var opened = false
        compose.setContent {
            PimTheme {
                NoteOrganizationPanel(
                    state = NoteOrganizationState(loaded = true),
                    busy = false,
                    bulk = NoteBulkState(
                        selectionMode = true,
                        operationId = "operation-id",
                        attemptId = "attempt-id",
                        receipt = NativeNoteBulkReceiptDto(
                            attemptId = "attempt-id",
                            items = emptyList(),
                            operationId = "operation-id",
                            recordedAt = "2026-12-27T00:00:00Z",
                            status = NativeNoteBulkReceiptStatus.COMPLETED,
                        ),
                    ),
                    actions = NoteOrganizationActions(),
                    onBulkDialogOpenChange = { opened = it },
                )
            }
        }

        compose.onNodeWithText("批量结果").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(true, opened) }
    }

    @Test
    fun folderPickerUsesParentPathToSelectTheCorrectSameNamedFolder() {
        val firstParentId = "00000000-0000-0000-0000-000000000201"
        val secondParentId = "00000000-0000-0000-0000-000000000202"
        val firstArchiveId = "00000000-0000-0000-0000-000000000203"
        val secondArchiveId = "00000000-0000-0000-0000-000000000204"
        val previews = mutableListOf<Pair<String, String?>>()
        compose.setContent {
            PimTheme {
                NoteBulkDialog(
                    state = NoteBulkState(
                        selection = listOf(NativeNoteBulkItem(kind = "note", id = "00000000-0000-0000-0000-000000000205")),
                        selectionMode = true,
                    ),
                    folders = listOf(
                        organizationFolder(firstParentId, "项目 A"),
                        organizationFolder(secondParentId, "项目 B"),
                        organizationFolder(firstArchiveId, "归档", firstParentId),
                        organizationFolder(secondArchiveId, "归档", secondParentId),
                    ),
                    busy = false,
                    onDismiss = {},
                    onPreview = { action, targetFolderId -> previews += action to targetFolderId },
                    onExecute = {},
                    onRefreshReceipt = {},
                    onRetryFailed = {},
                    onRenameFolder = { _, _ -> },
                    onRemove = {},
                )
            }
        }

        compose.onNodeWithText("移动…").performClick()
        compose.onNodeWithTag("note-folder-picker-open-$secondParentId").performClick()
        compose.onNodeWithTag("note-folder-picker-path").assertTextContains("根目录 / 项目 B")
        compose.onNodeWithTag("note-folder-picker-select-$secondArchiveId").performClick()

        compose.runOnIdle { assertEquals(listOf("move" to secondArchiveId), previews) }
    }

    @Test
    fun folderPickerConfirmSelectsTheCurrentlyOpenedNestedFolder() {
        val parentId = "00000000-0000-0000-0000-000000000208"
        val noteId = "00000000-0000-0000-0000-000000000209"
        val previews = mutableListOf<Pair<String, String?>>()
        compose.setContent {
            PimTheme {
                NoteBulkDialog(
                    state = NoteBulkState(
                        selection = listOf(NativeNoteBulkItem(kind = "note", id = noteId)),
                        selectionMode = true,
                    ),
                    folders = listOf(organizationFolder(parentId, "项目 B")),
                    busy = false,
                    onDismiss = {},
                    onPreview = { action, folderId -> previews += action to folderId },
                    onExecute = {},
                    onRefreshReceipt = {},
                    onRetryFailed = {},
                    onRenameFolder = { _, _ -> },
                    onRemove = {},
                )
            }
        }

        compose.onNodeWithText("移动…").performClick()
        compose.onNodeWithTag("note-folder-picker-open-$parentId").performClick()
        compose.onNodeWithTag("note-folder-picker-path").assertTextContains("根目录 / 项目 B")
        compose.onNodeWithTag("note-folder-picker-select-current").performClick()

        compose.runOnIdle { assertEquals(listOf("move" to parentId), previews) }
    }

    @Test
    fun mixedRecordingPreviewAllowsExecutionAndShowsTheRestrictedRoot() {
        val recordingId = "00000000-0000-0000-0000-000000000206"
        val readyId = "00000000-0000-0000-0000-000000000207"
        var executed = false
        compose.setContent {
            PimTheme {
                NoteBulkDialog(
                    state = NoteBulkState(
                        selection = listOf(
                            NativeNoteBulkItem(kind = "note", id = recordingId),
                            NativeNoteBulkItem(kind = "note", id = readyId),
                        ),
                        selectionMode = true,
                        preview = NativeNoteBulkPreviewDto(
                            canSubmit = true,
                            folderCount = 0,
                            items = listOf(
                                bulkPreviewItem(recordingId, "录音中的笔记", NativeNoteBulkPreviewStatus.RECORDING),
                                bulkPreviewItem(readyId, "可回收笔记", NativeNoteBulkPreviewStatus.READY),
                            ),
                            noteCount = 2,
                            previewToken = "preview-token",
                            targetPath = emptyList(),
                        ),
                        action = "recycle",
                    ),
                    folders = emptyList(),
                    busy = false,
                    onDismiss = {},
                    onPreview = { _, _ -> },
                    onExecute = { executed = true },
                    onRefreshReceipt = {},
                    onRetryFailed = {},
                    onRenameFolder = { _, _ -> },
                    onRemove = {},
                )
            }
        }

        compose.onNodeWithText("包含 0 个文件夹、1 篇笔记 · 录音中，禁止回收").assertExists()
        compose.onNodeWithTag("note-bulk-execute").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(true, executed) }
    }
}

private fun organizationFolder(folderId: String, name: String = "工作", parentFolderId: String? = null) = NativeNoteFolderDto(
    createdAt = "2026-12-27T00:00:00Z",
    folderId = folderId,
    name = name,
    parentFolderId = parentFolderId,
    updatedAt = "2026-12-27T00:00:00Z",
)

private fun bulkPreviewItem(id: String, name: String, status: NativeNoteBulkPreviewStatus) = NativeNoteBulkPreviewItemDto(
    folderCount = 0,
    id = id,
    kind = "note",
    members = emptyList(),
    name = name,
    noteCount = 1,
    path = emptyList(),
    status = status,
)

private fun organizationItem(noteId: String) = NativeNoteDirectoryItemDto(
    audio = NativeNoteRecordingSummaryDto(
        recordingCount = 0,
        sampleRate = 16_000,
        totalDurationMilliseconds = 0,
        totalSamples = 0,
    ),
    createdAt = "2026-12-27T00:00:00Z",
    currentVersionId = "version-id",
    folderPath = emptyList(),
    hasConflict = false,
    noteId = noteId,
    processing = NativeNoteProcessingSummaryDto(
        organizationState = NoteProcessingChainState.NOTAPPLICABLE,
        state = NoteProcessingState.WAITINGFORMATERIAL,
        transcriptionState = NoteProcessingChainState.NOTAPPLICABLE,
        uploadCreatedAt = "2026-12-27T00:00:00Z",
        uploadPhase = "",
    ),
    title = "批量选择测试",
)
