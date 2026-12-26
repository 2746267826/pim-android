package com.pim.app.files

import com.pim.core.contract.FileItemDto
import com.pim.core.contract.FileProviderDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FilesViewModelTest {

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
    fun `default source loads and folder drill in and back restores parent`() = runTest(dispatcher) {
        val folder = testItem("folder-1", name = "资料", itemType = "folder")
        val child = testItem("child-1", name = "季度.txt")
        val loader = RecordingLoader(
            providerList = listOf(
                testProvider(id = "22222222-2222-4222-8222-222222222222", name = "Google", isDefault = false),
                testProvider(isDefault = true),
            ),
        )
        loader.pages[null to 1] = FilesListPage(listOf(folder), 1, 20, 1, 1)
        loader.pages["folder-1" to 1] =
            FilesListPage(listOf(child), 1, 20, 1, 1, folderId = "folder-1")

        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()

        val initial = viewModel.state.value
        assertEquals("11111111-1111-4111-8111-111111111111", initial.selectedProviderId)
        assertEquals(listOf("folder-1"), initial.currentItems.map { it.id })

        viewModel.openFolder(folder)
        advanceUntilIdle()
        assertEquals(listOf("季度.txt"), viewModel.state.value.currentItems.map { it.name })
        assertEquals(listOf("根目录", "资料"), viewModel.state.value.path.map { it.label })

        viewModel.goBack()
        advanceUntilIdle()
        assertEquals(listOf("folder-1"), viewModel.state.value.currentItems.map { it.id })
        assertEquals(listOf("根目录"), viewModel.state.value.path.map { it.label })
        assertEquals(
            listOf("/" to null, "/资料" to "folder-1", "/" to null),
            loader.listRequestIdentities.map { it.path to it.folderId },
        )
    }

    @Test
    fun `failed source keeps loaded content and retry touches only that source`() = runTest(dispatcher) {
        val good = testItem("good-1", name = "正常.txt")
        val loader = RecordingLoader(
            providerList = listOf(
                testProvider(id = "p-good", name = "好来源", isDefault = true),
                testProvider(id = "p-bad", name = "坏来源", isDefault = false),
            ),
        )
        loader.pages[null to 1] = FilesListPage(listOf(good), 1, 20, 1, 1)
        loader.failures["p-bad"] = FilesFailure(message = "服务不可用", httpStatus = 503)

        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()
        assertEquals(listOf("good-1"), viewModel.state.value.currentItems.map { it.id })

        // Switch to the failing source: its own failure is recorded, good source untouched.
        viewModel.selectSource("p-bad")
        advanceUntilIdle()
        val badState = viewModel.state.value.sources.first { it.provider.id == "p-bad" }
        assertEquals(503, badState.page.failure?.httpStatus)
        assertEquals(
            listOf("good-1"),
            viewModel.state.value.sources.first { it.provider.id == "p-good" }.page.items.map { it.id },
        )

        // Fix the bad source, retry: only p-bad is re-requested.
        loader.failures.remove("p-bad")
        loader.pages[null to 1] = FilesListPage(listOf(good), 1, 20, 1, 1)
        val before = loader.listCalls.toList()
        viewModel.retryFailedSource("p-bad")
        advanceUntilIdle()
        val added = loader.listCalls.drop(before.size)
        assertTrue(added.isNotEmpty())
        assertTrue(added.all { it.first == "p-bad" })
        assertNull(viewModel.state.value.sources.first { it.provider.id == "p-bad" }.page.failure)
    }

    @Test
    fun `failed root refresh keeps last successful content`() = runTest(dispatcher) {
        val folder = testItem("folder-1", name = "资料", itemType = "folder")
        val loader = RecordingLoader(providerList = listOf(testProvider()))
        loader.pages[null to 1] = FilesListPage(listOf(folder), 1, 20, 1, 1)

        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()
        loader.enqueue(null, 1, FilesRequestException(FilesFailure("不可用", httpStatus = 503)))

        viewModel.retry()
        advanceUntilIdle()

        assertEquals(listOf(folder.id), viewModel.state.value.currentItems.map { it.id })
        assertEquals(503, viewModel.state.value.currentFailure?.httpStatus)
        assertEquals(1, viewModel.state.value.currentSource?.page?.failedPage)
    }

    @Test
    fun `failed return to cached directory keeps its last successful content`() = runTest(dispatcher) {
        val folder = testItem("folder-1", name = "资料", itemType = "folder")
        val child = testItem("child-1", name = "季度.txt", path = "/资料/季度.txt")
        val loader = RecordingLoader(providerList = listOf(testProvider()))
        loader.pages[null to 1] = FilesListPage(listOf(folder), 1, 20, 1, 1)
        loader.pages["folder-1" to 1] = FilesListPage(listOf(child), 1, 20, 1, 1, folderId = "folder-1")

        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()
        viewModel.openFolder(folder)
        advanceUntilIdle()
        loader.enqueue(null, 1, FilesRequestException(FilesFailure("不可用", httpStatus = 503)))

        viewModel.goBack()
        advanceUntilIdle()

        assertEquals(listOf(folder.id), viewModel.state.value.currentItems.map { it.id })
        assertEquals(503, viewModel.state.value.currentFailure?.httpStatus)
        assertEquals("/", viewModel.state.value.currentFolderPath)
    }

    @Test
    fun `failed conflict recovery keeps old content until page one succeeds`() = runTest(dispatcher) {
        val folder = testItem("folder-1", name = "资料", itemType = "folder")
        val loader = RecordingLoader(providerList = listOf(testProvider()))
        loader.pages[null to 1] = FilesListPage(listOf(folder), 1, 20, 21, 2)

        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()
        loader.enqueue(null, 2, FilesRequestException(FilesFailure("列表已变化", httpStatus = 409)))
        loader.enqueue(null, 1, FilesRequestException(FilesFailure("不可用", httpStatus = 503)))

        viewModel.loadMore()
        advanceUntilIdle()

        assertEquals(listOf(folder.id), viewModel.state.value.currentItems.map { it.id })
        assertEquals(503, viewModel.state.value.currentFailure?.httpStatus)
        assertEquals(1, viewModel.state.value.currentSource?.page?.failedPage)
        assertEquals(listOf(1, 2, 1), loader.listCalls.map { it.second })
    }

    @Test
    fun `failed continuation retry repeats failed page and merges deduplicated items`() = runTest(dispatcher) {
        val first = testItem("first", name = "第一.txt")
        val duplicate = testItem("first", name = "第一.txt")
        val second = testItem("second", name = "第二.txt")
        val loader = RecordingLoader(providerList = listOf(testProvider()))
        loader.pages[null to 1] = FilesListPage(listOf(first), 1, 2, 2, 2)
        loader.enqueue(null, 2, FilesRequestException(FilesFailure("不可用", httpStatus = 503)))
        loader.enqueue(null, 2, FilesListPage(listOf(duplicate, second), 2, 2, 2, 2))

        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()
        viewModel.loadMore()
        advanceUntilIdle()
        assertEquals(503, viewModel.state.value.currentFailure?.httpStatus)
        assertEquals(2, viewModel.state.value.currentSource?.page?.failedPage)

        viewModel.retryFailedSource()
        advanceUntilIdle()

        assertEquals(listOf("first", "second"), viewModel.state.value.currentItems.map { it.id })
        assertEquals(listOf(1, 2, 2), loader.listCalls.map { it.second })
        assertNull(viewModel.state.value.currentFailure)
    }

    @Test
    fun `search submits query and empty folder state is distinct`() = runTest(dispatcher) {
        val loader = RecordingLoader(providerList = listOf(testProvider()))
        loader.pages[null to 1] = FilesListPage(emptyList(), 1, 20, 0, 0)
        loader.searchResults = listOf(testItem("hit-1", name = "命中.txt"))

        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.isEmptyFolder)

        viewModel.updateQuery("命中")
        viewModel.submitSearch()
        advanceUntilIdle()
        assertEquals(listOf("命中.txt"), viewModel.state.value.currentItems.map { it.name })
        assertEquals("命中", loader.lastSearchQuery)
    }

    @Test
    fun `storage space loads every source without changing browsing and preserves confirmed data after refresh failure`() = runTest(dispatcher) {
        val folder = testItem("folder-1", name = "资料", itemType = "folder")
        val server = testProvider(isDefault = true, provider = "local", name = "内置存储（服务器）")
        val google = testProvider(
            id = "22222222-2222-4222-8222-222222222222",
            name = "account-b",
            isDefault = false,
            provider = "google",
        )
        val expired = testProvider(
            id = "33333333-3333-4333-8333-333333333333",
            name = "旧账号",
            isDefault = false,
        ).copy(status = "expired")
        val loader = RecordingLoader(providerList = listOf(server, google, expired))
        loader.pages[null to 1] = FilesListPage(listOf(folder), 1, 20, 1, 1)
        loader.storageFailures[google.id] = FilesFailure("Google 容量暂时不可用", httpStatus = 503)

        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()
        viewModel.openFolder(folder)
        advanceUntilIdle()
        val previousSnapshot = testStorageSnapshot(providerId = server.id, provider = server.provider)
        loader.storageSnapshots[server.id] = previousSnapshot

        viewModel.openStorageSpace()
        advanceUntilIdle()

        assertEquals(listOf(server.id, server.id, google.id), loader.storageCalls)
        assertEquals(server.id, viewModel.state.value.selectedProviderId)
        assertEquals("/资料", viewModel.state.value.currentFolderPath)
        assertEquals(previousSnapshot, viewModel.state.value.storageByProviderId[server.id]?.snapshot)
        assertNull(viewModel.state.value.storageByProviderId[server.id]?.failure)
        assertNull(viewModel.state.value.storageByProviderId[google.id]?.snapshot)
        assertEquals("Google 容量暂时不可用", viewModel.state.value.storageByProviderId[google.id]?.failure?.message)
        assertEquals("来源授权不可用，暂时无法读取容量", viewModel.state.value.storageByProviderId[expired.id]?.failure?.message)

        loader.storageFailures[server.id] = FilesFailure("服务器容量暂时不可用", httpStatus = 503)
        viewModel.refreshStorage(server.id)
        advanceUntilIdle()

        assertEquals(previousSnapshot, viewModel.state.value.storageByProviderId[server.id]?.snapshot)
        assertEquals("服务器容量暂时不可用", viewModel.state.value.storageByProviderId[server.id]?.failure?.message)
        assertTrue(viewModel.state.value.storageByProviderId[server.id]?.loading == false)
        viewModel.closeStorageSpace()
        assertEquals(false, viewModel.state.value.storageDialogOpen)
    }

    @Test
    fun `storage summary omits a ratio when the capacity is unknown or unverified`() {
        val complete = testStorageSnapshot(usedBytes = 2048L, quotaBytes = 4096L)
        assertEquals(0.5f, storageProgress(complete) ?: -1f, 0.0f)
        assertNull(storageProgress(complete.copy(usedBytes = null)))
        assertNull(storageProgress(complete.copy(quotaBytes = 0L)))
        assertNull(storageProgress(complete.copy(verificationIssue = "旧材料待核对")))
        assertNull(storageProgress(complete.copy(state = "stale")))
        assertEquals("未知", storageBytes(null))
        assertEquals("不限额", storageQuota(complete.copy(quotaBytes = null)))
        assertEquals("未知", storageQuota(complete.copy(provider = "google", quotaBytes = null)))
        assertEquals("SharePoint 文档库", storageScopeLabel("onedrive-drive-documentLibrary"))
    }

    @Test
    fun `storage error state preserves the previous confirmed snapshot`() = runTest(dispatcher) {
        val server = testProvider(isDefault = true, provider = "local", name = "内置存储（服务器）")
        val loader = RecordingLoader(providerList = listOf(server))
        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()
        val previous = viewModel.state.value.storageByProviderId[server.id]?.snapshot
            ?: error("初次容量读取应已返回快照")

        loader.storageSnapshots[server.id] = previous.copy(
            state = "error",
            verificationIssue = "旧笔记材料暂时无法核对",
        )
        viewModel.refreshStorage(server.id)
        advanceUntilIdle()

        assertEquals(previous, viewModel.state.value.storageByProviderId[server.id]?.snapshot)
        assertEquals(
            "旧笔记材料暂时无法核对",
            viewModel.state.value.storageByProviderId[server.id]?.failure?.message,
        )
    }

    @Test
    fun `session identity change clears previous account storage before the next read`() = runTest(dispatcher) {
        val server = testProvider(isDefault = true, provider = "local", name = "内置存储（服务器）")
        val loader = RecordingLoader(providerList = listOf(server))
        val sessionGeneration = MutableStateFlow(0L)
        val viewModel = FilesViewModel(FilesRepository.withLoader(loader, sessionGeneration))
        advanceUntilIdle()
        assertNotNull(viewModel.state.value.storageByProviderId[server.id]?.snapshot)

        loader.storageFailures[server.id] = FilesFailure("新账号容量暂时不可用", httpStatus = 503)
        sessionGeneration.value = 1L
        advanceUntilIdle()

        assertNull(viewModel.state.value.storageByProviderId[server.id]?.snapshot)
        assertEquals(
            "新账号容量暂时不可用",
            viewModel.state.value.storageByProviderId[server.id]?.failure?.message,
        )
    }

    @Test
    fun `unreadable item detail failure stays isolated from list`() = runTest(dispatcher) {
        val good = testItem("good-1", name = "正常.txt")
        val bad = testItem("bad-1", name = "损坏.txt", indexStatus = "failed")
        val loader = RecordingLoader(providerList = listOf(testProvider()))
        loader.pages[null to 1] = FilesListPage(listOf(good, bad), 1, 20, 2, 1)
        loader.itemFailures["bad-1"] = FilesFailure(message = "无权访问该文件或来源", httpStatus = 403)

        val viewModel = FilesViewModel(loader)
        advanceUntilIdle()
        viewModel.openItem("bad-1")
        advanceUntilIdle()

        assertNotNull(viewModel.state.value.detailFailure)
        assertEquals(403, viewModel.state.value.detailFailure?.httpStatus)
        assertEquals(listOf("good-1", "bad-1"), viewModel.state.value.currentItems.map { it.id })
        assertNull(viewModel.state.value.currentFailure)
    }

    private class RecordingLoader(
        private val providerList: List<FileProviderDto>,
    ) : FilesLoader {
        val pages = mutableMapOf<Pair<String?, Int>, FilesListPage>()
        val failures = mutableMapOf<String, FilesFailure>()
        val itemFailures = mutableMapOf<String, FilesFailure>()
        val storageSnapshots = mutableMapOf<String, com.pim.core.contract.StorageSnapshotDto>()
        val storageFailures = mutableMapOf<String, FilesFailure>()
        val storageCalls = mutableListOf<String>()
        val listCalls = mutableListOf<Pair<String?, Int>>()
        val listRequestIdentities = mutableListOf<ListRequestIdentity>()
        private val plannedResponses = mutableMapOf<Pair<String?, Int>, MutableList<Any>>()
        var searchResults: List<FileItemDto> = emptyList()
        var lastSearchQuery: String? = null

        fun enqueue(folderId: String?, page: Int, response: Any) {
            plannedResponses.getOrPut(folderId to page) { mutableListOf() }.add(response)
        }

        override suspend fun providers(): List<FileProviderDto> = providerList

        override suspend fun storageSnapshot(providerId: String): com.pim.core.contract.StorageSnapshotDto {
            storageCalls += providerId
            storageFailures[providerId]?.let { throw FilesRequestException(it) }
            val provider = providerList.first { it.id == providerId }
            return storageSnapshots[providerId] ?: testStorageSnapshot(
                providerId = providerId,
                provider = provider.provider,
            )
        }

        override suspend fun list(
            providerId: String?, path: String, folderId: String?, page: Int, pageSize: Int,
        ): FilesListPage {
            listCalls += providerId to page
            listRequestIdentities += ListRequestIdentity(path, folderId)
            val planned = plannedResponses[folderId to page]?.takeIf { it.isNotEmpty() }?.removeAt(0)
            if (planned is FilesRequestException) throw planned
            if (planned is FilesListPage) return planned
            failures[providerId]?.let { throw FilesRequestException(it) }
            // Folder-scoped pages are keyed by folderId in [pages] via folderId to page when present.
            pages[folderId to page]?.let { return it }
            return pages[null to page] ?: FilesListPage(emptyList(), page, pageSize, 0, 0, folderId = folderId)
        }

        override suspend fun search(query: String, providerId: String?, page: Int, pageSize: Int): List<FileItemDto> {
            lastSearchQuery = query
            return searchResults
        }

        override suspend fun item(id: String): FileItemDto {
            itemFailures[id]?.let { throw FilesRequestException(it) }
            return testItem(id)
        }

        override suspend fun downloadUrl(id: String): String = "https://example.test/$id"
        override suspend fun text(id: String): Pair<String, Boolean> = "内容-$id" to false

        data class ListRequestIdentity(val path: String, val folderId: String?)
    }
}
