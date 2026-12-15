package com.pim.app.files

import com.pim.core.contract.FileItemDto
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesPagerTest {

    @Test
    fun `first page replaces and continuation appends deduped`() = runTest {
        val a = testItem("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val b = testItem("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        val c = testItem("cccccccc-cccc-4ccc-8ccc-cccccccccccc")
        val loader = FakeLoader(
            pages = mapOf(
                1 to FilesListPage(listOf(a, b), page = 1, pageSize = 2, totalCount = 3, totalPages = 2),
                2 to FilesListPage(listOf(b, c), page = 2, pageSize = 2, totalCount = 3, totalPages = 2),
            )
        )
        val pager = FilesPager(loader, pageSize = 2)

        val first = pager.load("p1", "/", null, 1, FilesPageState(providerId = "p1"))
        assertEquals(listOf(a.id, b.id), first.items.map { it.id })
        assertTrue(first.canLoadMore)

        val second = pager.load("p1", "/", null, 2, first)
        assertEquals(listOf(a.id, b.id, c.id), second.items.map { it.id })
        assertFalse(second.canLoadMore)
        assertEquals(listOf(1, 2), loader.requestedPages)
    }

    @Test
    fun `failed continuation keeps loaded items and exposes failure`() = runTest {
        val a = testItem("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val loader = FakeLoader(failure = FilesFailure(message = "服务不可用", httpStatus = 503))
        val pager = FilesPager(loader, pageSize = 2)
        val current = FilesPageState(
            providerId = "p1", items = listOf(a), page = 1, pageSize = 2, totalCount = 5, totalPages = 3,
        )

        val result = pager.load("p1", "/", null, 2, current)

        assertEquals(listOf(a.id), result.items.map { it.id })
        assertEquals(503, result.failure?.httpStatus)
        assertEquals(2, result.failedPage)
        assertFalse(result.loading)
        assertFalse(result.loadingMore)
    }

    @Test
    fun `conflict on continuation resets to first page`() = runTest {
        val a = testItem("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val fresh = testItem("dddddddd-dddd-4ddd-8ddd-dddddddddddd")
        val loader = SwitchLoader(
            firstPage = FilesListPage(listOf(fresh), page = 1, pageSize = 2, totalCount = 1, totalPages = 1),
            conflictPage = 2,
        )
        val pager = FilesPager(loader, pageSize = 2)
        val current = FilesPageState(
            providerId = "p1", items = listOf(a), page = 1, pageSize = 2, totalCount = 9, totalPages = 5,
        )

        val result = pager.load("p1", "/", null, 2, current)

        assertEquals(listOf(fresh.id), result.items.map { it.id })
        assertEquals(1, result.page)
        assertNull(result.failure)
        assertEquals(listOf(2, 1), loader.requestedPages)
    }

    @Test
    fun `empty first page is an empty folder`() = runTest {
        val loader = FakeLoader(
            pages = mapOf(1 to FilesListPage(emptyList(), page = 1, pageSize = 20, totalCount = 0, totalPages = 0))
        )
        val result = FilesPager(loader).load(
            "p1", "/資料", "folder-1", 1, FilesPageState(providerId = "p1"),
        )
        assertTrue(result.isEmptyFolder)
        assertEquals("folder-1", result.folderId)
    }

    @Test
    fun `folder detection and inbox root constants`() {
        assertTrue(testItem("a", itemType = "folder").isFolder())
        assertTrue(testItem("b", itemType = "Directory").isFolder())
        assertFalse(testItem("c", itemType = "file").isFolder())
        assertEquals("inbox", FilesFolderIds.INBOX)
        assertEquals("root", FilesFolderIds.ROOT)
    }

    private class FakeLoader(
        private val pages: Map<Int, FilesListPage> = emptyMap(),
        private val failure: FilesFailure? = null,
    ) : FilesLoader {
        val requestedPages = mutableListOf<Int>()

        override suspend fun providers(): List<com.pim.core.contract.FileProviderDto> = listOf(testProvider())

        override suspend fun list(
            providerId: String?, path: String, folderId: String?, page: Int, pageSize: Int,
        ): FilesListPage {
            requestedPages += page
            failure?.let { throw FilesRequestException(it) }
            return checkNotNull(pages[page])
        }

        override suspend fun search(query: String, providerId: String?, page: Int, pageSize: Int): List<FileItemDto> = emptyList()
        override suspend fun item(id: String): FileItemDto = testItem(id)
        override suspend fun downloadUrl(id: String): String = "https://example.test/$id"
        override suspend fun text(id: String): Pair<String, Boolean> = "text-$id" to false
    }

    private class SwitchLoader(
        private val firstPage: FilesListPage,
        private val conflictPage: Int,
    ) : FilesLoader {
        val requestedPages = mutableListOf<Int>()

        override suspend fun providers() = listOf(testProvider())

        override suspend fun list(
            providerId: String?, path: String, folderId: String?, page: Int, pageSize: Int,
        ): FilesListPage {
            requestedPages += page
            if (page == conflictPage) {
                throw FilesRequestException(FilesFailure(message = "已变化", httpStatus = 409))
            }
            return firstPage
        }

        override suspend fun search(query: String, providerId: String?, page: Int, pageSize: Int): List<FileItemDto> = emptyList()
        override suspend fun item(id: String): FileItemDto = testItem(id)
        override suspend fun downloadUrl(id: String): String = "https://example.test/$id"
        override suspend fun text(id: String): Pair<String, Boolean> = "text-$id" to false
    }
}
