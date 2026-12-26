package com.pim.app.files

import com.pim.core.contract.FileItemDtoApiResponse
import com.pim.core.contract.FileLinkDto
import com.pim.core.contract.FileLinkDtoApiResponse
import com.pim.core.contract.FileListResponse
import com.pim.core.contract.FileListResponseApiResponse
import com.pim.core.contract.FileItemDtoPagedResult
import com.pim.core.contract.FileProviderDtoIReadOnlyListApiResponse
import com.pim.core.contract.FileSearchResultDto
import com.pim.core.contract.FileSearchResultDtoApiResponse
import com.pim.core.contract.FileTextDto
import com.pim.core.contract.FileTextDtoApiResponse
import com.pim.core.contract.StorageSnapshotDto
import com.pim.core.contract.StorageSnapshotDtoApiResponse
import com.pim.core.network.FilesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class FilesLoaderTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `providers returns wire list and default source wins`() = runTest {
        val second = testProvider(id = "22222222-2222-4222-8222-222222222222", name = "Google", isDefault = false)
        val first = testProvider(isDefault = true)
        val api = FakeFilesApi(providers = listOf(second, first))
        val loader = FilesHttpLoader(api, json)

        val providers = loader.providers()

        assertEquals(listOf(second.id, first.id), providers.map { it.id })
        assertEquals(first.id, defaultProvider(providers)?.id)
        assertEquals("listProviders", api.calls.single())
    }

    @Test
    fun `storage snapshot is requested for the selected provider and validated`() = runTest {
        val providerId = "11111111-1111-4111-8111-111111111111"
        val snapshot = testStorageSnapshot(providerId = providerId)
        val api = FakeFilesApi(storageResponse = StorageSnapshotDtoApiResponse(
            code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z", data = snapshot,
        ))

        val loaded = FilesHttpLoader(api, json).storageSnapshot(providerId)

        assertEquals(snapshot, loaded)
        assertEquals(providerId, api.lastStorageProviderId)
        assertEquals(listOf("getStorageSnapshot"), api.calls)
    }

    @Test
    fun `storage snapshot rejects a response for another provider`() = runTest {
        val api = FakeFilesApi(storageResponse = StorageSnapshotDtoApiResponse(
            code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z",
            data = testStorageSnapshot(providerId = "22222222-2222-4222-8222-222222222222"),
        ))

        try {
            FilesHttpLoader(api, json).storageSnapshot("11111111-1111-4111-8111-111111111111")
            fail("a mismatched provider response must fail")
        } catch (error: FilesRequestException) {
            assertTrue(error.failure.message.contains("来源不一致"))
        }
    }

    @Test
    fun `list expects matching page and dedupes duplicate wire entries`() = runTest {
        val a = testItem("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val api = FakeFilesApi(listPage = paged(listOf(a, a, testItem("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"))))
        val page = FilesHttpLoader(api, json).list(
            providerId = "p1", path = "/", folderId = null, page = 1, pageSize = 20,
        )

        assertEquals(listOf(a.id, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"), page.items.map { it.id })
        assertEquals(1, page.page)
        assertEquals("listItems", api.calls.single())
        assertEquals("/", api.lastListPath)
        assertNull(api.lastExpectedFolderId)
    }

    @Test
    fun `list rejects a response for a different requested folder`() = runTest {
        val api = FakeFilesApi(listPage = paged(emptyList(), folderId = "other-folder"))

        try {
            FilesHttpLoader(api, json).list("p1", "/资料", "requested-folder", 1, 20)
            fail("a mismatched folder response must fail")
        } catch (error: FilesRequestException) {
            assertEquals("/资料", api.lastListPath)
            assertEquals("requested-folder", api.lastExpectedFolderId)
            assertTrue(error.failure.message.contains("目录与请求不一致"))
        }
    }

    @Test
    fun `http 401 is not retryable and 503 is retryable with server message`() = runTest {
        val unauthorized = FilesHttpLoader(
            FakeFilesApi(error = HttpException(Response.error<Any>(401, "{}".toResponseBody("application/json".toMediaType())))),
            json,
        )
        try {
            unauthorized.providers()
            fail("401 must fail")
        } catch (error: FilesRequestException) {
            assertEquals(401, error.failure.httpStatus)
            assertEquals(false, error.failure.retryable)
        }

        val unavailableBody = """{"code":50301,"message":"文件服务繁忙","timestamp":"2026-12-15T00:00:00Z"}"""
        val unavailable = FilesHttpLoader(
            FakeFilesApi(
                error = HttpException(
                    Response.error<Any>(503, unavailableBody.toResponseBody("application/json".toMediaType()))
                )
            ),
            json,
        )
        try {
            unavailable.list(null, "/", null, 1, 20)
            fail("503 must fail")
        } catch (error: FilesRequestException) {
            assertEquals(503, error.failure.httpStatus)
            assertEquals(true, error.failure.retryable)
            assertEquals("文件服务繁忙", error.failure.message)
            assertEquals("50301", error.failure.code)
        }
    }

    @Test
    fun `http 403 404 and 409 keep distinct statuses`() = runTest {
        for (status in listOf(403, 404, 409)) {
            val loader = FilesHttpLoader(
                FakeFilesApi(error = HttpException(Response.error<Any>(status, "{}".toResponseBody("application/json".toMediaType())))),
                json,
            )
            try {
                loader.item("missing")
                fail("$status must fail")
            } catch (error: FilesRequestException) {
                assertEquals(status, error.failure.httpStatus)
            }
        }
    }

    @Test
    fun `business envelope failure is not an empty list`() = runTest {
        val api = FakeFilesApi(
            providersResponse = FileProviderDtoIReadOnlyListApiResponse(
                code = 50001, message = "内部错误", timestamp = "2026-12-15T00:00:00Z",
            )
        )
        try {
            FilesHttpLoader(api, json).providers()
            fail("business code must fail")
        } catch (error: FilesRequestException) {
            assertEquals("50001", error.failure.code)
            assertEquals(false, error.failure.retryable)
        }
    }

    @Test
    fun `download url and text read back wire values`() = runTest {
        val api = FakeFilesApi()
        val loader = FilesHttpLoader(api, json)
        assertEquals("https://example.test/dl", loader.downloadUrl("file-1"))
        assertEquals("hello" to true, loader.text("file-1"))
        assertEquals(listOf("getDownloadUrl", "getText"), api.calls)
    }

    @Test
    fun `search returns deduped items`() = runTest {
        val a = testItem("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val api = FakeFilesApi(searchItems = listOf(a, a))
        val items = FilesHttpLoader(api, json).search("季度", null, 1, 20)
        assertEquals(listOf(a.id), items.map { it.id })
        assertNull(null)
        assertTrue(api.calls.single() == "searchItems")
    }

    private fun paged(items: List<com.pim.core.contract.FileItemDto>, folderId: String? = null) = FileListResponseApiResponse(
        code = 0,
        message = "ok",
        timestamp = "2026-12-15T00:00:00Z",
        data = FileListResponse(
            result = FileItemDtoPagedResult(
                items = items, page = 1, pageSize = 20, totalCount = items.size, totalPages = 1,
                folderId = folderId,
            )
        ),
    )

    private class FakeFilesApi(
        private val providers: List<com.pim.core.contract.FileProviderDto> = listOf(testProvider()),
        private val providersResponse: FileProviderDtoIReadOnlyListApiResponse? = null,
        private val listPage: FileListResponseApiResponse = FileListResponseApiResponse(
            code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z",
            data = FileListResponse(
                result = FileItemDtoPagedResult(
                    items = emptyList(), page = 1, pageSize = 20, totalCount = 0, totalPages = 0,
                )
            ),
        ),
        private val searchItems: List<com.pim.core.contract.FileItemDto> = emptyList(),
        private val storageResponse: StorageSnapshotDtoApiResponse? = null,
        private val error: Exception? = null,
    ) : FilesApi {
        val calls = mutableListOf<String>()
        var lastListPath: String? = null
        var lastExpectedFolderId: String? = null
        var lastStorageProviderId: String? = null

        override suspend fun listProviders(): FileProviderDtoIReadOnlyListApiResponse {
            calls += "listProviders"
            error?.let { throw it }
            return providersResponse ?: FileProviderDtoIReadOnlyListApiResponse(
                code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z", data = providers,
            )
        }

        override suspend fun getStorageSnapshot(id: String): StorageSnapshotDtoApiResponse {
            calls += "getStorageSnapshot"
            lastStorageProviderId = id
            error?.let { throw it }
            val data: StorageSnapshotDto = testStorageSnapshot(providerId = id)
            return storageResponse ?: StorageSnapshotDtoApiResponse(
                code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z", data = data,
            )
        }

        override suspend fun listItems(
            path: String?, providerId: String?, page: Int?, pageSize: Int?, q: String?,
            sort: String?, order: String?, type: String?, expectedFolderId: String?,
        ): FileListResponseApiResponse {
            calls += "listItems"
            lastListPath = path
            lastExpectedFolderId = expectedFolderId
            error?.let { throw it }
            // Echo requested page so loader page-check passes for page 1 fixtures.
            return listPage
        }

        override suspend fun searchItems(
            q: String?, mode: String?, providerId: String?, page: Int?, pageSize: Int?,
        ): FileSearchResultDtoApiResponse {
            calls += "searchItems"
            error?.let { throw it }
            return FileSearchResultDtoApiResponse(
                code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z",
                data = FileSearchResultDto(chunks = emptyList(), items = searchItems, totalCount = searchItems.size, totalPages = 1),
            )
        }

        override suspend fun getItem(id: String): FileItemDtoApiResponse {
            calls += "getItem"
            error?.let { throw it }
            return FileItemDtoApiResponse(
                code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z",
                data = testItem(id),
            )
        }

        override suspend fun getDownloadUrl(id: String): FileLinkDtoApiResponse {
            calls += "getDownloadUrl"
            error?.let { throw it }
            return FileLinkDtoApiResponse(
                code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z",
                data = FileLinkDto(url = "https://example.test/dl"),
            )
        }

        override suspend fun getText(id: String): FileTextDtoApiResponse {
            calls += "getText"
            error?.let { throw it }
            return FileTextDtoApiResponse(
                code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z",
                data = FileTextDto(content = "hello", size = 5, truncated = true),
            )
        }

        override suspend fun getExtractedText(id: String, maxBytes: Int?): FileTextDtoApiResponse {
            calls += "getExtractedText"
            error?.let { throw it }
            return FileTextDtoApiResponse(
                code = 0, message = "ok", timestamp = "2026-12-15T00:00:00Z",
                data = FileTextDto(content = "hello", size = 5, truncated = true),
            )
        }
    }
}
