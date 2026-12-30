package com.pim.app.search

import com.pim.core.contract.GlobalSearchResult
import com.pim.core.contract.GlobalSearchResultApiResponse
import com.pim.core.contract.SearchGroup
import com.pim.core.contract.SearchGroupFailure
import com.pim.core.contract.SearchResult
import com.pim.core.contract.RecycleBinBatchReceiptDtoApiResponse
import com.pim.core.contract.RecycleBinPurgeRequest
import com.pim.core.contract.UnifiedRecycleBinPageDtoApiResponse
import com.pim.core.contract.UnifiedRecycleBinRestoreRequest
import com.pim.core.contract.UnifiedRecycleBinRestoreResponseApiResponse
import com.pim.core.network.WorkspaceApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class GlobalSearchHttpLoaderTest {

    private val revision = "c".repeat(64)
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `first page sends scope match sort paging and returns success groups`() = runTest {
        val api = FakeWorkspaceApi { request ->
            successResponse(
                request = request,
                groups = listOf(
                    group("note", result("note", "n1")),
                    group("task", result("task", "t1")),
                    group("event", result("event", "e1")),
                ),
            )
        }
        val loader = GlobalSearchHttpLoader(api, json)
        val request = GlobalSearchRequest(
            conditions = GlobalSearchConditions("季度 计划"),
            page = 1,
            pageSize = 20,
        )

        val page = loader.load(request)

        assertEquals("季度 计划", api.requests.single().conditions.query)
        assertEquals(GlobalSearchScope.All, api.requests.single().conditions.scope)
        assertEquals(GlobalSearchMatch.All, api.requests.single().conditions.match)
        assertEquals(GlobalSearchSort.Relevance, api.requests.single().conditions.sort)
        assertEquals(1, api.requests.single().page)
        assertEquals(20, api.requests.single().pageSize)
        assertEquals(revision, page.resultSetRevision)
        assertEquals(listOf("note", "task", "event"), page.groups.map { it.domain })
        assertEquals(listOf("n1", "t1", "e1"), page.items.map { it.id })
    }

    @Test
    fun `continuation sends the same result set revision`() = runTest {
        val api = FakeWorkspaceApi { request ->
            successResponse(
                request = request,
                groups = listOf(
                    group("note", result("note", "n2"), totalCount = 3),
                    group("task"),
                    group("event"),
                ),
                totalCount = 3,
            )
        }
        val loader = GlobalSearchHttpLoader(api, json)
        val request = GlobalSearchRequest(
            conditions = GlobalSearchConditions("季度"),
            page = 2,
            pageSize = 2,
            resultSetRevision = revision,
        )

        val page = loader.load(request)

        assertEquals(revision, api.requests.single().resultSetRevision)
        assertEquals(2, api.requests.single().page)
        assertEquals(revision, page.resultSetRevision)
    }

    @Test
    fun `partial domain failure keeps healthy groups without a revision`() = runTest {
        val api = FakeWorkspaceApi { request ->
            successResponse(
                request = request,
                groups = listOf(
                    group("note", result("note", "n1")),
                    group("task", result("task", "t1")),
                    group(
                        "event",
                        failure = SearchGroupFailure(
                            code = "50001",
                            correlationId = "corr-event",
                            message = "日程领域暂时不可用",
                            retryable = true,
                        ),
                    ),
                ),
                totalCount = 2,
                revision = null,
            )
        }
        val loader = GlobalSearchHttpLoader(api, json)

        val page = loader.load(firstPage())

        assertNull(page.resultSetRevision)
        assertEquals(listOf("n1"), page.groups.first { it.domain == "note" }.items.map { it.id })
        assertEquals(listOf("t1"), page.groups.first { it.domain == "task" }.items.map { it.id })
        assertEquals("50001", page.groups.first { it.domain == "event" }.failure?.code)
    }

    @Test
    fun `single task and event pages may omit a revision but remain non-continuable`() = runTest {
        val api = FakeWorkspaceApi { request ->
            val domain = request.conditions.scope.wireValue
            successResponse(
                request = request,
                groups = listOf(group(domain, result(domain, "$domain-1"))),
                revision = null,
            )
        }
        val loader = GlobalSearchHttpLoader(api, json)

        listOf(GlobalSearchScope.Task, GlobalSearchScope.Event).forEach { scope ->
            val page = loader.load(
                GlobalSearchRequest(
                    conditions = GlobalSearchConditions("季度", scope = scope),
                    page = 1,
                    pageSize = 20,
                ),
            )

            assertNull(page.resultSetRevision)
            assertEquals(listOf(scope.wireValue), page.groups.map { it.domain })
        }
    }

    @Test
    fun `cross domain first page without a revision is rejected`() = runTest {
        val api = FakeWorkspaceApi { request ->
            successResponse(
                request = request,
                groups = listOf(
                    group("note", result("note", "n1")),
                    group("task"),
                    group("event"),
                ),
                revision = null,
            )
        }
        val loader = GlobalSearchHttpLoader(api, json)

        val failure = loadFailure(loader, firstPage())

        assertEquals("搜索响应缺少结果集版本", failure.message)
    }

    @Test
    fun `partial failure must not carry a revision`() = runTest {
        val api = FakeWorkspaceApi { request ->
            successResponse(
                request = request,
                groups = listOf(
                    group("note", result("note", "n1")),
                    group("task"),
                    group(
                        "event",
                        failure = SearchGroupFailure("50001", "corr-event", "日程不可用", true),
                    ),
                ),
                totalCount = 1,
            )
        }
        val loader = GlobalSearchHttpLoader(api, json)

        val failure = loadFailure(loader, firstPage())

        assertEquals("部分领域失败时不应返回结果集版本", failure.message)
        assertFalse(failure.staleRevision)
    }

    @Test
    fun `conflicting response conditions are rejected`() = runTest {
        val api = FakeWorkspaceApi { request ->
            successResponse(
                request = request.copy(conditions = request.conditions.copy(query = "其他词")),
                groups = listOf(
                    group("note", result("note", "n1")),
                    group("task"),
                    group("event"),
                ),
            )
        }
        val loader = GlobalSearchHttpLoader(api, json)

        val failure = loadFailure(loader, firstPage())

        assertEquals("搜索响应与请求关键词不一致", failure.message)
    }

    @Test
    fun `http 409 4001 marks a cross domain continuation stale`() = runTest {
        val api = FakeWorkspaceApi { throw httpConflict(4001) }
        val loader = GlobalSearchHttpLoader(api, json)
        val request = GlobalSearchRequest(
            conditions = GlobalSearchConditions("季度"),
            page = 2,
            pageSize = 20,
            resultSetRevision = revision,
        )

        val failure = loadFailure(loader, request)

        assertEquals("4001", failure.code)
        assertEquals(409, failure.httpStatus)
        assertTrue(failure.staleRevision)
    }

    @Test
    fun `http 409 40901 marks a note continuation stale`() = runTest {
        val api = FakeWorkspaceApi { throw httpConflict(40901) }
        val loader = GlobalSearchHttpLoader(api, json)
        val request = GlobalSearchRequest(
            conditions = GlobalSearchConditions("季度", scope = GlobalSearchScope.Note),
            page = 2,
            pageSize = 20,
            resultSetRevision = revision,
        )

        val failure = loadFailure(loader, request)

        assertEquals("40901", failure.code)
        assertTrue(failure.staleRevision)
    }

    @Test
    fun `continuation without a revision is treated as stale even on http 200`() = runTest {
        val api = FakeWorkspaceApi { request ->
            successResponse(
                request = request,
                groups = listOf(
                    group("note", result("note", "n1")),
                    group("task"),
                    group("event"),
                ),
                revision = null,
            )
        }
        val loader = GlobalSearchHttpLoader(api, json)
        val request = GlobalSearchRequest(
            conditions = GlobalSearchConditions("季度"),
            page = 2,
            pageSize = 20,
            resultSetRevision = revision,
        )

        val failure = loadFailure(loader, request)

        assertEquals("4001", failure.code)
        assertTrue(failure.staleRevision)
    }

    @Test
    fun `business validation error is not retryable`() = runTest {
        val api = FakeWorkspaceApi {
            GlobalSearchResultApiResponse(
                code = 40001,
                data = null,
                message = "pageSize 必须在 1 到 100 之间",
                timestamp = "2026-12-13T00:00:00Z",
            )
        }
        val loader = GlobalSearchHttpLoader(api, json)

        val failure = loadFailure(loader, firstPage())

        assertEquals("40001", failure.code)
        assertFalse(failure.retryable)
    }

    private fun firstPage(): GlobalSearchRequest = GlobalSearchRequest(
        conditions = GlobalSearchConditions("季度"),
        page = 1,
        pageSize = 20,
    )

    private suspend fun loadFailure(
        loader: GlobalSearchHttpLoader,
        request: GlobalSearchRequest,
    ): GlobalSearchFailure {
        try {
            loader.load(request)
        } catch (error: GlobalSearchRequestException) {
            return error.failure
        }
        fail("expected GlobalSearchRequestException")
        error("unreachable")
    }

    private fun successResponse(
        request: GlobalSearchRequest,
        groups: List<SearchGroup>,
        totalCount: Int = groups.sumOf { it.totalCount },
        revision: String? = this.revision,
    ): GlobalSearchResultApiResponse = GlobalSearchResultApiResponse(
        code = 0,
        data = GlobalSearchResult(
            generatedAt = "2026-12-13T00:00:00Z",
            groups = groups,
            items = groups.flatMap { it.items },
            match = request.conditions.match.wireValue,
            noteFields = "all",
            page = request.page,
            pageSize = request.pageSize,
            query = request.conditions.query,
            resultSetRevision = revision,
            scope = request.conditions.scope.wireValue,
            sort = request.conditions.sort.wireValue,
            totalCount = totalCount,
            totalPages = if (totalCount == 0) 0
            else (totalCount + request.pageSize - 1) / request.pageSize,
        ),
        message = "ok",
        timestamp = "2026-12-13T00:00:00Z",
    )

    private fun result(domain: String, id: String): SearchResult = SearchResult(
        id = id,
        moduleName = if (domain == "note") "notes" else "calendar",
        snippet = "摘要 $id",
        title = "标题 $id",
        type = domain,
        url = when (domain) {
            "note" -> "/native-notes?note=$id"
            "task" -> "/tasks?task=$id"
            else -> "/calendar?event=$id"
        },
        domain = domain,
    )

    private fun group(
        domain: String,
        vararg items: SearchResult,
        totalCount: Int = items.size,
        failure: SearchGroupFailure? = null,
    ): SearchGroup = SearchGroup(
        domain = domain,
        failure = failure,
        items = items.toList(),
        label = GlobalSearchDomain.fromWire(domain)?.label ?: domain,
        totalCount = if (failure == null) totalCount else 0,
    )

    private fun httpConflict(code: Int): HttpException {
        val body = """{"code":$code,"message":"搜索结果已更新","timestamp":"2026-12-13T00:00:00Z"}"""
        return HttpException(
            Response.error<GlobalSearchResultApiResponse>(
                409,
                body.toResponseBody("application/json".toMediaType()),
            ),
        )
    }

    private class FakeWorkspaceApi(
        private val handler: suspend (GlobalSearchRequest) -> GlobalSearchResultApiResponse,
    ) : WorkspaceApi {
        val requests = mutableListOf<GlobalSearchRequest>()

        override suspend fun search(
            query: String,
            type: String?,
            scope: String?,
            match: String?,
            sort: String?,
            page: Int?,
            pageSize: Int?,
            noteFields: String?,
            resultSetRevision: String?,
        ): GlobalSearchResultApiResponse {
            val request = GlobalSearchRequest(
                conditions = GlobalSearchConditions(
                    query = query,
                    scope = GlobalSearchScope.entries.first { it.wireValue == scope },
                    match = GlobalSearchMatch.entries.first { it.wireValue == match },
                    sort = GlobalSearchSort.entries.first { it.wireValue == sort },
                ),
                page = checkNotNull(page),
                pageSize = checkNotNull(pageSize),
                resultSetRevision = resultSetRevision,
            )
            requests += request
            assertNull(noteFields)
            return handler(request)
        }

        override suspend fun listRecycleBin(
            domain: String?,
            search: String?,
            page: Int?,
            pageSize: Int?,
        ): UnifiedRecycleBinPageDtoApiResponse = error("Unexpected recycle-bin list")

        override suspend fun restoreRecycleBin(
            request: UnifiedRecycleBinRestoreRequest,
        ): UnifiedRecycleBinRestoreResponseApiResponse = error("Unexpected recycle-bin restore")

        override suspend fun purgeRecycleBin(
            request: RecycleBinPurgeRequest,
        ): RecycleBinBatchReceiptDtoApiResponse = error("Unexpected recycle-bin purge")
    }
}
