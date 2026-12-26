package com.pim.app.files

import com.pim.core.network.FilesApi
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit

/**
 * Real Retrofit proxy against a loopback MockWebServer: proves the declared
 * paths and query parameters reach the wire exactly as the contract states.
 */
class FilesRetrofitRequestTest {
    private lateinit var server: MockWebServer
    private lateinit var api: FilesApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val json = Json { ignoreUnknownKeys = true }
        api = Retrofit.Builder()
            .baseUrl(server.url("/api/v1/"))
            .addConverterFactory(filesJsonConverterFactory(json))
            .build()
            .create(FilesApi::class.java)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `providers hits files providers with no query`() = runBlocking {
        server.enqueue(json(200, """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":[]}"""))
        api.listProviders()
        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("GET", request.method)
        assertEquals("/api/v1/files/providers", request.requestUrl?.encodedPath)
    }

    @Test
    fun `storage snapshot uses the provider capacity endpoint`() = runBlocking {
        server.enqueue(
            json(
                200,
                """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":{"providerId":"11111111-1111-4111-8111-111111111111","provider":"local","accountName":"内置存储（服务器）","measurementScope":"pim-server-account","usedBytes":1024,"quotaBytes":4096,"remainingBytes":3072,"reservedBytes":1024,"allocatableBytes":2048,"objectCount":8,"objectQuota":100000,"refreshedAt":"2026-12-15T00:00:00Z","state":"connected"}}""",
            )
        )

        val response = api.getStorageSnapshot("11111111-1111-4111-8111-111111111111")

        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("GET", request.method)
        assertEquals(
            "/api/v1/files/providers/11111111-1111-4111-8111-111111111111/storage",
            request.requestUrl?.encodedPath,
        )
        assertEquals(1024L, response.data?.usedBytes)
    }

    @Test
    fun `items sends provider page and folder parameters`() = runBlocking {
        server.enqueue(
            json(
                200,
                """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":{"result":{"items":[],"page":2,"pageSize":20,"totalCount":0,"totalPages":0,"folderId":null}}}""",
            )
        )
        api.listItems(path = "/资料", providerId = "p1", page = 2, pageSize = 20, expectedFolderId = "folder-1")
        val url = checkNotNull(checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).requestUrl)
        assertEquals("/api/v1/files/items", url.encodedPath)
        assertEquals("p1", url.queryParameter("providerId"))
        assertEquals("/资料", url.queryParameter("path"))
        assertEquals("2", url.queryParameter("page"))
        assertEquals("20", url.queryParameter("pageSize"))
        assertEquals("folder-1", url.queryParameter("expectedFolderId"))
        assertNull(url.queryParameter("q"))
    }

    @Test
    fun `search and single item and download-url and text paths`() = runBlocking {
        server.enqueue(json(200, """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":{"chunks":[],"items":[]}}"""))
        api.searchItems(q = "季度", providerId = "p1", page = 1, pageSize = 20)
        var url = checkNotNull(checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).requestUrl)
        assertEquals("/api/v1/files/search", url.encodedPath)
        assertEquals("季度", url.queryParameter("q"))

        server.enqueue(json(200, """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":{"url":"https://example.test/dl"}}"""))
        api.getDownloadUrl("file-1")
        url = checkNotNull(checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).requestUrl)
        assertEquals("/api/v1/files/items/file-1/download-url", url.encodedPath)

        server.enqueue(json(200, """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":{"content":"正文","size":6,"truncated":false}}"""))
        val text = api.getText("file-1")
        url = checkNotNull(checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).requestUrl)
        assertEquals("/api/v1/files/items/file-1/text", url.encodedPath)
        assertEquals("正文", text.data?.content)
    }

    private fun json(status: Int, body: String): MockResponse =
        MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)
}
