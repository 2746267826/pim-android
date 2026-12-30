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
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class GlobalSearchReviewPagerTest {

    private val revisionA = "a".repeat(64)
    private val revisionB = "b".repeat(64)
    private val conditions = GlobalSearchConditions(query = "季度 计划")
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `partial third page failure keeps loaded window and retries only failed domain`() = runTest {
        val api = FakeWorkspaceApi { request ->
            when {
                request.conditions.scope == GlobalSearchScope.Task -> response(
                    request = request,
                    revision = null,
                    groups = listOf(group("task", result("task", "t2"), totalCount = 1)),
                )

                request.page == 1 -> response(
                    request = request,
                    revision = revisionA,
                    groups = listOf(
                        group("note", result("note", "n1"), totalCount = 4),
                        group("task", result("task", "t1"), totalCount = 1),
                        group("event", totalCount = 1),
                    ),
                )

                request.page == 2 -> response(
                    request = request,
                    revision = revisionA,
                    groups = listOf(
                        group("note", result("note", "n2"), totalCount = 4),
                        group("task", totalCount = 1),
                        group("event", result("event", "e1"), totalCount = 1),
                    ),
                )

                request.page == 3 -> response(
                    request = request,
                    revision = null,
                    groups = listOf(
                        group("note", result("note", "n3"), totalCount = 4),
                        group(
                            "task",
                            totalCount = 0,
                            failure = SearchGroupFailure(
                                code = "50001",
                                correlationId = "corr-task",
                                message = "任务领域暂时不可用",
                                retryable = true,
                            ),
                        ),
                        group("event", totalCount = 1),
                    ),
                )

                else -> error("unexpected request page=${request.page}")
            }
        }
        val pager = GlobalSearchPager(GlobalSearchHttpLoader(api, json), pageSize = 2)

        assertTrue(pager.search(conditions) is GlobalSearchPagerEvent.Loaded)
        assertTrue(pager.loadMore() is GlobalSearchPagerEvent.Loaded)
        val partial = pager.loadMore()

        assertFalse("partial page must not reset the stale revision: $partial", partial is GlobalSearchPagerEvent.Reset)
        assertEquals(2, pager.state.page)
        assertEquals(listOf("n1", "n2"), pager.state.group("note").items.map { it.id })
        assertEquals(listOf("t1"), pager.state.group("task").items.map { it.id })
        assertEquals(listOf("e1"), pager.state.group("event").items.map { it.id })
        assertEquals("50001", pager.state.group("task").failure?.code)
        assertEquals("corr-task", pager.state.group("task").failure?.correlationId)
        assertNull(pager.state.resultSetRevision)
        assertFalse(pager.state.canLoadMore)
        assertNull(pager.state.revisionReset)
        assertEquals(3, api.requests.size)

        val retried = pager.retryDomain("task")

        assertTrue(retried is GlobalSearchPagerEvent.DomainRetried)
        assertEquals(4, api.requests.size)
        assertEquals(GlobalSearchScope.Task, api.requests.last().conditions.scope)
        assertEquals(1, api.requests.last().page)
        assertNull(api.requests.last().resultSetRevision)
        assertEquals(listOf("n1", "n2"), pager.state.group("note").items.map { it.id })
        assertEquals(listOf("e1"), pager.state.group("event").items.map { it.id })
        assertEquals(listOf("t2"), pager.state.group("task").items.map { it.id })
    }

    @Test
    fun `4001 failed first page requery clears stale window before recovery`() = runTest {
        var firstPageCalls = 0
        var recovered = false
        val api = FakeWorkspaceApi { request ->
            when {
                request.page == 1 && firstPageCalls == 0 -> {
                    firstPageCalls += 1
                    response(
                        request = request,
                        revision = revisionA,
                        groups = listOf(
                            group("note", result("note", "n1"), totalCount = 2),
                            group("task"),
                            group("event"),
                        ),
                    )
                }

                request.page == 2 && !recovered -> throw httpConflict(4001)

                request.page == 1 && !recovered -> {
                    firstPageCalls += 1
                    throw IOException("synthetic first page failure")
                }

                request.page == 1 -> {
                    firstPageCalls += 1
                    response(
                        request = request,
                        revision = revisionB,
                        groups = listOf(
                            group("note", result("note", "fresh1"), totalCount = 2),
                            group("task"),
                            group("event"),
                        ),
                    )
                }

                request.page == 2 -> response(
                    request = request,
                    revision = revisionB,
                    groups = listOf(
                        group("note", result("note", "fresh2"), totalCount = 2),
                        group("task"),
                        group("event"),
                    ),
                )

                else -> error("unexpected request page=${request.page}")
            }
        }
        val pager = GlobalSearchPager(GlobalSearchHttpLoader(api, json), pageSize = 1)

        assertTrue(pager.search(conditions) is GlobalSearchPagerEvent.Loaded)
        val failed = pager.loadMore()

        assertTrue(failed is GlobalSearchPagerEvent.Failed)
        failed as GlobalSearchPagerEvent.Failed
        assertEquals(1, failed.page)
        assertEquals("4001", failed.failure.code)
        assertTrue(pager.state.groups.isEmpty())
        assertTrue(pager.state.items.isEmpty())
        assertNull(pager.state.resultSetRevision)
        assertFalse(pager.state.canLoadMore)
        assertEquals(0, pager.state.page)
        assertEquals(conditions, pager.state.conditions)
        assertEquals(3, api.requests.size)

        recovered = true
        assertTrue(pager.search(conditions) is GlobalSearchPagerEvent.Loaded)
        assertEquals(4, api.requests.size)
        assertEquals(1, api.requests.last().page)
        assertNull(api.requests.last().resultSetRevision)
        assertEquals(revisionB, pager.state.resultSetRevision)
        assertTrue(pager.state.canLoadMore)

        assertTrue(pager.loadMore() is GlobalSearchPagerEvent.Loaded)
        assertEquals(5, api.requests.size)
        assertEquals(2, api.requests.last().page)
        assertEquals(revisionB, api.requests.last().resultSetRevision)
    }

    @Test
    fun `40901 failed first page requery clears stale window before recovery`() = runTest {
        var firstPageCalls = 0
        var recovered = false
        val noteConditions = conditions.copy(scope = GlobalSearchScope.Note)
        val api = FakeWorkspaceApi { request ->
            when {
                request.page == 1 && firstPageCalls == 0 -> {
                    firstPageCalls += 1
                    response(
                        request = request,
                        revision = revisionA,
                        groups = listOf(group("note", result("note", "n1"), totalCount = 2)),
                    )
                }

                request.page == 2 && !recovered -> throw httpConflict(40901)

                request.page == 1 && !recovered -> {
                    firstPageCalls += 1
                    throw IOException("synthetic first page failure")
                }

                request.page == 1 -> {
                    firstPageCalls += 1
                    response(
                        request = request,
                        revision = revisionB,
                        groups = listOf(group("note", result("note", "fresh1"), totalCount = 2)),
                    )
                }

                request.page == 2 -> response(
                    request = request,
                    revision = revisionB,
                    groups = listOf(group("note", result("note", "fresh2"), totalCount = 2)),
                )

                else -> error("unexpected request page=${request.page}")
            }
        }
        val pager = GlobalSearchPager(GlobalSearchHttpLoader(api, json), pageSize = 1)

        assertTrue(pager.search(noteConditions) is GlobalSearchPagerEvent.Loaded)
        val failed = pager.loadMore()

        assertTrue(failed is GlobalSearchPagerEvent.Failed)
        failed as GlobalSearchPagerEvent.Failed
        assertEquals(1, failed.page)
        assertEquals("40901", failed.failure.code)
        assertTrue(pager.state.groups.isEmpty())
        assertTrue(pager.state.items.isEmpty())
        assertNull(pager.state.resultSetRevision)
        assertFalse(pager.state.canLoadMore)
        assertEquals(0, pager.state.page)
        assertEquals(noteConditions, pager.state.conditions)
        assertEquals(3, api.requests.size)

        recovered = true
        assertTrue(pager.search(noteConditions) is GlobalSearchPagerEvent.Loaded)
        assertEquals(4, api.requests.size)
        assertEquals(1, api.requests.last().page)
        assertNull(api.requests.last().resultSetRevision)
        assertEquals(revisionB, pager.state.resultSetRevision)
        assertTrue(pager.state.canLoadMore)

        assertTrue(pager.loadMore() is GlobalSearchPagerEvent.Loaded)
        assertEquals(5, api.requests.size)
        assertEquals(2, api.requests.last().page)
        assertEquals(revisionB, api.requests.last().resultSetRevision)
    }

    private fun GlobalSearchPageState.group(domain: String): GlobalSearchGroupState =
        checkNotNull(groups.firstOrNull { it.domain == domain })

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

    private fun response(
        request: GlobalSearchRequest,
        revision: String?,
        groups: List<SearchGroup>,
        totalCount: Int = groups.sumOf { it.totalCount },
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
            totalPages = if (totalCount == 0) {
                0
            } else {
                (totalCount + request.pageSize - 1) / request.pageSize
            },
        ),
        message = "ok",
        timestamp = "2026-12-13T00:00:00Z",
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
            check(type == null) { "global search must not send legacy type" }
            check(noteFields == null) { "global search must not send note fields" }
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
