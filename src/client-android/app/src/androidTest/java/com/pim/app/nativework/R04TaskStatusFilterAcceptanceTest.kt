package com.pim.app.nativework

import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.MainActivity
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.app.ui.theme.PimAppTheme
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * R04 connected acceptance: native task-page multi-status filter end to end.
 *
 * Registration: original work order WO-R04-CLIENTS-EXTERNAL (R04), module
 * calendar. The read-only contract baseline keeps the calendar/shared locks
 * pinned at API commit 9a9737f7df4dcd858fcba07de98da874ff892dcf; no contract
 * file is modified here. Server semantics (locked calendar contract and the
 * API-side R04 acceptance): repeated `status` params are an OR set,
 * duplicates are dropped, empty/omitted means no filter, and any invalid
 * value (unknown, comma-separated, case-mismatched, padded, or blank mixed
 * with valid) fails the whole request with HTTP 400 + business code 2057.
 * Search and status combine with AND.
 *
 * The cases drive the formal task entry exactly like
 * [L04TasksNativeAcceptanceTest]: `MainActivity` hosts the formal
 * [NativeWorkbenchScreen] (real ViewModel + real [NativeWorkbenchRepository]
 * + real Retrofit CalendarApi) against a loopback [MockWebServer] holding a
 * synthetic store that mirrors the server R04 semantics above. Every case
 * asserts observable outcomes: the captured request query, the page-visible
 * tasks and totals, and an independent raw HTTP readback of the same store.
 *
 * Recorded baseline gap (not hidden, asserted as-is): on a synthetic
 * HTTP 400/2057 the real client surfaces the Retrofit HttpException message
 * ("HTTP 400 ...") in the error banner instead of the envelope message; the
 * previously loaded list is retained and no partial data is adopted. The
 * recorded response body still proves the 2057 envelope on the wire.
 *
 * NOT-VERIFIED here: formal isolated API host, real database, real device
 * or OEM behaviour. The MockWebServer only proves the Android client
 * against a synthetic service; formal API behaviour is covered by the
 * API-side R04 acceptance.
 */
@RunWith(AndroidJUnit4::class)
class R04TaskStatusFilterAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val storeLock = Any()
    private val tasks = mutableListOf<FakeTask>()
    private val books = listOf(
        FakeBook(id = BOOK_A, name = "R04任务本甲"),
        FakeBook(id = BOOK_B, name = "R04任务本乙"),
    )
    private val requests = Collections.synchronizedList(mutableListOf<Recorded>())
    private val failNextStatusRead = AtomicBoolean(false)
    private val readerHttp = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()

    private lateinit var server: MockWebServer
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager
    private lateinit var clients: ApiClientProvider
    private lateinit var mockBaseUrl: String
    private var oldBaseUrl: String? = null
    private var oldSession: AuthSessionSnapshot? = null

    @Before
    fun setUp() {
        val context = compose.activity.applicationContext
        val deps = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
        settings = deps.serverSettingsStore()
        tokens = deps.tokenManager()
        clients = deps.apiClientProvider()
        oldBaseUrl = settings.getBaseUrl()
        oldSession = tokens.snapshot()
        seedTasks()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handle(request)
        }
        server.start()
        mockBaseUrl = server.url("/api/v1/").toString()
        settings.setBaseUrl(mockBaseUrl)
        check(
            tokens.saveTokens(
                accessToken = SYNTHETIC_ACCESS_TOKEN,
                refreshToken = "r04-synthetic-refresh-token",
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = mockBaseUrl,
                ownerId = OWNER_ID,
                ownerName = "R04 synthetic account",
            )
        ) { "synthetic R04 session could not be written" }
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        runCatching { tokens.clear() }
        oldSession?.tokens?.let { previous ->
            val identity = oldSession?.serverIdentity
            val ownerId = oldSession?.ownerId
            if (identity != null && ownerId != null) {
                runCatching {
                    tokens.saveOwned(
                        previous.accessToken, previous.refreshToken,
                        previous.expiresAtUtcMillis, identity, ownerId, oldSession?.ownerName,
                    )
                }
            }
        }
        val previousBase = oldBaseUrl
        runCatching {
            if (previousBase.isNullOrBlank()) {
                compose.activity.getSharedPreferences("pim_server_settings", android.content.Context.MODE_PRIVATE)
                    .edit().remove("server_base_url").commit()
            } else {
                settings.setBaseUrl(previousBase)
            }
        }
    }

    @Test
    fun selectingTwoStatusesSendsRepeatedStatusParamsAndShowsOrUnion() {
        openTasksSection()
        awaitTextDisplayed(TITLE_NEEDS)
        awaitUiCondition("unfiltered page shows all four seeded tasks") {
            nodeCountWithText("共 4 项", substring = true) > 0 &&
                displayedTextIndexes(TITLE_PROCESS).isNotEmpty() &&
        }

        // The last two cards sit below the LazyColumn fold; scroll the real
        // list until each is composed and displayed before interacting.
        awaitTaskDisplayedAfterScroll(TITLE_DONE)
        awaitTaskDisplayedAfterScroll(TITLE_CANCELLED)

        val baseline = taskListGets().size
        clickStatusChip("NEEDS-ACTION")
        awaitTaskGetAfter(baseline, "single NEEDS-ACTION filter read") {
            it.query["status"] == listOf("NEEDS-ACTION") && it.responseBody.isNotBlank()
        }
        awaitUiCondition("first chip filters to the single NEEDS-ACTION task") {
            nodeCountWithText("共 1 项", substring = true) > 0 &&
                displayedTextIndexes(TITLE_NEEDS).isNotEmpty() &&
                noVisibleNodeWithText(TITLE_PROCESS)
        }

        clickStatusChip("IN-PROCESS")
        awaitTaskGetAfter(baseline, "two-status OR filter read") {
            it.query["status"] == listOf("NEEDS-ACTION", "IN-PROCESS") && it.responseBody.isNotBlank()
        }
        awaitUiCondition("two chips show the OR union with unique total") {
            nodeCountWithText("共 2 项", substring = true) > 0 &&
                displayedTextIndexes(TITLE_NEEDS).isNotEmpty() &&
                displayedTextIndexes(TITLE_PROCESS).isNotEmpty() &&
                noVisibleNodeWithText(TITLE_DONE) &&
                noVisibleNodeWithText(TITLE_CANCELLED)
        }
        compose.onNodeWithText("状态 待处理、进行中", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("native-task-status-NEEDS-ACTION").assertIsSelected()
        compose.onNodeWithTag("native-task-status-IN-PROCESS").assertIsSelected()
        compose.onNodeWithTag("native-task-status-all").assertIsNotSelected()

        // Independent raw readback of the same synthetic store with the same
        // repeated params returns exactly the union ids.
        val reread = readerTasksData("status=NEEDS-ACTION&status=IN-PROCESS&page=1&pageSize=100")
        assertEquals(2, reread.getInt("totalCount"))
        val ids = (0 until reread.getJSONArray("items").length())
            .map { reread.getJSONArray("items").getJSONObject(it).getString("id") }
            .toSet()
        assertEquals(setOf(ID_NEEDS, ID_PROCESS), ids)
    }

    @Test
    fun clearingAllStatusesRemovesStatusParamAndRestoresUnfilteredList() {
        openTasksSection()
        awaitTextDisplayed(TITLE_NEEDS)
        clickStatusChip("NEEDS-ACTION")
        clickStatusChip("IN-PROCESS")
        awaitUiCondition("two chips selected before clearing") {
            nodeCountWithText("共 2 项", substring = true) > 0 &&
                displayedTextIndexes(TITLE_PROCESS).isNotEmpty()
        }

        val baseline = taskListGets().size
        compose.onNodeWithTag("native-task-status-all").performClick()
        awaitTaskGetAfter(baseline, "unfiltered read after clearing statuses") {
            !it.query.containsKey("status") && it.responseBody.contains(TITLE_CANCELLED)
        }
        awaitUiCondition("clearing restores the unfiltered list") {
            nodeCountWithText("共 4 项", substring = true) > 0 &&
                displayedTextIndexes(TITLE_NEEDS).isNotEmpty() &&
                displayedTextIndexes(TITLE_PROCESS).isNotEmpty() &&
                noVisibleNodeWithText("· 状态 ", substring = true)
        }
        awaitTaskDisplayedAfterScroll(TITLE_DONE)
        awaitTaskDisplayedAfterScroll(TITLE_CANCELLED)
        compose.onNodeWithTag("native-task-status-all").assertIsSelected()
        compose.onNodeWithTag("native-task-status-NEEDS-ACTION").assertIsNotSelected()
        compose.onNodeWithTag("native-task-status-IN-PROCESS").assertIsNotSelected()
        assertTrue(
            "every read after the clear must omit the status param: ${taskListGets().drop(baseline)}",
            taskListGets().drop(baseline).none { it.query.containsKey("status") },
        )
    }

    @Test
    fun searchCombinedWithTwoStatusesSendsBothAndShowsIntersection() {
        openTasksSection()
        awaitTextDisplayed(TITLE_NEEDS)
        clickStatusChip("NEEDS-ACTION")
        clickStatusChip("IN-PROCESS")
        awaitUiCondition("two statuses selected before searching") {
            nodeCountWithText("共 2 项", substring = true) > 0 &&
                displayedTextIndexes(TITLE_PROCESS).isNotEmpty()
        }

        val baseline = taskListGets().size
        searchTasks(SEARCH_WORD)
        awaitTaskGetAfter(baseline, "search AND two-status filter read") {
            it.query["search"]?.singleOrNull() == SEARCH_WORD &&
                it.query["status"] == listOf("NEEDS-ACTION", "IN-PROCESS") &&
                it.responseBody.isNotBlank()
        }
        // The COMPLETED seed matches the search word but is excluded by the
        // status set; the CANCELLED seed matches neither dimension.
        awaitUiCondition("page shows only search-and-status intersection") {
            nodeCountWithText("共 2 项", substring = true) > 0 &&
                displayedTextIndexes(TITLE_NEEDS).isNotEmpty() &&
                displayedTextIndexes(TITLE_PROCESS).isNotEmpty() &&
                noVisibleNodeWithText(TITLE_DONE) &&
                noVisibleNodeWithText(TITLE_CANCELLED)
        }

        val encoded = URLEncoder.encode(SEARCH_WORD, Charsets.UTF_8.name())
        val reread = readerTasksData(
            "search=$encoded&status=NEEDS-ACTION&status=IN-PROCESS&page=1&pageSize=100",
        )
        assertEquals(2, reread.getInt("totalCount"))
        val titles = (0 until reread.getJSONArray("items").length())
            .map { reread.getJSONArray("items").getJSONObject(it).getString("title") }
            .toSet()
        assertEquals(setOf(TITLE_NEEDS, TITLE_PROCESS), titles)
    }

    @Test
    fun synthetic400OnMultiStatusReadKeepsPreviousSuccessAndShowsFailureThenRecovers() {
        openTasksSection()
        awaitTextDisplayed(TITLE_NEEDS)
        val baseline = taskListGets().size
        clickStatusChip("NEEDS-ACTION")
        awaitTaskGetAfter(baseline, "single-status read before the fault") {
            it.query["status"] == listOf("NEEDS-ACTION") && it.responseBody.isNotBlank()
        }
        awaitUiCondition("single NEEDS-ACTION success is on screen") {
            nodeCountWithText("共 1 项", substring = true) > 0 &&
                displayedTextIndexes(TITLE_NEEDS).isNotEmpty() &&
                noVisibleNodeWithText(TITLE_PROCESS)
        }

        failNextStatusRead.set(true)
        clickStatusChip("IN-PROCESS")
        val faulted = awaitTaskGetAfter(baseline, "faulted two-status read") {
            it.query["status"] == listOf("NEEDS-ACTION", "IN-PROCESS") && it.responseBody.isNotBlank()
        }
        assertTrue(
            "faulted response must be the synthetic 400/2057 envelope: ${faulted.responseBody}",
            faulted.responseBody.contains("\"code\":2057"),
        )
        // The failed read adopts no partial data: the last successful list
        // and total stay on screen, and the banner shows the failure reason
        // (recorded baseline gap: HTTP 400 text, not the envelope message).
        awaitUiCondition("failure banner shown while previous success is retained") {
            nodeCountWithText("操作未完成", substring = true) > 0 &&
                nodeCountWithText("HTTP 400", substring = true) > 0 &&
                displayedTextIndexes(TITLE_NEEDS).isNotEmpty() &&
                noVisibleNodeWithText(TITLE_PROCESS) &&
                nodeCountWithText("共 1 项", substring = true) > 0
        }

        // Toggling the faulted chip off re-reads successfully and the error
        // clears in place.
        clickStatusChip("IN-PROCESS")
        awaitUiCondition("recovery read clears the error and keeps the single-status result") {
            noVisibleNodeWithText("操作未完成", substring = true) &&
                displayedTextIndexes(TITLE_NEEDS).isNotEmpty() &&
                noVisibleNodeWithText(TITLE_PROCESS) &&
                nodeCountWithText("共 1 项", substring = true) > 0
        }
        compose.onNodeWithTag("native-task-status-IN-PROCESS").assertIsNotSelected()
        compose.onNodeWithTag("native-task-status-NEEDS-ACTION").assertIsSelected()
    }

    @Test
    fun repositoryDeduplicatesRepeatedStatusesOverRealHttpAndRejectsInvalidWithoutRequest() {
        // The chips UI cannot produce duplicates or invalid values, so this
        // case drives the real repository + real Retrofit stack directly and
        // proves the formal HTTP serialization against the same store.
        val identity = requireNotNull(tokens.snapshot().serverIdentity) { "synthetic session identity missing" }
        val repository = NativeWorkbenchRepository(
            clients.workbenchApiService(BoundUploadSession(identity, OWNER_ID)),
        )
        val baseline = taskListGets().size

        val page = runBlocking {
            repository.loadTasks(statuses = listOf("IN-PROCESS", "COMPLETED", "IN-PROCESS"))
        }
        assertEquals(2, page.totalCount)
        assertEquals(setOf(ID_PROCESS, ID_DONE), page.items.map { it.id }.toSet())
        val deduped = awaitTaskGetAfter(baseline, "repository deduped read") {
            it.query["status"] == listOf("IN-PROCESS", "COMPLETED") && it.responseBody.isNotBlank()
        }
        assertEquals(
            listOf("IN-PROCESS", "COMPLETED"),
            deduped.query["status"],
        )

        val invalidCases = listOf(
            listOf("NEEDS-ACTION,IN-PROCESS") to "逗号",
            listOf("UNKNOWN") to "未知",
            listOf("needs-action") to "未知",
            listOf(" NEEDS-ACTION ") to "未知",
            listOf("NEEDS-ACTION", "") to "混用",
            listOf("NEEDS-ACTION", " ") to "混用",
        )
        for ((statuses, fragment) in invalidCases) {
            val failure = assertThrows(NativeTaskStatusFilterException::class.java) {
                runBlocking { repository.loadTasks(statuses = statuses) }
            }
            assertTrue(
                "rejection for $statuses must explain itself, got: ${failure.message}",
                failure.message.orEmpty().contains(fragment),
            )
        }
        assertEquals(
            "invalid selections must not send any (partial) status request",
            baseline + 1,
            taskListGets().size,
        )
    }

    @Test
    fun syntheticServiceRejectsInvalidStatusWholeRequestWith400And2057() {
        // Fixture fidelity check against the locked server contract: an
        // invalid status never degrades to a silent empty page.
        val (status, body) = readerRaw("calendar/tasks?status=NEEDS-ACTION&status=UNKNOWN&page=1&pageSize=100")
        assertEquals(400, status)
        assertEquals(2057, JSONObject(body).getInt("code"))
        assertTrue("rejection must not carry a success paging envelope: $body", !body.contains("totalCount"))
    }

    // ---- page driving helpers -------------------------------------------------

    private fun awaitCondition(
        description: String,
        timeoutMs: Long = 20_000,
        condition: () -> Boolean,
    ) {
        try {
            compose.waitUntil(timeoutMs) { condition() }
        } catch (failure: AssertionError) {
            throw AssertionError("Timed out waiting for: $description", failure)
        }
    }

    private fun awaitTextDisplayed(text: String, substring: Boolean = false) {
        awaitCondition("text displayed: $text") {
            compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun openTasksSection() {
        compose.runOnUiThread {
            compose.activity.setContent {
                PimAppTheme {
                    NativeWorkbenchScreen()
                }
            }
        }
        awaitCondition("workbench section selector") {
            compose.onAllNodesWithTag("native-workbench-tasks").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("native-workbench-tasks").performClick()
        awaitCondition("tasks page search field") {
            compose.onAllNodesWithTag("native-task-search").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun clickStatusChip(status: String) {
        compose.onNodeWithTag("native-task-status-$status").performClick()
    }

    private fun searchTasks(text: String) {
        // Repo-proven driving for this field shape (see L04 acceptance):
        // clear with replacement, then type.
        val field = compose.onNodeWithTag("native-task-search")
        field.performTextReplacement("")
        if (text.isNotEmpty()) field.performTextInput(text)
    }

    private fun awaitTaskGetAfter(baseline: Int, description: String, predicate: (Recorded) -> Boolean): Recorded {
        var found: Recorded? = null
        awaitCondition(description) {
            found = taskListGets().drop(baseline).lastOrNull(predicate)
            found != null
        }
        return requireNotNull(found) { "no recorded GET matched: $description" }
    }

    private fun nodeCountWithText(text: String, substring: Boolean = false): Int =
        compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().size

    // Removed LazyColumn items can retain non-displayed semantics nodes;
    // visibility, not raw node count, is the user-observable exclusion test.
    private fun noVisibleNodeWithText(text: String, substring: Boolean = false): Boolean =
        displayedTextIndexes(text, substring).isEmpty()

    private fun displayedTextIndexes(text: String, substring: Boolean = false): List<Int> {
        val count = nodeCountWithText(text, substring)
        return (0 until count).filter { index ->
            runCatching {
                compose.onAllNodesWithText(text, substring = substring)[index].assertIsDisplayed()
            }.isSuccess
        }
    }

    // Cards beyond the LazyColumn fold are not composed until scrolled to;
    // drive the real list with scroll-to-node instead of asserting presence.
    private fun awaitTaskDisplayedAfterScroll(text: String) {
        awaitCondition("task displayed after scrolling list: $text") {
            if (displayedTextIndexes(text).isNotEmpty()) {
                true
            } else {
                scrollTasksToward(text)
                displayedTextIndexes(text).isNotEmpty()
            }
        }
    }

    private fun scrollTasksToward(text: String) {
        val nodes = compose.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes()
        if (nodes.isEmpty()) return
        // The tasks LazyColumn is the tallest scroll-to-index container on
        // this page (the chips LazyRow also exposes the action).
        val index = nodes.indices.maxByOrNull { nodes[it].boundsInRoot.height } ?: return
        runCatching {
            compose.onAllNodes(hasScrollToIndexAction())[index]
                .performScrollToNode(hasText(text))
        }
    }

    private fun awaitUiCondition(description: String, probe: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!probe() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }
        assertTrue("$description | ${uiProbeDump()} | ${recordedGetsDump()}", probe())
    }

    private fun uiProbeDump(): String =
        "needs=${displayedTextIndexes(TITLE_NEEDS).size}" +
            " process=${displayedTextIndexes(TITLE_PROCESS).size}" +
            " done=${displayedTextIndexes(TITLE_DONE).size}" +
            " cancelled=${displayedTextIndexes(TITLE_CANCELLED).size}" +
            " summary2=${nodeCountWithText("共 2 项", substring = true)}" +
            " error=${nodeCountWithText("操作未完成", substring = true)}"

    private fun recordedGetsDump(): String =
        taskListGets().takeLast(4).joinToString(" | ") {
            "${it.method} ${it.path} q=${it.query} resp=${it.responseBody.take(160)}"
        }

    // ---- recorded request views ----------------------------------------------

    private fun requestsSnapshot(): List<Recorded> =
        synchronized(requests) { requests.filter { !it.isReader } }

    private fun taskListGets(): List<Recorded> =
        requestsSnapshot().filter { it.method == "GET" && it.path == TASKS_PATH }

    // ---- independent raw readback against the same synthetic store ----------

    private fun readerRaw(path: String): Pair<Int, String> {
        val url = mockBaseUrl.removeSuffix("/") + "/" + path.removePrefix("/")
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $SYNTHETIC_ACCESS_TOKEN")
            .header("X-R04-Reader", "1")
            .get()
            .build()
        return readerHttp.newCall(request).execute().use { response ->
            val body = requireNotNull(response.body) { "empty synthetic response for $path" }.string()
            response.code to body
        }
    }

    private fun readerTasksData(query: String): JSONObject {
        val (status, body) = readerRaw("calendar/tasks?$query")
        assertEquals("synthetic GET tasks?$query must succeed: $body", 200, status)
        val envelope = JSONObject(body)
        assertEquals("synthetic GET tasks?$query envelope code: $body", 0, envelope.getInt("code"))
        return envelope.getJSONObject("data")
    }

    // ---- synthetic service -----------------------------------------------------

    private fun seedTasks() {
        synchronized(storeLock) {
            tasks.clear()
            tasks += FakeTask(
                id = ID_NEEDS, title = TITLE_NEEDS, description = SHARED_SEARCH_TEXT,
                priority = 3, status = "NEEDS-ACTION", percentComplete = 0,
                taskBookId = BOOK_A, due = null, dtStart = null, sortOrder = 0,
            )
            tasks += FakeTask(
                id = ID_PROCESS, title = TITLE_PROCESS, description = SHARED_SEARCH_TEXT,
                priority = 3, status = "IN-PROCESS", percentComplete = 40,
                taskBookId = BOOK_A, due = null, dtStart = null, sortOrder = 1,
            )
            tasks += FakeTask(
                id = ID_DONE, title = TITLE_DONE, description = SHARED_SEARCH_TEXT,
                priority = 2, status = "COMPLETED", percentComplete = 100,
                taskBookId = BOOK_B, due = null, dtStart = null, sortOrder = 2,
            )
            tasks += FakeTask(
                id = ID_CANCELLED, title = TITLE_CANCELLED, description = "与搜索词无关的说明",
                priority = 1, status = "CANCELLED", percentComplete = 0,
                taskBookId = BOOK_B, due = null, dtStart = null, sortOrder = 3,
            )
        }
    }

    private fun handle(request: RecordedRequest): MockResponse {
        val url = requireNotNull(request.requestUrl)
        val path = url.encodedPath
        val method = requireNotNull(request.method)
        val query = mutableMapOf<String, List<String>>()
        url.queryParameterNames.forEach { name ->
            query[name] = url.queryParameterValues(name).filterNotNull()
        }
        val body = if (method == "GET" || method == "DELETE") "" else request.body.readUtf8()
        val recorded = Recorded(
            method = method,
            path = path,
            query = query,
            body = body,
            isReader = request.getHeader("X-R04-Reader") == "1",
        )
        synchronized(requests) { requests += recorded }
        val envelope = synchronized(storeLock) { dispatchLocked(method, path, query) }
        recorded.responseBody = envelope.body
        return jsonResponse(envelope.status, envelope.body)
    }

    private fun dispatchLocked(
        method: String,
        path: String,
        query: Map<String, List<String>>,
    ): Envelope = when {
        method == "GET" && path == TASKS_PATH -> tasksRead(query)
        method == "GET" && path.startsWith("$TASKS_PATH/") && path.endsWith("/timer") -> {
            val id = path.removeSuffix("/timer").substringAfterLast('/')
            envelopeOk(emptyTimerJson(id))
        }
        method == "GET" && path == TASK_BOOKS_PATH -> {
            val array = JSONArray()
            books.forEach { book ->
                array.put(
                    JSONObject()
                        .put("id", book.id)
                        .put("name", book.name)
                        .put("kind", "taskBook")
                        .put("status", "active"),
                )
            }
            envelopeOk(array)
        }
        method == "GET" && path == CALENDARS_PATH -> {
            val calendar = JSONObject()
                .put("id", "calendar-r04")
                .put("name", "R04合成日历")
                .put("color", "#2563EB")
                .put("kind", "calendar")
                .put("eventCount", 0)
                .put("isDefault", true)
                .put("canEdit", true)
            envelopeOk(JSONArray().put(calendar))
        }
        method == "GET" && path == EVENTS_PATH -> envelopeOk(emptyPage())
        method == "GET" && path == MOBILE_SUMMARY_PATH -> envelopeOk(mobileSummary(query))
        else -> envelopeError(200, 40400, "synthetic route not found: $method $path")
    }

    private fun tasksRead(query: Map<String, List<String>>): Envelope {
        val rawStatuses = query["status"].orEmpty()
        val nonBlank = rawStatuses.filter { it.isNotBlank() }
        val invalid = rawStatuses.isNotEmpty() && nonBlank.isNotEmpty() &&
            (nonBlank.size != rawStatuses.size || rawStatuses.any { it.contains(',') || it !in KNOWN_STATUSES })
        if (invalid) {
            return envelopeError(400, INVALID_STATUS_CODE, "合成状态筛选无效")
        }
        if (failNextStatusRead.compareAndSet(true, false)) {
            return envelopeError(400, INVALID_STATUS_CODE, "合成多状态读取故障")
        }
        return envelopeOk(tasksPage(query, nonBlank.toSet()))
    }

    private fun tasksPage(query: Map<String, List<String>>, statuses: Set<String>): JSONObject {
        val search = query["search"]?.singleOrNull()?.trim().orEmpty()
        val filtered = tasks.filter { task ->
            (search.isEmpty() ||
                task.title.contains(search, ignoreCase = true) ||
                task.description.orEmpty().contains(search, ignoreCase = true)) &&
                (statuses.isEmpty() || task.status in statuses)
        }
        val page = query["page"]?.singleOrNull()?.toIntOrNull() ?: 1
        val pageSize = query["pageSize"]?.singleOrNull()?.toIntOrNull() ?: 100
        val totalPages = if (filtered.isEmpty()) 0 else (filtered.size + pageSize - 1) / pageSize
        val fromIndex = ((page - 1) * pageSize).coerceAtLeast(0)
        val pageItems = if (fromIndex >= filtered.size) {
            emptyList()
        } else {
            filtered.subList(fromIndex, minOf(fromIndex + pageSize, filtered.size))
        }
        val items = JSONArray()
        pageItems.forEach { items.put(taskJson(it)) }
        return JSONObject()
            .put("items", items)
            .put("page", page)
            .put("pageSize", pageSize)
            .put("totalCount", filtered.size)
            .put("totalPages", totalPages)
    }

    private fun emptyPage(): JSONObject = JSONObject()
        .put("items", JSONArray())
        .put("page", 1)
        .put("pageSize", 100)
        .put("totalCount", 0)
        .put("totalPages", 0)

    private fun mobileSummary(query: Map<String, List<String>>): JSONObject = JSONObject()
        .put("appRanking", JSONArray())
        .put("appSwitchCount", 0)
        .put("appsUsed", 0)
        .put("completeness", 1.0)
        .put("date", query["date"]?.singleOrNull().orEmpty())
        .put("fallbackForegroundSeconds", 0)
        .put("generatedAt", TIMESTAMP)
        .put("qualityIssueCount", 0)
        .put("syncBatches", JSONArray())
        .put("totalForegroundSeconds", 0)

    private fun emptyTimerJson(taskId: String): JSONObject = JSONObject()
        .put("taskId", taskId)
        .put("taskStatus", tasks.firstOrNull { it.id == taskId }?.status.orEmpty())
        .put("runningSegmentId", JSONObject.NULL)
        .put("runningSince", JSONObject.NULL)
        .put("accumulatedSeconds", 0)
        .put("segmentCount", 0)

    private fun taskJson(task: FakeTask): JSONObject = JSONObject()
        .put("id", task.id)
        .put("title", task.title)
        .put("description", task.description ?: JSONObject.NULL)
        .put("status", task.status)
        .put("priority", task.priority)
        .put("percentComplete", task.percentComplete ?: JSONObject.NULL)
        .put("taskBookId", task.taskBookId ?: JSONObject.NULL)
        .put("due", task.due ?: JSONObject.NULL)
        .put("dtStart", task.dtStart ?: JSONObject.NULL)
        .put("calendarId", JSONObject.NULL)
        .put("estimatedDuration", JSONObject.NULL)
        .put("minimumSegment", JSONObject.NULL)
        .put("plannedEnd", JSONObject.NULL)
        .put("isInbox", true)
        .put("sortOrder", task.sortOrder)
        .put("subTasks", JSONArray())
        .put("uid", "uid-${task.id}")

    private fun envelopeOk(data: Any): Envelope {
        val envelope = JSONObject()
            .put("code", 0)
            .put("message", "ok")
            .put("timestamp", TIMESTAMP)
            .put("data", data)
        return Envelope(status = 200, body = envelope.toString())
    }

    private fun envelopeError(httpStatus: Int, code: Int, message: String): Envelope {
        val envelope = JSONObject()
            .put("code", code)
            .put("message", message)
            .put("timestamp", TIMESTAMP)
            .put("data", JSONObject.NULL)
        return Envelope(status = httpStatus, body = envelope.toString())
    }

    private fun jsonResponse(status: Int, body: String): MockResponse =
        MockResponse()
            .setResponseCode(status)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private data class Envelope(val status: Int, val body: String)

    private data class FakeTask(
        val id: String,
        var title: String,
        var description: String?,
        var priority: Int,
        var status: String,
        var percentComplete: Int?,
        var taskBookId: String?,
        var due: String?,
        var dtStart: String?,
        val sortOrder: Int,
    )

    private data class FakeBook(val id: String, val name: String)

    private class Recorded(
        val method: String,
        val path: String,
        val query: Map<String, List<String>>,
        val body: String,
        val isReader: Boolean,
    ) {
        @Volatile var responseBody: String = ""
        override fun toString(): String = "$method $path?$query body=${body.take(120)}"
    }

    private companion object {
        const val OWNER_ID = "a0000000-0000-4000-8000-000000000204"
        const val SYNTHETIC_ACCESS_TOKEN = "r04-synthetic-access-token"
        const val TIMESTAMP = "2026-12-17T00:00:00Z"
        const val TASKS_PATH = "/api/v1/calendar/tasks"
        const val TASK_BOOKS_PATH = "/api/v1/calendar/task-books"
        const val CALENDARS_PATH = "/api/v1/calendar/calendars"
        const val EVENTS_PATH = "/api/v1/calendar/events"
        const val MOBILE_SUMMARY_PATH = "/api/v1/mobile/summary"
        const val INVALID_STATUS_CODE = 2057
        val KNOWN_STATUSES = setOf("NEEDS-ACTION", "IN-PROCESS", "COMPLETED", "CANCELLED")
        const val BOOK_A = "taskbook-r04-a"
        const val BOOK_B = "taskbook-r04-b"
        const val ID_NEEDS = "11111111-1111-4111-8111-111111111201"
        const val ID_PROCESS = "11111111-1111-4111-8111-111111111202"
        const val ID_DONE = "11111111-1111-4111-8111-111111111203"
        const val ID_CANCELLED = "11111111-1111-4111-8111-111111111204"
        const val TITLE_NEEDS = "R04待办任务甲"
        const val TITLE_PROCESS = "R04进行任务乙"
        const val TITLE_DONE = "R04完成任务丙"
        const val TITLE_CANCELLED = "R04取消任务丁"
        const val SEARCH_WORD = "共同关键词"
        const val SHARED_SEARCH_TEXT = "三条任务共有的说明：共同关键词"
    }
}
