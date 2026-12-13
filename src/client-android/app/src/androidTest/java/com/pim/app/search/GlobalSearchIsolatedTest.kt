package com.pim.app.search

import android.content.Context
import android.content.Intent
import android.app.Activity
import android.app.Instrumentation
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodes
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.Intents.intending
import androidx.test.espresso.intent.matcher.IntentMatchers.anyIntent
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.app.notes.NativeNotesActivity
import com.pim.app.ui.shell.PimShellActivity
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.HttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Q08 first slice through the formal Android entry. The app uses its real Hilt
 * graph and real HTTP stack against an isolated loopback MockWebServer; only the
 * server URL and account are injected.
 */
class GlobalSearchIsolatedTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val context: Context get() = compose.activity.applicationContext
    private val searchRequests = Collections.synchronizedList(mutableListOf<HttpUrl>())
    private val searchAuthorizations = Collections.synchronizedList(mutableListOf<String?>())
    @Volatile
    private var searchResponder: (HttpUrl, Int) -> MockResponse = { _, _ ->
        jsonResponse(200, errorBody(50001, "unconfigured"))
    }
    private lateinit var server: MockWebServer
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager
    private var oldBaseUrl: String? = null
    private var oldSession: AuthSessionSnapshot? = null

    @Before
    fun setUp() {
        val deps = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
        settings = deps.serverSettingsStore()
        tokens = deps.tokenManager()
        oldBaseUrl = settings.getBaseUrl()
        oldSession = tokens.snapshot()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                if (url != null && url.encodedPath == "/api/v1/search") {
                    val index = synchronized(searchRequests) {
                        searchRequests += url
                        searchAuthorizations += request.getHeader("Authorization")
                        searchRequests.size
                    }
                    return searchResponder(url, index)
                }
                return jsonResponse(
                    404,
                    """{"code":404,"message":"not found","timestamp":"2026-12-13T00:00:00Z"}""",
                )
            }
        }
        server.start()
        val baseUrl = server.url("/api/v1/").toString()
        settings.setBaseUrl(baseUrl)
        check(
            tokens.saveTokens(
                accessToken = "q08-search-token",
                refreshToken = "q08-search-refresh",
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = baseUrl,
                ownerId = "a0000000-0000-4000-8000-000000000901",
                ownerName = "Q08 搜索账号",
            ),
        ) { "合成搜索账号未能写入隔离会话" }
        Intents.init()
        intending(anyIntent()).respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK, null))
    }

    @After
    fun tearDown() {
        runCatching { Intents.release() }
        runCatching { server.shutdown() }
        runCatching { tokens.clear() }
        oldSession?.tokens?.let { previous ->
            val identity = oldSession?.serverIdentity
            val ownerId = oldSession?.ownerId
            if (identity != null) {
                if (ownerId != null) {
                    runCatching {
                        tokens.saveOwned(
                            previous.accessToken,
                            previous.refreshToken,
                            previous.expiresAtUtcMillis,
                            identity,
                            ownerId,
                            oldSession?.ownerName,
                        )
                    }
                } else {
                    runCatching {
                        tokens.save(
                            previous.accessToken,
                            previous.refreshToken,
                            previous.expiresAtUtcMillis,
                            identity,
                        )
                    }
                }
            }
        }
        val previousBase = oldBaseUrl
        runCatching {
            if (previousBase.isNullOrBlank()) {
                context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
                    .edit().remove("server_base_url").commit()
            } else {
                settings.setBaseUrl(previousBase)
            }
        }
    }

    @Test
    fun formalEntryGroupsThreeDomainsAndOpensEachTarget() {
        searchResponder = { url, _ ->
            assertSearchQuery(url, "季度 计划", "all", 1)
            jsonResponse(
                200,
                successBody(
                    url = url,
                    revision = REVISION_A,
                    groups = listOf(
                        GroupSpec("note", listOf(ItemSpec("n1", "note"))),
                        GroupSpec("task", listOf(ItemSpec("t1", "task"))),
                        GroupSpec("event", listOf(ItemSpec("e1", "event"))),
                    ),
                ),
            )
        }

        openGlobalSearch()
        submitQuery("季度 计划")
        awaitTag("global-search-result-note-n1")
        awaitTag("global-search-result-task-t1")
        awaitTag("global-search-result-event-e1")

        compose.onNodeWithText("笔记 1").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("任务 1").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("日程 1").performScrollTo().assertIsDisplayed()

        val first = awaitSearchRequests(1).single()
        assertEquals("季度 计划", first.queryParameter("q"))
        assertEquals("all", first.queryParameter("scope"))
        assertEquals("all", first.queryParameter("match"))
        assertEquals("relevance", first.queryParameter("sort"))
        assertEquals("1", first.queryParameter("page"))
        assertEquals("20", first.queryParameter("pageSize"))
        assertNull(first.queryParameter("type"))
        assertNull(first.queryParameter("noteFields"))
        assertEquals("/api/v1/search", first.encodedPath)
        assertTrue(synchronized(searchAuthorizations) {
            searchAuthorizations.single().orEmpty().startsWith("Bearer ")
        })

        clickTag("global-search-result-note-n1")
        val noteIntent = awaitIntent(NativeNotesActivity::class.java)
        assertEquals("n1", noteIntent.data?.lastPathSegment)
        assertEquals("季度 计划", noteIntent.getStringExtra("native_note_search_query"))
        assertEquals("title", noteIntent.getStringExtra("native_note_search_field"))

        clickTag("global-search-result-task-t1")
        val taskIntent = awaitIntent(PimShellActivity::class.java)
        assertEquals("/tasks?task=t1", taskIntent.getStringExtra(PimShellActivity.EXTRA_ROUTE))

        clickTag("global-search-result-event-e1")
        val eventIntent = awaitIntent(PimShellActivity::class.java)
        assertEquals("/calendar?event=e1", eventIntent.getStringExtra(PimShellActivity.EXTRA_ROUTE))
    }

    @Test
    fun sameRevisionContinuationAppendsTheSecondPage() {
        searchResponder = { url, _ ->
            val page = url.queryParameter("page")?.toIntOrNull() ?: 1
            if (page == 1) {
                assertNull(url.queryParameter("resultSetRevision"))
                jsonResponse(
                    200,
                    successBody(
                        url = url,
                        revision = REVISION_A,
                        totalCount = 21,
                        groups = listOf(
                            GroupSpec("note", listOf(ItemSpec("n1", "note")), totalCount = 21),
                            GroupSpec("task", emptyList()),
                            GroupSpec("event", emptyList()),
                        ),
                    ),
                )
            } else {
                assertEquals(REVISION_A, url.queryParameter("resultSetRevision"))
                jsonResponse(
                    200,
                    successBody(
                        url = url,
                        revision = REVISION_A,
                        totalCount = 21,
                        groups = listOf(
                            GroupSpec(
                                "note",
                                listOf(ItemSpec("n2", "note"), ItemSpec("n1", "note")),
                                totalCount = 21,
                            ),
                            GroupSpec("task", emptyList()),
                            GroupSpec("event", emptyList()),
                        ),
                    ),
                )
            }
        }

        openGlobalSearch()
        submitQuery("分页")
        awaitTag("global-search-result-note-n1")
        clickTag("global-search-more")
        awaitTag("global-search-result-note-n2")

        val requests = awaitSearchRequests(2)
        assertEquals(listOf("1", "2"), requests.map { it.queryParameter("page") })
        assertEquals(REVISION_A, requests[1].queryParameter("resultSetRevision"))
        assertEquals(1, compose.onAllNodes(hasTestTag("global-search-result-note-n1")).fetchSemanticsNodes().size)
        assertEquals(1, compose.onAllNodes(hasTestTag("global-search-result-note-n2")).fetchSemanticsNodes().size)
    }

    @Test
    fun crossDomain4001ResetsToTheFirstPage() {
        val pageOne = AtomicInteger(0)
        searchResponder = { url, _ ->
            when (url.queryParameter("page")) {
                "2" -> jsonResponse(409, errorBody(4001, "搜索结果已更新，请从第一页重新搜索"))
                else -> {
                    val count = pageOne.incrementAndGet()
                    if (count == 1) {
                        jsonResponse(
                            200,
                            successBody(
                                url = url,
                                revision = REVISION_A,
                                totalCount = 21,
                                groups = listOf(
                                    GroupSpec("note", listOf(ItemSpec("old", "note")), totalCount = 21),
                                    GroupSpec("task", emptyList()),
                                    GroupSpec("event", emptyList()),
                                ),
                            ),
                        )
                    } else {
                        jsonResponse(
                            200,
                            successBody(
                                url = url,
                                revision = REVISION_B,
                                totalCount = 1,
                                groups = listOf(
                                    GroupSpec("note", listOf(ItemSpec("fresh", "note"))),
                                    GroupSpec("task", emptyList()),
                                    GroupSpec("event", emptyList()),
                                ),
                            ),
                        )
                    }
                }
            }
        }

        openGlobalSearch()
        submitQuery("重置")
        awaitTag("global-search-result-note-old")
        clickTag("global-search-more")
        awaitTag("global-search-result-note-fresh")
        compose.onNodeWithText("搜索结果已变化，已从第一页重新查询。")
            .performScrollTo()
            .assertIsDisplayed()
        assertEquals(0, compose.onAllNodes(hasTestTag("global-search-result-note-old")).fetchSemanticsNodes().size)

        val requests = awaitSearchRequests(3)
        assertEquals(listOf("1", "2", "1"), requests.map { it.queryParameter("page") })
        assertNull(requests[2].queryParameter("resultSetRevision"))
    }

    @Test
    fun noteScope40901ResetsToTheFirstPage() {
        val notePageOne = AtomicInteger(0)
        searchResponder = { url, _ ->
            assertEquals("note", url.queryParameter("scope"))
            when (url.queryParameter("page")) {
                "2" -> jsonResponse(409, errorBody(40901, "搜索结果已更新，请从第一页重新搜索"))
                else -> {
                    val count = notePageOne.incrementAndGet()
                    if (count == 1) {
                        jsonResponse(
                            200,
                            successBody(
                                url = url,
                                revision = REVISION_A,
                                totalCount = 21,
                                groups = listOf(
                                    GroupSpec("note", listOf(ItemSpec("old", "note")), totalCount = 21),
                                ),
                            ),
                        )
                    } else {
                        jsonResponse(
                            200,
                            successBody(
                                url = url,
                                revision = REVISION_B,
                                totalCount = 1,
                                groups = listOf(
                                    GroupSpec("note", listOf(ItemSpec("fresh", "note"))),
                                ),
                            ),
                        )
                    }
                }
            }
        }

        openGlobalSearch()
        clickTag("global-search-scope-note")
        submitQuery("笔记")
        awaitTag("global-search-result-note-old")
        clickTag("global-search-more")
        awaitTag("global-search-result-note-fresh")
        compose.onNodeWithText("笔记搜索结果已更新，已从第一页重新查询。")
            .performScrollTo()
            .assertIsDisplayed()

        val requests = awaitSearchRequests(3)
        assertTrue(requests.all { it.queryParameter("scope") == "note" })
        assertEquals(listOf("1", "2", "1"), requests.map { it.queryParameter("page") })
        assertNull(requests[2].queryParameter("resultSetRevision"))
    }

    @Test
    fun partialDomainFailureKeepsHealthyGroupsAndRetriesOnlyTheFailedDomain() {
        searchResponder = { url, _ ->
            if (url.queryParameter("scope") == "event") {
                assertEquals("1", url.queryParameter("page"))
                assertNull(url.queryParameter("resultSetRevision"))
                jsonResponse(
                    200,
                    successBody(
                        url = url,
                        revision = null,
                        groups = listOf(
                            GroupSpec("event", listOf(ItemSpec("e1", "event"))),
                        ),
                    ),
                )
            } else {
                assertEquals("all", url.queryParameter("scope"))
                jsonResponse(
                    200,
                    partialBody(
                        url = url,
                        groups = listOf(
                            GroupSpec("note", listOf(ItemSpec("n1", "note"))),
                            GroupSpec("task", listOf(ItemSpec("t1", "task"))),
                            GroupSpec(
                                "event",
                                emptyList(),
                                failure = FailureSpec(
                                    code = "50001",
                                    correlationId = "corr-event",
                                    message = "日程领域暂时不可用",
                                    retryable = true,
                                ),
                            ),
                        ),
                    ),
                )
            }
        }

        openGlobalSearch()
        submitQuery("失败隔离")
        awaitTag("global-search-result-note-n1")
        awaitTag("global-search-result-task-t1")
        awaitTag("global-search-group-error-event")
        compose.onNodeWithText("错误码 50001 · 关联编号 corr-event")
            .performScrollTo()
            .assertIsDisplayed()
        assertEquals(0, compose.onAllNodes(hasTestTag("global-search-more")).fetchSemanticsNodes().size)

        clickTag("global-search-domain-retry-event")
        awaitTag("global-search-result-event-e1")
        awaitTag("global-search-result-note-n1")
        awaitTag("global-search-result-task-t1")

        val retry = awaitSearchRequests(2)[1]
        assertEquals("event", retry.queryParameter("scope"))
        assertEquals("1", retry.queryParameter("page"))
        assertNull(retry.queryParameter("resultSetRevision"))
        assertEquals(1, compose.onAllNodes(hasTestTag("global-search-result-event-e1")).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodes(hasTestTag("global-search-more")).fetchSemanticsNodes().size)
    }

    private fun openGlobalSearch() {
        compose.onNodeWithTag("pim-nav-more").performClick()
        awaitTag("pim-more-search")
        compose.onNodeWithTag("pim-more-search").performClick()
        awaitTag("global-search-screen")
    }

    private fun submitQuery(query: String) {
        compose.onNode(hasTestTag("global-search-query") and hasSetTextAction())
            .performScrollTo()
            .performTextReplacement(query)
        Espresso.closeSoftKeyboard()
        clickTag("global-search-submit")
    }

    private fun clickTag(tag: String) {
        compose.onNode(hasTestTag(tag) and hasClickAction())
            .performScrollTo()
            .performClick()
    }

    private fun awaitTag(tag: String, timeoutMillis: Long = 20_000) {
        compose.waitUntil(timeoutMillis) {
            compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitSearchRequests(count: Int, timeoutMillis: Long = 20_000): List<HttpUrl> {
        compose.waitUntil(timeoutMillis) {
            synchronized(searchRequests) { searchRequests.size >= count }
        }
        return synchronized(searchRequests) { searchRequests.take(count) }
    }

    private fun awaitIntent(component: Class<*>): Intent {
        compose.waitUntil(10_000) {
            Intents.getIntents().any { it.component?.className == component.name }
        }
        return Intents.getIntents().last { it.component?.className == component.name }
    }

    private fun assertSearchQuery(url: HttpUrl, query: String, expectedScope: String, page: Int) {
        assertEquals(query, url.queryParameter("q"))
        assertEquals(expectedScope, url.queryParameter("scope"))
        assertEquals(page.toString(), url.queryParameter("page"))
    }

    private fun jsonResponse(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun errorBody(code: Int, message: String): String = JSONObject()
        .put("code", code)
        .put("message", message)
        .put("timestamp", "2026-12-13T00:00:00Z")
        .toString()

    private fun successBody(
        url: HttpUrl,
        groups: List<GroupSpec>,
        revision: String? = REVISION_A,
        totalCount: Int = groups.sumOf { it.totalCount },
    ): String = envelope(
        url = url,
        revision = revision,
        groups = groups,
        totalCount = totalCount,
    )

    private fun partialBody(
        url: HttpUrl,
        groups: List<GroupSpec>,
    ): String = envelope(
        url = url,
        revision = null,
        groups = groups,
        totalCount = groups.sumOf { it.totalCount },
    )

    private fun envelope(
        url: HttpUrl,
        groups: List<GroupSpec>,
        totalCount: Int,
        revision: String?,
    ): String {
        val page = url.queryParameter("page")?.toIntOrNull() ?: 1
        val pageSize = url.queryParameter("pageSize")?.toIntOrNull() ?: 20
        val data = JSONObject()
            .put("generatedAt", "2026-12-13T00:00:00Z")
            .put("match", url.queryParameter("match") ?: "all")
            .put("noteFields", "all")
            .put("page", page)
            .put("pageSize", pageSize)
            .put("query", url.queryParameter("q") ?: "")
            .put("scope", url.queryParameter("scope") ?: "all")
            .put("sort", url.queryParameter("sort") ?: "relevance")
            .put("totalCount", totalCount)
            .put(
                "totalPages",
                if (totalCount == 0) 0 else (totalCount + pageSize - 1) / pageSize,
            )
        if (revision != null) data.put("resultSetRevision", revision)
        val groupArray = JSONArray()
        val itemArray = JSONArray()
        groups.forEach { group ->
            val items = JSONArray()
            group.items.forEach { item ->
                val hit = itemJson(item)
                items.put(hit)
                itemArray.put(hit)
            }
            val objectValue = JSONObject()
                .put("domain", group.domain)
                .put("label", domainLabel(group.domain))
                .put("totalCount", group.totalCount)
                .put("items", items)
            group.failure?.let { failure ->
                objectValue.put(
                    "failure",
                    JSONObject()
                        .put("code", failure.code)
                        .put("correlationId", failure.correlationId)
                        .put("message", failure.message)
                        .put("retryable", failure.retryable),
                )
            }
            groupArray.put(objectValue)
        }
        data.put("groups", groupArray)
        data.put("items", itemArray)
        return JSONObject()
            .put("code", 0)
            .put("data", data)
            .put("message", "ok")
            .put("timestamp", "2026-12-13T00:00:00Z")
            .toString()
    }

    private fun itemJson(item: ItemSpec): JSONObject {
        val hit = JSONObject()
            .put("id", item.id)
            .put("moduleName", if (item.domain == "note") "notes" else "calendar")
            .put("snippet", "命中摘要 ${item.id}")
            .put("title", "标题 ${item.id}")
            .put("type", item.domain)
            .put(
                "url",
                when (item.domain) {
                    "note" -> "/native-notes?note=${item.id}"
                    "task" -> "/tasks?task=${item.id}"
                    else -> "/calendar?event=${item.id}"
                },
            )
            .put("domain", item.domain)
            .put("matchedFields", JSONArray().put("title"))
            .put(
                "fieldLocations",
                JSONArray().put(
                    JSONObject()
                        .put("field", "title")
                        .put("label", "标题"),
                ),
            )
        if (item.domain == "event") {
            hit.put(
                "eventOccurrence",
                JSONObject()
                    .put("eventId", item.id)
                    .put("startsAt", "2026-12-13T08:00:00Z"),
            )
        }
        return hit
    }

    private fun domainLabel(domain: String): String = when (domain) {
        "note" -> "笔记"
        "task" -> "任务"
        else -> "日程"
    }

    private data class GroupSpec(
        val domain: String,
        val items: List<ItemSpec>,
        val totalCount: Int = items.size,
        val failure: FailureSpec? = null,
    )

    private data class ItemSpec(
        val id: String,
        val domain: String,
    )

    private data class FailureSpec(
        val code: String,
        val correlationId: String,
        val message: String,
        val retryable: Boolean,
    )

    private companion object {
        const val REVISION_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val REVISION_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    }
}
