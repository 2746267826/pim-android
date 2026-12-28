package com.pim.app.recycle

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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val RECYCLE_BIN_TEST_TIMESTAMP = "2026-12-28T00:00:00Z"

@OptIn(ExperimentalCoroutinesApi::class)
class RecycleBinViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun restoreKeepsServerConflictAndSourcePendingReceipts() = runTest(dispatcher) {
        val items = listOf(
            item("notes", "note-1", "会议记录", "note", "本地"),
            item("files", "file-1", "项目资料", "file", "网盘"),
            item("tasks", "task-1", "跟进事项", "task", "本地"),
        )
        val dataSource = FakeRecycleBinDataSource(items).apply {
            restoreResponse = UnifiedRecycleBinRestoreResponseApiResponse(
                code = 0,
                data = UnifiedRecycleBinRestoreResponse(
                    results = listOf(
                        restoreResult("notes", "note-1", "note", "restored", "已恢复", "笔记根目录"),
                        restoreResult("files", "file-1", "file", "conflict", "目标文件已变化"),
                        restoreResult("tasks", "task-1", "task", "source_pending", "来源项目尚未完成"),
                    ),
                ),
                message = "部分恢复完成",
                timestamp = RECYCLE_BIN_TEST_TIMESTAMP,
            )
        }
        val viewModel = RecycleBinViewModel(dataSource)
        advanceUntilIdle()
        viewModel.state.value.allItems.forEach(viewModel::toggleSelection)

        viewModel.requestAction(RecycleBinAction.Restore)
        viewModel.confirmAction()
        advanceUntilIdle()

        val restoreItems = dataSource.restoreRequest?.items.orEmpty()
        assertEquals(listOf("notes", "files", "tasks"), restoreItems.map { it.domain })
        assertEquals(listOf("note", "file", "task"), restoreItems.map { it.type })
        assertEquals(listOf("note-1", "file-1", "task-1"), restoreItems.map { it.id })
        assertEquals(
            listOf(RECYCLE_BIN_TEST_TIMESTAMP, RECYCLE_BIN_TEST_TIMESTAMP, RECYCLE_BIN_TEST_TIMESTAMP),
            restoreItems.map { it.expectedDeletedAt },
        )
        assertEquals(listOf("1", "1", "1"), restoreItems.map { it.expectedRevision })
        assertTrue(restoreItems.all { !it.requestId.isNullOrBlank() })

        val state = viewModel.state.value
        assertEquals(setOf("files|file-1|file", "tasks|task-1|task"), state.allItems.map { it.key }.toSet())
        assertEquals(setOf("files|file-1|file", "tasks|task-1|task"), state.selectedKeys)
        assertEquals(3, state.receipts.size)

        val restored = state.receipts.single { it.key == "notes|note-1|note" }
        assertEquals("restored", restored.status)
        assertEquals("已恢复", restored.message)
        assertEquals("本地", restored.source)
        assertEquals("笔记根目录", restored.restoreScope)

        val conflict = state.receipts.single { it.key == "files|file-1|file" }
        assertEquals("conflict", conflict.status)
        assertEquals("目标文件已变化", conflict.message)
        assertEquals("网盘", conflict.source)

        val pending = state.receipts.single { it.key == "tasks|task-1|task" }
        assertEquals("source_pending", pending.status)
        assertEquals("来源项目尚未完成", pending.message)
        assertEquals("本地", pending.source)
    }

    @Test
    fun purgeKeepsSourcePendingAndBlockedItemsWithTheirReceipts() = runTest(dispatcher) {
        val items = listOf(
            item("files", "file-1", "项目资料", "file", "本地"),
            item("files", "file-2", "共享目录", "file", "网盘"),
            item("calendar", "event-1", "团队会议", "calendar", "本地", deletedAt = null),
        )
        val dataSource = FakeRecycleBinDataSource(items).apply {
            purgeResponse = RecycleBinBatchReceiptDtoApiResponse(
                code = 0,
                data = RecycleBinBatchReceiptDto(
                    action = "purge",
                    failed = 1,
                    items = listOf(
                        purgeResult("files", "file-1", 0, "purged", "已永久清理", "本地"),
                        purgeResult("files", "file-2", 1, "source_pending", "来源网盘尚未确认清理", "来源网盘"),
                    ),
                    receiptId = "receipt-1",
                    sourcePending = 1,
                    succeeded = 1,
                ),
                message = "部分清理完成",
                timestamp = RECYCLE_BIN_TEST_TIMESTAMP,
            )
        }
        val viewModel = RecycleBinViewModel(dataSource)
        advanceUntilIdle()
        viewModel.state.value.allItems.forEach(viewModel::toggleSelection)

        viewModel.requestAction(RecycleBinAction.Purge)
        viewModel.confirmAction()
        advanceUntilIdle()

        assertEquals(
            setOf("files|file-2|file", "calendar|event-1|calendar"),
            viewModel.state.value.allItems.map { it.key }.toSet(),
        )
        assertEquals(
            listOf("file-1", "file-2"),
            dataSource.purgeRequest?.items?.map { it.id },
        )
        assertEquals(listOf("files", "files"), dataSource.purgeRequest?.items?.map { it.domain })
        assertEquals(
            listOf(RECYCLE_BIN_TEST_TIMESTAMP, RECYCLE_BIN_TEST_TIMESTAMP),
            dataSource.purgeRequest?.items?.map { it.expectedDeletedAt },
        )
        assertFalse(dataSource.purgeRequest?.operationId.isNullOrBlank())
        assertEquals(3, viewModel.state.value.receipts.size)

        val sourcePending = viewModel.state.value.receipts.single { it.key == "files|file-2|file" }
        assertEquals("source_pending", sourcePending.status)
        assertEquals("来源网盘尚未确认清理", sourcePending.message)
        assertEquals("来源网盘", sourcePending.source)

        val blocked = viewModel.state.value.receipts.single { it.key == "calendar|event-1|calendar" }
        assertEquals("blocked", blocked.status)
        assertEquals("缺少服务器删除时间，未提交永久清理", blocked.message)
        assertEquals("本地", blocked.source)
    }

    @Test
    fun missingReceiptRetainsTheServerEnvelopeMessage() = runTest(dispatcher) {
        val items = listOf(item("notes", "note-1", "会议记录", "note", "本地"))
        val dataSource = FakeRecycleBinDataSource(items).apply {
            restoreResponse = UnifiedRecycleBinRestoreResponseApiResponse(
                code = 0,
                data = UnifiedRecycleBinRestoreResponse(results = emptyList()),
                message = "服务器部分处理",
                timestamp = RECYCLE_BIN_TEST_TIMESTAMP,
            )
        }
        val viewModel = RecycleBinViewModel(dataSource)
        advanceUntilIdle()
        viewModel.toggleSelection(viewModel.state.value.allItems.single())

        viewModel.requestAction(RecycleBinAction.Restore)
        viewModel.confirmAction()
        advanceUntilIdle()

        val receipt = viewModel.state.value.receipts.single()
        assertEquals("missing_receipt", receipt.status)
        assertEquals("服务器没有返回该项目的领域回执：服务器部分处理", receipt.message)
        assertEquals(setOf("notes|note-1|note"), viewModel.state.value.selectedKeys)
        assertNull(viewModel.state.value.busyAction)
    }

    @Test
    fun purgeMissingReceiptRetainsTheItemAndServerEnvelopeMessage() = runTest(dispatcher) {
        val items = listOf(item("files", "file-1", "项目资料", "file", "网盘"))
        val dataSource = FakeRecycleBinDataSource(items).apply {
            purgeResponse = RecycleBinBatchReceiptDtoApiResponse(
                code = 0,
                data = RecycleBinBatchReceiptDto(
                    action = "purge",
                    failed = 1,
                    items = emptyList(),
                    receiptId = "receipt-missing-item",
                    sourcePending = 0,
                    succeeded = 0,
                ),
                message = "清理结果等待来源确认",
                timestamp = RECYCLE_BIN_TEST_TIMESTAMP,
            )
        }
        val viewModel = RecycleBinViewModel(dataSource)
        advanceUntilIdle()
        viewModel.toggleSelection(viewModel.state.value.allItems.single())

        viewModel.requestAction(RecycleBinAction.Purge)
        viewModel.confirmAction()
        advanceUntilIdle()

        val state = viewModel.state.value
        val receipt = state.receipts.single()
        assertEquals("missing_receipt", receipt.status)
        assertEquals("服务器没有返回该项目的领域回执：清理结果等待来源确认", receipt.message)
        assertEquals("网盘", receipt.source)
        assertEquals(setOf("files|file-1|file"), state.allItems.map { it.key }.toSet())
        assertEquals(setOf("files|file-1|file"), state.selectedKeys)
        assertNull(state.busyAction)
    }

    @Test
    fun listAndSelectionChangesAreIgnoredWhileActionReceiptIsPending() = runTest(dispatcher) {
        val items = listOf(
            item("notes", "note-1", "会议记录", "note", "本地"),
            item("files", "file-1", "项目资料", "file", "网盘"),
        )
        val gate = CompletableDeferred<Unit>()
        val dataSource = FakeRecycleBinDataSource(items).apply {
            totalCount = 201
            restoreGate = gate
            restoreResponse = UnifiedRecycleBinRestoreResponseApiResponse(
                code = 0,
                data = UnifiedRecycleBinRestoreResponse(
                    results = listOf(restoreResult("notes", "note-1", "note", "restored", "已恢复")),
                ),
                message = "已恢复",
                timestamp = RECYCLE_BIN_TEST_TIMESTAMP,
            )
        }
        val viewModel = RecycleBinViewModel(dataSource)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.canLoadMore)
        val selected = viewModel.state.value.allItems.first { it.item.id == "note-1" }
        val other = viewModel.state.value.allItems.first { it.item.id == "file-1" }
        viewModel.toggleSelection(selected)
        viewModel.requestAction(RecycleBinAction.Restore)
        viewModel.confirmAction()
        runCurrent()

        assertEquals(RecycleBinAction.Restore, viewModel.state.value.busyAction)
        assertFalse(viewModel.state.value.canLoadMore)
        viewModel.refresh()
        viewModel.loadMore()
        viewModel.toggleSelection(other)
        viewModel.clearSelection()
        viewModel.updateQuery("新搜索")
        viewModel.submitSearch()
        viewModel.requestAction(RecycleBinAction.Purge)

        val pending = viewModel.state.value
        assertEquals(setOf(selected.key), pending.selectedKeys)
        assertEquals("", pending.query)
        assertEquals("", pending.appliedQuery)
        assertEquals(1, dataSource.listCallCount)
        assertEquals(2, pending.allItems.size)
        assertFalse(pending.canLoadMore)
        assertNull(pending.pendingAction)

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(setOf(other.key), viewModel.state.value.allItems.map { it.key }.toSet())
        assertTrue(viewModel.state.value.selectedKeys.isEmpty())
        assertNull(viewModel.state.value.busyAction)
        assertEquals(1, dataSource.listCallCount)
    }

    @Test
    fun actionCannotStartUntilAnInFlightPageLoadCompletes() = runTest(dispatcher) {
        val items = listOf(
            item("notes", "note-1", "会议记录", "note", "本地"),
            item("files", "file-1", "项目资料", "file", "网盘"),
        )
        val gate = CompletableDeferred<Unit>()
        val dataSource = FakeRecycleBinDataSource(items).apply {
            totalCount = 201
        }
        val viewModel = RecycleBinViewModel(dataSource)
        advanceUntilIdle()
        val selected = viewModel.state.value.allItems.first { it.item.id == "note-1" }
        viewModel.toggleSelection(selected)
        dataSource.blockedListPage = 2
        dataSource.listGate = gate

        viewModel.loadMore()
        runCurrent()
        viewModel.requestAction(RecycleBinAction.Restore)
        viewModel.confirmAction()

        assertTrue(viewModel.state.value.loadingMore)
        assertFalse(viewModel.state.value.canInteractWithItems)
        assertNull(viewModel.state.value.pendingAction)
        assertNull(viewModel.state.value.busyAction)
        assertNull(dataSource.restoreRequest)

        gate.complete(Unit)
        advanceUntilIdle()

        assertFalse(viewModel.state.value.loadingMore)
        assertEquals(setOf(selected.key), viewModel.state.value.selectedKeys)
        viewModel.requestAction(RecycleBinAction.Restore)
        viewModel.confirmAction()
        advanceUntilIdle()
        assertTrue(dataSource.restoreRequest != null)
    }

    private class FakeRecycleBinDataSource(
        private val items: List<UnifiedRecycleBinItemDto>,
    ) : RecycleBinDataSource {
        var restoreResponse = UnifiedRecycleBinRestoreResponseApiResponse(
            code = 0,
            data = UnifiedRecycleBinRestoreResponse(results = emptyList()),
            message = "未设置恢复回执",
            timestamp = RECYCLE_BIN_TEST_TIMESTAMP,
        )
        var purgeResponse = RecycleBinBatchReceiptDtoApiResponse(
            code = 0,
            data = null,
            message = "未设置清理回执",
            timestamp = RECYCLE_BIN_TEST_TIMESTAMP,
        )
        var restoreGate: CompletableDeferred<Unit>? = null
        var restoreRequest: UnifiedRecycleBinRestoreRequest? = null
            private set
        var purgeRequest: RecycleBinPurgeRequest? = null
            private set
        var listCallCount = 0
            private set
        var blockedListPage: Int? = null
        var listGate: CompletableDeferred<Unit>? = null
        var totalCount = items.size

        override suspend fun list(
            search: String?,
            page: Int,
            pageSize: Int,
        ): UnifiedRecycleBinPageDtoApiResponse {
            listCallCount += 1
            if (page == blockedListPage) listGate?.await()
            return UnifiedRecycleBinPageDtoApiResponse(
                code = 0,
                data = UnifiedRecycleBinPageDto(items = items, page = page, pageSize = pageSize, totalCount = totalCount),
                message = "OK",
                timestamp = RECYCLE_BIN_TEST_TIMESTAMP,
            )
        }

        override suspend fun restore(request: UnifiedRecycleBinRestoreRequest): UnifiedRecycleBinRestoreResponseApiResponse {
            restoreRequest = request
            restoreGate?.await()
            return restoreResponse
        }

        override suspend fun purge(request: RecycleBinPurgeRequest): RecycleBinBatchReceiptDtoApiResponse {
            purgeRequest = request
            return purgeResponse
        }
    }

    private companion object {
        fun item(
            domain: String,
            id: String,
            title: String,
            type: String,
            source: String,
            deletedAt: String? = RECYCLE_BIN_TEST_TIMESTAMP,
        ) = UnifiedRecycleBinItemDto(
            affectedCount = 1,
            domain = domain,
            expectedDeletedAt = deletedAt,
            id = id,
            location = null,
            recycledAt = RECYCLE_BIN_TEST_TIMESTAMP,
            restoreScope = "单项",
            revision = "1",
            source = source,
            title = title,
            type = type,
        )

        fun restoreResult(
            domain: String,
            id: String,
            type: String,
            status: String,
            message: String,
            restoreScope: String? = null,
        ) = UnifiedRecycleBinRestoreResultDto(
            domain = domain,
            id = id,
            message = message,
            restoreScope = restoreScope,
            status = status,
            type = type,
        )

        fun purgeResult(
            domain: String,
            id: String,
            index: Int,
            status: String,
            message: String,
            source: String,
        ) = RecycleBinItemResultDto(
            action = "purge",
            domain = domain,
            id = id,
            index = index,
            message = message,
            source = source,
            status = status,
            title = "服务器项目 $id",
        )
    }
}
