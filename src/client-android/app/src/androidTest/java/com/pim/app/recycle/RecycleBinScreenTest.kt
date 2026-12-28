package com.pim.app.recycle

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.test.performScrollTo
import androidx.activity.ComponentActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.RecycleBinBatchReceiptDto
import com.pim.core.contract.RecycleBinBatchReceiptDtoApiResponse
import com.pim.core.contract.RecycleBinItemResultDto
import com.pim.core.contract.RecycleBinPurgeRequest
import com.pim.core.contract.UnifiedRecycleBinItemDto
import com.pim.core.contract.UnifiedRecycleBinPageDto
import com.pim.core.contract.UnifiedRecycleBinPageDtoApiResponse
import com.pim.core.contract.UnifiedRecycleBinRestoreRequest
import com.pim.core.contract.UnifiedRecycleBinRestoreResponse
import com.pim.core.contract.UnifiedRecycleBinRestoreResponseApiResponse
import com.pim.core.contract.UnifiedRecycleBinRestoreResultDto

class RecycleBinScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun showsTheFourFixedDomainsAndSupportsCrossDomainSelection() {
        setContent()

        listOf("notes", "files", "tasks", "calendar").forEach { domain ->
            compose.onNodeWithTag("recycle-bin-group-$domain").performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag("recycle-bin-item-notes|note-1|note").performScrollTo().performClick()
        compose.onNodeWithTag("recycle-bin-item-files|file-1|file").performScrollTo().performClick()
        compose.onNodeWithTag("recycle-bin-selection-actions").assertIsDisplayed()
        compose.onNodeWithTag("recycle-bin-selection-summary").assertIsDisplayed()
        compose.onNodeWithText("已选择 2 项，可跨领域提交").assertIsDisplayed()
    }

    @Test
    fun showsPerItemReceiptAfterRestoreConfirmation() {
        val dataSource = FakeRecycleBinDataSource()
        setScreen(dataSource)

        listOf("notes|note-1|note", "files|file-1|file", "tasks|task-1|task", "calendar|event-1|calendar")
            .forEach { key ->
                compose.onNodeWithTag("recycle-bin-item-$key").performScrollTo().performClick()
            }
        compose.onNodeWithTag("recycle-bin-restore").assertIsDisplayed().performClick()
        compose.onNodeWithTag("recycle-bin-action-confirmation").assertIsDisplayed()
        compose.onAllNodesWithText("将按领域逐项提交恢复，并保留冲突、来源待处理和部分失败回执。")
            .assertCountEquals(1)
        compose.onNodeWithText("将按领域逐项提交恢复，并保留冲突、来源待处理和部分失败回执。")
            .assertIsDisplayed()
        compose.onNodeWithTag("recycle-bin-confirm").performClick()
        compose.onNodeWithTag("recycle-bin-receipt-notes|note-1|note").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("recycle-bin-receipt-files|file-1|file").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("recycle-bin-receipt-tasks|task-1|task").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("recycle-bin-receipt-calendar|event-1|calendar").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("恢复 · restored · 已恢复", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText("恢复 · conflict · 目标文件已变化", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText("恢复 · source_pending · 来源项目尚未完成", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText(
            "恢复 · missing_receipt · 服务器没有返回该项目的领域回执：服务器未返回日历项目回执",
            substring = true,
        ).assertCountEquals(1)
        compose.onAllNodesWithText("来源：网盘").assertCountEquals(1)
        compose.onAllNodesWithText("来源：本地").assertCountEquals(3)
        compose.onNodeWithText("服务器恢复范围：笔记根目录").performScrollTo().assertIsDisplayed()
        assertEquals(1, dataSource.restoreCalls)
    }

    @Test
    fun restoreConfirmationCanBeCancelledWithoutSubmittingOrClearingSelection() {
        val dataSource = FakeRecycleBinDataSource()
        val viewModel = setScreen(dataSource)

        compose.onNodeWithTag("recycle-bin-item-notes|note-1|note").performScrollTo().performClick()
        compose.onNodeWithTag("recycle-bin-restore").performClick()
        compose.onNodeWithTag("recycle-bin-cancel").performClick()

        assertEquals(0, dataSource.restoreCalls)
        assertEquals(setOf("notes|note-1|note"), viewModel.state.value.selectedKeys)
        assertTrue(viewModel.state.value.receipts.isEmpty())
    }

    @Test
    fun showsPermanentPurgeReceiptReturnedByTheServer() {
        val dataSource = FakeRecycleBinDataSource().apply {
            purgeResponse = RecycleBinBatchReceiptDtoApiResponse(
                code = 0,
                data = RecycleBinBatchReceiptDto(
                    action = "purge",
                    failed = 1,
                    items = listOf(
                        RecycleBinItemResultDto(
                            action = "purge",
                            domain = "files",
                            id = "file-1",
                            index = 0,
                            message = "等待来源网盘确认清理",
                            source = "来源网盘",
                            status = "source_pending",
                            title = "项目资料",
                        ),
                    ),
                    receiptId = "receipt-purge-screen",
                    sourcePending = 1,
                    succeeded = 0,
                ),
                message = "部分清理完成",
                timestamp = "2026-12-28T00:00:00Z",
            )
        }
        setScreen(dataSource)

        compose.onNodeWithTag("recycle-bin-item-files|file-1|file").performScrollTo().performClick()
        compose.onNodeWithTag("recycle-bin-purge").performClick()
        compose.onNodeWithTag("recycle-bin-confirm").performClick()

        compose.onNodeWithTag("recycle-bin-receipt-files|file-1|file").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("永久清理 · source_pending · 等待来源网盘确认清理", substring = true)
            .assertCountEquals(1)
        compose.onNodeWithText("来源：来源网盘").performScrollTo().assertIsDisplayed()
        assertEquals(1, dataSource.purgeCalls)
    }

    @Test
    fun showsPermanentPurgeConfirmationWithSourceSemantics() {
        val dataSource = FakeRecycleBinDataSource()
        val viewModel = setScreen(dataSource)

        compose.onNodeWithTag("recycle-bin-item-files|file-1|file").performScrollTo().performClick()
        compose.onNodeWithTag("recycle-bin-purge").assertIsDisplayed().performClick()
        compose.onNodeWithTag("recycle-bin-action-confirmation").assertIsDisplayed()
        compose.onAllNodesWithText("将按领域逐项永久清理已选择的项目。来源网盘项目仍以来源回执为准，此操作无法撤销。")
            .assertCountEquals(1)
        compose.onNodeWithText("将按领域逐项永久清理已选择的项目。来源网盘项目仍以来源回执为准，此操作无法撤销。")
            .assertIsDisplayed()
        compose.onNodeWithTag("recycle-bin-cancel").performClick()
        compose.onAllNodesWithTag("recycle-bin-confirm").assertCountEquals(0)
        assertEquals(0, dataSource.purgeCalls)
        assertEquals(setOf("files|file-1|file"), viewModel.state.value.selectedKeys)
    }

    @Test
    fun accessErrorOffersAccountAndServerSettings() {
        var settingsOpened = false
        compose.setContent {
            PimTheme {
                var opened by remember { mutableStateOf(false) }
                Box(Modifier.fillMaxSize()) {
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
                    if (opened) {
                        androidx.compose.material3.Text("settings-opened", modifier = Modifier.align(Alignment.Center))
                    }
                }
            }
        }

        compose.onNodeWithTag("recycle-bin-open-settings").performClick()
        compose.onNodeWithText("settings-opened").assertIsDisplayed()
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
                            restoreScope = "笔记根目录",
                        )
                        state = state.copy(pendingAction = null, receipts = listOf(receipt))
                    },
                    onLoadMore = {},
                    onClearReceipts = { state = state.copy(receipts = emptyList()) },
                )
            }
        }
    }

    private fun setScreen(dataSource: FakeRecycleBinDataSource): RecycleBinViewModel {
        val viewModel = RecycleBinViewModel(dataSource)
        compose.setContent {
            PimTheme {
                RecycleBinScreen(viewModel = viewModel)
            }
        }
        return viewModel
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

    private class FakeRecycleBinDataSource : RecycleBinDataSource {
        private val items = listOf(
            dtoItem("notes", "note-1", "会议记录", "note", "本地"),
            dtoItem("files", "file-1", "项目资料", "file", "网盘"),
            dtoItem("tasks", "task-1", "跟进事项", "task", "本地"),
            dtoItem("calendar", "event-1", "团队会议", "calendar", "本地"),
        )
        var restoreCalls = 0
            private set
        var purgeCalls = 0
            private set
        var purgeResponse = RecycleBinBatchReceiptDtoApiResponse(
            code = 0,
            data = RecycleBinBatchReceiptDto(
                action = "purge",
                failed = 0,
                items = emptyList(),
                receiptId = "receipt-purge-default",
                sourcePending = 0,
                succeeded = 0,
            ),
            message = "未设置清理回执",
            timestamp = "2026-12-28T00:00:00Z",
        )

        override suspend fun list(
            search: String?,
            page: Int,
            pageSize: Int,
        ) = UnifiedRecycleBinPageDtoApiResponse(
            code = 0,
            data = UnifiedRecycleBinPageDto(items = items, page = page, pageSize = pageSize, totalCount = items.size),
            message = "OK",
            timestamp = "2026-12-28T00:00:00Z",
        )

        override suspend fun restore(
            request: UnifiedRecycleBinRestoreRequest,
        ): UnifiedRecycleBinRestoreResponseApiResponse {
            restoreCalls += 1
            return UnifiedRecycleBinRestoreResponseApiResponse(
                code = 0,
                data = UnifiedRecycleBinRestoreResponse(
                    results = listOf(
                        UnifiedRecycleBinRestoreResultDto(
                            domain = "notes",
                            id = "note-1",
                            message = "已恢复",
                            restoreScope = "笔记根目录",
                            status = "restored",
                            type = "note",
                        ),
                        UnifiedRecycleBinRestoreResultDto(
                            domain = "files",
                            id = "file-1",
                            message = "目标文件已变化",
                            status = "conflict",
                            type = "file",
                        ),
                        UnifiedRecycleBinRestoreResultDto(
                            domain = "tasks",
                            id = "task-1",
                            message = "来源项目尚未完成",
                            status = "source_pending",
                            type = "task",
                        ),
                    ),
                ),
                message = "服务器未返回日历项目回执",
                timestamp = "2026-12-28T00:00:00Z",
            )
        }

        override suspend fun purge(request: RecycleBinPurgeRequest): RecycleBinBatchReceiptDtoApiResponse {
            purgeCalls += 1
            return purgeResponse
        }

        private fun dtoItem(domain: String, id: String, title: String, type: String, source: String) =
            UnifiedRecycleBinItemDto(
                affectedCount = 1,
                domain = domain,
                expectedDeletedAt = "2026-12-28T00:00:00Z",
                id = id,
                location = "根目录",
                recycledAt = "2026-12-27T00:00:00Z",
                restoreScope = "单项",
                revision = "1",
                source = source,
                title = title,
                type = type,
            )
    }
}
