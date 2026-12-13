package com.pim.app.search

import com.pim.core.contract.SearchGroupFailure
import com.pim.core.contract.SearchResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalSearchPagerTest {

    private val revisionA = "a".repeat(64)
    private val revisionB = "b".repeat(64)
    private val conditions = GlobalSearchConditions(query = "季度 计划")

    @Test
    fun `stable continuation carries the first page revision and merges by stable key`() = runTest {
        val loader = RecordingLoader { request ->
            if (request.page == 1) {
                page(
                    request = request,
                    revision = revisionA,
                    groups = listOf(
                        group("note", result("note", "n1")),
                        group("task", result("task", "t1")),
                        group("event", result("event", "e1")),
                    ),
                )
            } else {
                page(
                    request = request,
                    revision = revisionA,
                    totalCount = 3,
                    groups = listOf(
                        group("note", result("note", "n2"), totalCount = 3),
                        group("task"),
                        group("event"),
                    ),
                )
            }
        }
        val pager = GlobalSearchPager(loader, pageSize = 2)

        assertTrue(pager.search(conditions) is GlobalSearchPagerEvent.Loaded)
        assertTrue(pager.state.canLoadMore)
        assertTrue(pager.loadMore() is GlobalSearchPagerEvent.Loaded)

        assertEquals(2, loader.requests.size)
        assertEquals(revisionA, loader.requests[1].resultSetRevision)
        assertEquals(2, loader.requests[1].page)
        assertEquals(listOf("n1", "n2"), pager.state.group("note").items.map { it.id })
        assertEquals(listOf("t1"), pager.state.group("task").items.map { it.id })
        assertEquals(2, pager.state.page)
        assertEquals(3, pager.state.totalCount)
    }

    @Test
    fun `cross domain 4001 discards the old window and re-queries page one`() = runTest {
        var calls = 0
        val loader = RecordingLoader { request ->
            calls += 1
            when (calls) {
                1 -> page(
                    request,
                    revisionA,
                    groups = listOf(group("note", result("note", "old"), totalCount = 2)),
                    totalCount = 2,
                )
                2 -> throw GlobalSearchRequestException(
                    GlobalSearchFailure(
                        message = "搜索结果已更新，请从第一页重新搜索",
                        code = "4001",
                        staleRevision = true,
                    ),
                )
                else -> page(request, revisionB, groups = listOf(group("note", result("note", "new"))))
            }
        }
        val pager = GlobalSearchPager(loader, pageSize = 1)

        assertTrue(pager.search(conditions) is GlobalSearchPagerEvent.Loaded)
        val reset = pager.loadMore()

        assertTrue(reset is GlobalSearchPagerEvent.Reset)
        assertEquals(3, loader.requests.size)
        assertEquals(1, loader.requests[2].page)
        assertNull(loader.requests[2].resultSetRevision)
        assertEquals("4001", pager.state.revisionReset)
        assertEquals(listOf("new"), pager.state.group("note").items.map { it.id })
    }

    @Test
    fun `note scope 40901 discards the old window and re-queries page one`() = runTest {
        var calls = 0
        val loader = RecordingLoader { request ->
            calls += 1
            when (calls) {
                1 -> page(
                    request,
                    revisionA,
                    groups = listOf(group("note", result("note", "old"), totalCount = 2)),
                    totalCount = 2,
                )
                2 -> throw GlobalSearchRequestException(
                    GlobalSearchFailure(
                        message = "搜索结果已更新，请从第一页重新搜索",
                        code = "40901",
                        staleRevision = true,
                    ),
                )
                else -> page(request, revisionB, groups = listOf(group("note", result("note", "new"))))
            }
        }
        val pager = GlobalSearchPager(loader, pageSize = 1)
        val noteConditions = conditions.copy(scope = GlobalSearchScope.Note)

        assertTrue(pager.search(noteConditions) is GlobalSearchPagerEvent.Loaded)
        val reset = pager.loadMore()

        assertTrue(reset is GlobalSearchPagerEvent.Reset)
        assertEquals(1, loader.requests[2].page)
        assertEquals(GlobalSearchScope.Note, loader.requests[2].conditions.scope)
        assertEquals("40901", pager.state.revisionReset)
        assertEquals(listOf("new"), pager.state.group("note").items.map { it.id })
    }

    @Test
    fun `partial domain failure keeps healthy groups and disables continuation`() = runTest {
        val loader = RecordingLoader { request ->
            page(
                request = request,
                revision = null,
                totalCount = 2,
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
            )
        }
        val pager = GlobalSearchPager(loader, pageSize = 1)

        assertTrue(pager.search(conditions) is GlobalSearchPagerEvent.Loaded)

        assertEquals(listOf("n1"), pager.state.group("note").items.map { it.id })
        assertEquals(listOf("t1"), pager.state.group("task").items.map { it.id })
        assertEquals("50001", pager.state.group("event").failure?.code)
        assertTrue(pager.state.hasDomainFailure)
        assertFalse(pager.state.canLoadMore)
        assertEquals(2, pager.state.totalCount)
    }

    @Test
    fun `single domain retry replaces only the failed group`() = runTest {
        val loader = RecordingLoader { request ->
            if (request.conditions.scope == GlobalSearchScope.All) {
                page(
                    request = request,
                    revision = null,
                    totalCount = 2,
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
                )
            } else {
                page(
                    request = request,
                    revision = null,
                    groups = listOf(group("event", result("event", "e1"))),
                )
            }
        }
        val pager = GlobalSearchPager(loader, pageSize = 20)
        assertTrue(pager.search(conditions) is GlobalSearchPagerEvent.Loaded)

        val retried = pager.retryDomain("event")

        assertTrue(retried is GlobalSearchPagerEvent.DomainRetried)
        assertEquals(GlobalSearchScope.Event, loader.requests.last().conditions.scope)
        assertEquals(1, loader.requests.last().page)
        assertNull(loader.requests.last().resultSetRevision)
        assertEquals(listOf("n1"), pager.state.group("note").items.map { it.id })
        assertEquals(listOf("t1"), pager.state.group("task").items.map { it.id })
        assertEquals(listOf("e1"), pager.state.group("event").items.map { it.id })
        assertNull(pager.state.group("event").failure)
        assertNull(pager.state.resultSetRevision)
        assertFalse(pager.state.canLoadMore)
        assertEquals(3, pager.state.totalCount)
    }

    @Test
    fun `changed revision on continuation resets without serving the mismatched page`() = runTest {
        var calls = 0
        val loader = RecordingLoader { request ->
            calls += 1
            when (calls) {
                1 -> page(
                    request,
                    revisionA,
                    groups = listOf(group("note", result("note", "old"), totalCount = 2)),
                    totalCount = 2,
                )
                2 -> page(request, revisionB, groups = listOf(group("note", result("note", "wrong"))))
                else -> page(request, revisionB, groups = listOf(group("note", result("note", "fresh"))))
            }
        }
        val pager = GlobalSearchPager(loader, pageSize = 1)
        assertTrue(pager.search(conditions) is GlobalSearchPagerEvent.Loaded)

        val event = pager.loadMore()

        assertTrue(event is GlobalSearchPagerEvent.Reset)
        assertEquals(3, loader.requests.size)
        assertNull(loader.requests[2].resultSetRevision)
        assertEquals("4001", pager.state.revisionReset)
        assertEquals(listOf("fresh"), pager.state.group("note").items.map { it.id })
    }

    @Test
    fun `refresh failure keeps the previous visible window`() = runTest {
        var calls = 0
        val loader = RecordingLoader { request ->
            calls += 1
            if (calls == 1) {
                page(request, revisionA, groups = listOf(group("note", result("note", "kept"))))
            } else {
                throw GlobalSearchRequestException(
                    GlobalSearchFailure(message = "未连接到服务器或连接中断", network = true),
                )
            }
        }
        val pager = GlobalSearchPager(loader, pageSize = 20)
        assertTrue(pager.search(conditions) is GlobalSearchPagerEvent.Loaded)

        val event = pager.refresh()

        assertTrue(event is GlobalSearchPagerEvent.Failed)
        assertEquals(listOf("kept"), pager.state.group("note").items.map { it.id })
        assertEquals(revisionA, pager.state.resultSetRevision)
    }

    private fun GlobalSearchPageState.group(domain: String): GlobalSearchGroupState =
        checkNotNull(groups.firstOrNull { it.domain == domain })

    private fun result(domain: String, id: String, title: String = id): SearchResult = SearchResult(
        id = id,
        moduleName = if (domain == "note") "notes" else "calendar",
        snippet = "命中摘要 $id",
        title = title,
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
    ): GlobalSearchGroup = GlobalSearchGroup(
        domain = domain,
        label = GlobalSearchDomain.fromWire(domain)?.label ?: domain,
        totalCount = if (failure == null) totalCount else 0,
        items = items.toList(),
        failure = failure,
    )

    private fun page(
        request: GlobalSearchRequest,
        revision: String?,
        groups: List<GlobalSearchGroup>,
        totalCount: Int = groups.sumOf { it.totalCount },
    ): GlobalSearchPage = GlobalSearchPage(
        conditions = request.conditions,
        page = request.page,
        pageSize = request.pageSize,
        totalCount = totalCount,
        totalPages = if (totalCount == 0) 0 else (totalCount + request.pageSize - 1) / request.pageSize,
        resultSetRevision = revision,
        groups = groups,
        items = groups.flatMap { it.items },
    )

    private class RecordingLoader(
        private val handler: suspend (GlobalSearchRequest) -> GlobalSearchPage,
    ) : GlobalSearchLoader {
        val requests = mutableListOf<GlobalSearchRequest>()
        override suspend fun load(request: GlobalSearchRequest): GlobalSearchPage {
            requests += request
            return handler(request)
        }
    }
}
