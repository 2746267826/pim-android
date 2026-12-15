package com.pim.app.files

import com.pim.core.contract.FileItemDto
import com.pim.core.contract.FileProviderDto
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
        val listCalls = mutableListOf<Pair<String?, Int>>()
        var searchResults: List<FileItemDto> = emptyList()
        var lastSearchQuery: String? = null

        override suspend fun providers(): List<FileProviderDto> = providerList

        override suspend fun list(providerId: String?, folderId: String?, page: Int, pageSize: Int): FilesListPage {
            listCalls += providerId to page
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
    }
}
