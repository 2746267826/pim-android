package com.pim.app.search

import com.pim.core.contract.GlobalSearchResultApiResponse
import com.pim.core.network.WorkspaceApi
import java.lang.reflect.Type
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import retrofit2.Converter
import retrofit2.Retrofit

/**
 * Exercises the real Retrofit proxy, not an interface fake: the note entry's
 * legacy call must reach the annotated endpoint with omission defaults, while a
 * continuation must serialize the two published fields as query parameters.
 */
class GlobalSearchRetrofitRequestTest {
    private lateinit var server: MockWebServer
    private lateinit var api: WorkspaceApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = Retrofit.Builder()
            .baseUrl(server.url("/api/v1/"))
            .addConverterFactory(object : Converter.Factory() {
                override fun responseBodyConverter(
                    type: Type,
                    annotations: Array<out Annotation>,
                    retrofit: Retrofit,
                ): Converter<ResponseBody, *> =
                    Converter<ResponseBody, GlobalSearchResultApiResponse> {
                        GlobalSearchResultApiResponse(
                            code = 0,
                            message = "ok",
                            timestamp = "2026-12-13T00:00:00Z",
                        )
                    }
            })
            .build()
            .create(WorkspaceApi::class.java)
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `note entry omits type and the two revision extension parameters`() = runBlocking {
        api.search(
            query = "季度 计划",
            scope = "note",
            match = "all",
            sort = "recent_edited",
            page = 1,
            pageSize = 20,
        )

        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        val url = checkNotNull(request.requestUrl)
        assertEquals("/api/v1/search", url.encodedPath)
        assertEquals("季度 计划", url.queryParameter("q"))
        assertEquals("note", url.queryParameter("scope"))
        assertEquals("all", url.queryParameter("match"))
        assertEquals("recent_edited", url.queryParameter("sort"))
        assertEquals("1", url.queryParameter("page"))
        assertEquals("20", url.queryParameter("pageSize"))
        assertNull(url.queryParameter("type"))
        assertNull(url.queryParameter("noteFields"))
        assertNull(url.queryParameter("resultSetRevision"))
    }

    @Test
    fun `continuation sends note fields and result set revision`() = runBlocking {
        val revision = "d".repeat(64)

        api.search(
            query = "季度",
            type = null,
            scope = "all",
            match = "all",
            sort = "relevance",
            page = 2,
            pageSize = 20,
            noteFields = "all",
            resultSetRevision = revision,
        )

        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        val url = checkNotNull(request.requestUrl)
        assertEquals("/api/v1/search", url.encodedPath)
        assertEquals("2", url.queryParameter("page"))
        assertEquals("all", url.queryParameter("noteFields"))
        assertEquals(revision, url.queryParameter("resultSetRevision"))
        assertNull(url.queryParameter("type"))
    }
}
