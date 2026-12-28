package com.pim.app.recycle

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.activity.ComponentActivity
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.UnifiedRecycleBinItemDto

class RecycleBinScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun showsTheFourFixedDomainsAndSupportsCrossDomainSelection() {
        setContent()

        listOf("notes", "files", "tasks", "calendar").forEach { domain ->
            compose.onAllNodesWithTag("recycle-bin-group-$domain").assertCountEquals(1)
        }
        compose.onNodeWithTag("recycle-bin-item-notes|note-1|note").performClick()
        compose.onNodeWithTag("recycle-bin-item-files|file-1|file").performClick()
        compose.onNodeWithTag("recycle-bin-selection-summary").assertIsDisplayed()
        compose.onNodeWithText("已选择 2 项，可跨领域提交").assertIsDisplayed()
    }

    @Test
    fun showsPerItemReceiptAfterRestoreConfirmation() {
        setContent()

        compose.onNodeWithTag("recycle-bin-item-notes|note-1|note").performClick()
        compose.onNodeWithTag("recycle-bin-restore").performClick()
        compose.onAllNodesWithText("将按领域逐项提交恢复，并保留冲突、来源待处理和部分失败回执。")
            .assertCountEquals(1)
        compose.onNodeWithTag("recycle-bin-confirm").performClick()
        compose.onAllNodesWithTag("recycle-bin-receipt-notes|note-1|note").assertCountEquals(1)
        compose.onAllNodesWithText("恢复 · succeeded · 已恢复", substring = true).assertCountEquals(1)
    }

    @Test
    fun showsPermanentPurgeConfirmationWithSourceSemantics() {
        setContent()

        compose.onNodeWithTag("recycle-bin-item-files|file-1|file").performClick()
        compose.onNodeWithTag("recycle-bin-purge").performClick()
        compose.onAllNodesWithText("将按领域逐项永久清理已选择的项目。来源网盘项目仍以来源回执为准，此操作无法撤销。")
            .assertCountEquals(1)
        compose.onNodeWithTag("recycle-bin-cancel").performClick()
        compose.onAllNodesWithTag("recycle-bin-confirm").assertCountEquals(0)
    }

    @Test
    fun accessErrorOffersAccountAndServerSettings() {
        var settingsOpened = false
        compose.setContent {
            PimTheme {
                var opened by remember { mutableStateOf(false) }
                Column {
                    RecycleBinContent(
                        state = RecycleBinUiState(
                            error = "登录状态已失效，请先登录后重试",
                            accessError = RecycleBinAccessError.Unauthorized,
                        ),
                        onBack = null,
                        onOpenSettings = {
                            settingsOpened = true
                            opened = true
                        },
                        onRefresh = {},
                        onQueryChange = {},
                        onSearch = {},
                        onToggleSelection = {},
                        onClearSelection = {},
                        onRequestAction = {},
                        onDismissAction = {},
                        onConfirmAction = {},
                        onLoadMore = {},
                        onClearReceipts = {},
                    )
                    if (opened) androidx.compose.material3.Text("settings-opened")
                }
            }
        }

        compose.onNodeWithTag("recycle-bin-open-settings").performClick()
        compose.onAllNodesWithText("settings-opened").assertCountEquals(1)
        assertTrue(settingsOpened)
    }

    private fun setContent() {
        compose.setContent {
            PimTheme {
                var state by remember { mutableStateOf(initialState()) }
                RecycleBinContent(
                    state = state,
                    onBack = null,
                    onOpenSettings = {},
                    onRefresh = {},
                    onQueryChange = { state = state.copy(query = it) },
                    onSearch = {},
                    onToggleSelection = { item ->
                        val selected = state.selectedKeys
                        state = state.copy(
                            selectedKeys = if (item.key in selected) selected - item.key else selected + item.key,
                        )
                    },
                    onClearSelection = { state = state.copy(selectedKeys = emptySet()) },
                    onRequestAction = { state = state.copy(pendingAction = it) },
                    onDismissAction = { state = state.copy(pendingAction = null) },
                    onConfirmAction = {
                        val receipt = RecycleBinReceiptUi(
                            key = "notes|note-1|note",
                            title = "会议记录",
                            domain = "笔记",
                            action = "恢复",
                            status = "succeeded",
                            message = "已恢复",
                        )
                        state = state.copy(pendingAction = null, receipts = listOf(receipt))
                    },
                    onLoadMore = {},
                    onClearReceipts = { state = state.copy(receipts = emptyList()) },
                )
            }
        }
    }

    private fun initialState(): RecycleBinUiState {
        val items = mapOf(
            RecycleBinDomain.Notes to listOf(item("notes", "note-1", "会议记录", "note")),
            RecycleBinDomain.Files to listOf(item("files", "file-1", "项目资料", "file")),
            RecycleBinDomain.Tasks to listOf(item("tasks", "task-1", "跟进事项", "task")),
            RecycleBinDomain.Calendar to listOf(item("calendar", "event-1", "团队会议", "calendar")),
        )
        return RecycleBinUiState(items = items)
    }

    private fun item(domain: String, id: String, title: String, type: String): RecycleBinItemUi =
        RecycleBinItemUi(
            domain = RecycleBinDomain.fromWire(domain)!!,
            item = UnifiedRecycleBinItemDto(
                affectedCount = 1,
                domain = domain,
                expectedDeletedAt = "2026-12-28T00:00:00Z",
                id = id,
                location = "根目录",
                recycledAt = "2026-12-27T00:00:00Z",
                restoreScope = "单项",
                revision = "1",
                source = "本地",
                title = title,
                type = type,
            ),
        )
}
