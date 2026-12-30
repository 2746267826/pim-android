package com.pim.app.nativework

import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.app.ui.theme.PimAppTheme
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * L04 connected acceptance: the formal native workbench task entry.
 *
 * Registration: WO-20261215-04 is the date-form alias of the original work
 * order WO-L04-DEVICE-TASKS (module calendar; the date suffix follows the
 * original L04 key). The acceptance baseline keeps the calendar/shared
 * contract locks pinned at API commit
 * 9a9737f7df4dcd858fcba07de98da874ff892dcf; no contract file is modified here.
 *
 * The mock cases drive the formal [NativeWorkbenchScreen] (real
 * [NativeWorkbenchViewModel] + real [NativeWorkbenchRepository] + real
 * Retrofit [com.pim.core.network.ApiService]) against an isolated loopback
 * MockWebServer holding synthetic tasks. Every case asserts an observable
 * business outcome: the actual request parameters/body, the server-returned
 * task fields re-read through the page, and an independent HTTP readback of
 * the same synthetic store.
 *
 * This slice verifies incremental task-page reads using the existing page-size
 * contract, stable-ID append, same-query retries, and the confirmed priority range/default.
 * Full filtering/sorting controls, task-book lifecycle, scheduling, timers,
 * checklists and recycle/restore remain outside this slice.
 *
 * NOT-VERIFIED here: the formal isolated API service (covered separately by
 * [L04TasksIsolatedTimerAcceptanceTest] when the calendar QA host argument is
 * supplied), real devices and OEM behaviour. Multi-schedule, multi-task
 * timers, checklists, actual-record correction, task-book lifecycle and
 * recycle/restore from the full L04 confirmation are outside this slice and
 * remain gaps of the whole L04 work order.
 */
@RunWith(AndroidJUnit4::class)
class L04TasksNativeAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val storeLock = Any()
    private val tasks = mutableListOf<FakeTask>()
    private val books = listOf(
        FakeBook(id = BOOK_A, name = "工作任务本"),
        FakeBook(id = BOOK_B, name = "生活任务本"),
    )
    private val timers = mutableMapOf<String, FakeTimer>()
    private val requests = Collections.synchronizedList(mutableListOf<Recorded>())
    private val failNextTaskListRead = AtomicBoolean(false)
    private val failTaskPageNumber = AtomicInteger(0)
    private val shrinkTaskListOnNextRead = AtomicInteger(0)
    private val failNextSave = AtomicBoolean(false)
    private val failTaskBooks = AtomicBoolean(false)
    private val nextTaskSeq = AtomicInteger(100)
    private val readerHttp = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()

    private lateinit var server: MockWebServer
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager
    private lateinit var mockBaseUrl: String
    private var oldBaseUrl: String? = null
    private var oldSession: AuthSessionSnapshot? = null

    @Before
    fun setUp() {
        val context = compose.activity.applicationContext
        val deps = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
        settings = deps.serverSettingsStore()
        tokens = deps.tokenManager()
        oldBaseUrl = settings.getBaseUrl()
        oldSession = tokens.snapshot()
        seedDefaultTasks()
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
                refreshToken = "l04-synthetic-refresh",
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = mockBaseUrl,
                ownerId = OWNER_ID,
                ownerName = "L04 synthetic account",
            )
        ) { "synthetic L04 session could not be written" }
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
    fun tasksEntryShowsSeededTasksAndSearchUsesActualQueryToFilterResults() {
        openTasksSection()
        awaitTextDisplayed(DESIGN_TITLE)
        compose.onNodeWithText(ORGANIZE_TITLE).assertIsDisplayed()
        compose.onNodeWithText("设计说明：任务页布局", substring = true).assertIsDisplayed()
        compose.onNodeWithText("共 2 项，已加载 2 项 · 任务本 2 个", substring = true).assertIsDisplayed()

        val listGetsBefore = taskListGets().size
        searchTasks("设计任务页")
        awaitSearchGetIssued("设计任务页")
        awaitTextDisplayed(DESIGN_TITLE)
        awaitUiCondition("search result excludes the non-matching task") {
            nodeCountWithText("共 1 项", substring = true) > 0 && noVisibleNodeWithText(ORGANIZE_TITLE)
        }
        val searchGets = taskListGets().drop(listGetsBefore)
        assertTrue("search must issue a task list GET, got $searchGets", searchGets.isNotEmpty())
        assertTrue(
            "search GET must carry the trimmed query with page=1&pageSize=100: $searchGets",
            searchGets.any { it.query["search"]?.singleOrNull() == "设计任务页" && it.query["page"]?.singleOrNull() == "1" && it.query["pageSize"]?.singleOrNull() == "100" },
        )
        val reread = readerSearchTasks("设计任务页")
        assertEquals(1, reread.length())
        assertEquals(DESIGN_ID, reread.getJSONObject(0).getString("id"))

        // Empty-result boundary: an unmatched search shows the empty card, and
        // clearing the search reloads the full first page again.
        searchTasks("不存在的任务XYZ")
        awaitTextDisplayed("没有匹配的任务")
        assertEquals(0, readerSearchTasks("不存在的任务XYZ").length())
        searchTasks("")
        awaitTextDisplayed(DESIGN_TITLE)
        compose.onNodeWithText(ORGANIZE_TITLE).assertIsDisplayed()
    }

    @Test
    fun createTaskThroughDialogSavesAndRereadsSameTaskId() {
        openTasksSection()
        awaitTextDisplayed(DESIGN_TITLE)

        compose.onNodeWithText("新建").performClick()
        awaitDialogOpen()
        compose.onNodeWithText("新建任务").assertIsDisplayed()
        setDialogField(TITLE_FIELD, "新任务验收标题")
        setDialogField(DESCRIPTION_FIELD, "新任务描述内容")

        assertEquals("5", dialogFieldText(PRIORITY_FIELD))
        setDialogField(PRIORITY_FIELD, "10")
        compose.onNodeWithText("保存").performClick()
        awaitTextDisplayed("优先级需为 1-9")
        assertEquals("invalid priority must not trigger a POST", 0, taskCreatePosts().size)
        assertEquals("10", dialogFieldText(PRIORITY_FIELD))
        setDialogField(PRIORITY_FIELD, "1")
        selectTaskBook("工作任务本")
        compose.onNodeWithText("保存").performClick()

        awaitTextDisplayed("任务已创建")
        awaitNoDialog()
        val posts = taskCreatePosts()
        assertEquals(1, posts.size)
        val sent = JSONObject(posts.single().body)
        assertEquals("新任务验收标题", sent.getString("title"))
        assertEquals("新任务描述内容", sent.getString("description"))
        assertEquals(1, sent.getInt("priority"))
        assertEquals("NEEDS-ACTION", sent.getString("status"))
        assertEquals(BOOK_A, sent.getString("taskBookId"))

        // The page re-reads the list after the POST; searching the new title
        // isolates the server-returned card, and an independent reader sees
        // the same task id and fields the POST created.
        val created = readerSearchTasks("新任务验收标题")
        assertEquals(1, created.length())
        val createdRow = created.getJSONObject(0)
        assertEquals("新任务验收标题", createdRow.getString("title"))
        assertEquals("新任务描述内容", createdRow.getString("description"))
        assertEquals(1, createdRow.getInt("priority"))
        assertEquals(BOOK_A, createdRow.getString("taskBookId"))
        assertEquals("NEEDS-ACTION", createdRow.getString("status"))

        searchTasks("新任务验收标题")
        awaitTextDisplayed("新任务验收标题")
        assertTrue(
            "a task list GET must follow the create POST",
            requestsSnapshot().dropWhile { it !== posts.single() }.drop(1)
                .any { it.method == "GET" && it.path == TASKS_PATH },
        )
    }

    @Test
    fun editTaskThroughDialogUpdatesFieldsAndBookAndRereadsSameIdAfterCancelBoundary() {
        openTasksSection()
        awaitTextDisplayed(DESIGN_TITLE)
        searchTasks(DESIGN_TITLE)
        awaitSearchGetIssued(DESIGN_TITLE)
        awaitUiCondition("search isolates the task being edited") {
            noVisibleNodeWithText(ORGANIZE_TITLE)
        }
        awaitTextDisplayed(DESIGN_TITLE)

        // Cancel boundary first: a modified draft can be abandoned through the
        // discard confirmation, the discarded edit is kept while deciding,
        // and no update request is ever sent for it.
        clickVisibleNodeWithText("编辑")
        awaitDialogOpen()
        assertEquals(DESIGN_TITLE, dialogFieldText(TITLE_FIELD))
        setDialogField(TITLE_FIELD, "不应保存的标题")
        compose.onNodeWithText("取消").performClick()
        awaitTextDisplayed("放弃未保存的任务修改？")
        compose.onNodeWithText("继续编辑").performClick()
        assertEquals("不应保存的标题", dialogFieldText(TITLE_FIELD))
        compose.onNodeWithText("取消").performClick()
        awaitTextDisplayed("放弃未保存的任务修改？")
        compose.onNodeWithText("放弃修改").performClick()
        awaitNoDialog()
        assertEquals("cancelled edit must not send an update", 0, taskPutsFor(DESIGN_ID).size)
        awaitTextDisplayed(DESIGN_TITLE)

        // Real edit: title, description and task book change, while
        // the server row keeps the same id, status and due value.
        clickVisibleNodeWithText("编辑")
        awaitDialogOpen()
        setDialogField(TITLE_FIELD, "设计任务页已修订")
        setDialogField(DESCRIPTION_FIELD, "修订后的设计说明")
        assertEquals("4", dialogFieldText(PRIORITY_FIELD))
        selectTaskBook("生活任务本")
        compose.onNodeWithText("保存").performClick()

        awaitTextDisplayed("任务已保存")
        awaitNoDialog()
        val puts = taskPutsFor(DESIGN_ID)
        assertEquals(1, puts.size)
        val sent = JSONObject(puts.single().body)
        assertEquals("设计任务页已修订", sent.getString("title"))
        assertEquals("修订后的设计说明", sent.getString("description"))
        assertEquals(4, sent.getInt("priority"))
        assertEquals(BOOK_B, sent.getString("taskBookId"))
        assertEquals("NEEDS-ACTION", sent.getString("status"))
        assertEquals(DESIGN_DUE, sent.getString("due"))

        val reread = readerSearchTasks("设计任务页已修订")
        assertEquals(1, reread.length())
        val row = reread.getJSONObject(0)
        assertEquals(DESIGN_ID, row.getString("id"))
        assertEquals("修订后的设计说明", row.getString("description"))
        assertEquals(4, row.getInt("priority"))
        assertEquals(BOOK_B, row.getString("taskBookId"))
        assertEquals(DESIGN_DUE, row.getString("due"))

        searchTasks("设计任务页已修订")
        awaitTextDisplayed("设计任务页已修订")
        compose.onNodeWithText("修订后的设计说明", substring = true).assertIsDisplayed()
        assertTrue(
            "a task list GET must follow the update PUT",
            requestsSnapshot().dropWhile { it !== puts.single() }.drop(1)
                .any { it.method == "GET" && it.path == TASKS_PATH },
        )
    }

    @Test
    fun priorityOnlyEditSendsPriorityNineAndRereadsTheSameTask() {
        openTasksSection()
        awaitTextDisplayed(DESIGN_TITLE)
        searchTasks(DESIGN_TITLE)
        awaitUiCondition("search isolates the task being edited") {
            noVisibleNodeWithText(ORGANIZE_TITLE) && nodeCountWithText("共 1 项", substring = true) > 0
        }
        clickVisibleNodeWithText("编辑")
        awaitDialogOpen()
        assertEquals("4", dialogFieldText(PRIORITY_FIELD))
        setDialogField(PRIORITY_FIELD, "9")
        compose.onNodeWithText("保存").performClick()

        awaitTextDisplayed("任务已保存")
        awaitNoDialog()
        val sent = JSONObject(taskPutsFor(DESIGN_ID).single().body)
        assertEquals(1, sent.length())
        assertEquals(9, sent.getInt("priority"))
        val row = readerSearchTasks(DESIGN_TITLE).getJSONObject(0)
        assertEquals(DESIGN_ID, row.getString("id"))
        assertEquals(9, row.getInt("priority"))
        assertEquals(DESIGN_DUE, row.getString("due"))
        assertEquals("NEEDS-ACTION", row.getString("status"))
        clickVisibleNodeWithText("编辑")
        awaitDialogOpen()
        assertEquals("9", dialogFieldText(PRIORITY_FIELD))
    }

    @Test
    fun completeAndReopenTaskRoundTripThroughServerStatusUpdates() {
        openTasksSection()
        awaitTextDisplayed(DESIGN_TITLE)
        searchTasks(DESIGN_TITLE)
        awaitSearchGetIssued(DESIGN_TITLE)
        awaitUiCondition("search isolates the task being completed") {
            nodeCountWithText("共 1 项", substring = true) > 0 && noVisibleNodeWithText(ORGANIZE_TITLE)
        }
        awaitTextDisplayed(DESIGN_TITLE)

        clickVisibleNodeWithText("完成")
        awaitTextDisplayed("任务已完成")
        awaitTextDisplayed("没有匹配的任务")
        compose.onNodeWithTag("native-task-status-all").performClick()
        awaitTextDisplayed("COMPLETED")
        assertVisibleNodeWithText("重新打开")
        var put = JSONObject(taskPutsFor(DESIGN_ID).single().body)
        assertEquals("COMPLETED", put.getString("status"))
        assertEquals(100, put.getInt("percentComplete"))
        assertEquals(DESIGN_TITLE, put.getString("title"))
        assertEquals(BOOK_A, put.getString("taskBookId"))
        var row = readerSearchTasks(DESIGN_TITLE).getJSONObject(0)
        assertEquals(DESIGN_ID, row.getString("id"))
        assertEquals("COMPLETED", row.getString("status"))
        assertEquals(100, row.getInt("percentComplete"))

        clickVisibleNodeWithText("重新打开")
        awaitTextDisplayed("任务已重新打开")
        awaitTextDisplayed("NEEDS-ACTION")
        assertVisibleNodeWithText("完成")
        val puts = taskPutsFor(DESIGN_ID)
        assertEquals(2, puts.size)
        put = JSONObject(puts[1].body)
        assertEquals("NEEDS-ACTION", put.getString("status"))
        assertEquals(0, put.getInt("percentComplete"))
        row = readerSearchTasks(DESIGN_TITLE).getJSONObject(0)
        assertEquals(DESIGN_ID, row.getString("id"))
        assertEquals("NEEDS-ACTION", row.getString("status"))
        assertEquals(0, row.getInt("percentComplete"))
        assertTrue(
            "a task list GET must follow each status PUT",
            requestsSnapshot().dropWhile { it !== puts[1] }.drop(1)
                .any { it.method == "GET" && it.path == TASKS_PATH },
        )
    }

    @Test
    fun timerStartPauseResumeStopSubmitSegmentsForSameTaskId() {
        openTasksSection()
        awaitTextDisplayed(DESIGN_TITLE)
        searchTasks(DESIGN_TITLE)
        awaitSearchGetIssued(DESIGN_TITLE)
        awaitUiCondition("search isolates the timed task") {
            nodeCountWithText("共 1 项", substring = true) > 0 && noVisibleNodeWithText(ORGANIZE_TITLE)
        }
        awaitTextDisplayed(DESIGN_TITLE)
        awaitSingleContentButton("开始计时")

        clickSingleContentButton("开始计时")
        awaitTextDisplayed("任务计时已开始")
        var segment = timerResponseData(timerPostsFor(DESIGN_ID)[0])
        assertEquals(DESIGN_ID, segment.getString("taskId"))
        assertEquals("running", segment.getString("status"))
        assertTrue(segment.getString("id").isNotBlank())
        val firstRunningSegmentId = segment.getString("id")
        var timer = readerTimerState(DESIGN_ID)
        assertEquals(DESIGN_ID, timer.getString("taskId"))
        assertEquals(firstRunningSegmentId, timer.getString("runningSegmentId"))
        assertEquals(1, timer.getInt("segmentCount"))

        clickSingleContentButton("暂停计时")
        awaitTextDisplayed("任务计时已暂停")
        segment = timerResponseData(timerPostsFor(DESIGN_ID)[1])
        assertEquals(DESIGN_ID, segment.getString("taskId"))
        assertEquals("paused", segment.getString("status"))
        assertFalse(segment.isNull("endsAt"))
        timer = readerTimerState(DESIGN_ID)
        assertTrue("pausing must clear the running segment", timer.isNull("runningSegmentId"))
        assertEquals(1_800L, timer.getLong("accumulatedSeconds"))

        clickSingleContentButton("开始计时")
        awaitTextDisplayed("任务计时已开始")
        segment = timerResponseData(timerPostsFor(DESIGN_ID)[2])
        assertEquals("running", segment.getString("status"))
        assertTrue(segment.getString("id") != firstRunningSegmentId)
        timer = readerTimerState(DESIGN_ID)
        assertEquals(segment.getString("id"), timer.getString("runningSegmentId"))
        assertEquals(2, timer.getInt("segmentCount"))

        clickSingleContentButton("结束计时")
        awaitTextDisplayed("任务计时已结束")
        segment = timerResponseData(timerPostsFor(DESIGN_ID)[3])
        assertEquals(DESIGN_ID, segment.getString("taskId"))
        assertEquals("stopped", segment.getString("status"))
        timer = readerTimerState(DESIGN_ID)
        assertTrue("stopping must clear the running segment", timer.isNull("runningSegmentId"))
        assertEquals(2, timer.getInt("segmentCount"))
        assertEquals(2_700L, timer.getLong("accumulatedSeconds"))

        assertEquals(
            listOf("start", "pause", "start", "stop"),
            timerPostsFor(DESIGN_ID).map { it.path.substringAfterLast('/') },
        )
    }

    @Test
    fun taskListReadFailureKeepsSearchInputAndPreviousListAndRetrySucceeds() {
        openTasksSection()
        awaitTextDisplayed(DESIGN_TITLE)
        compose.onNodeWithText(ORGANIZE_TITLE).assertIsDisplayed()

        // Clear any leftover query first so the armed fault is consumed by
        // the typed search read itself, not by a clearance read.
        searchTasks("")
        failNextTaskListRead.set(true)
        typeSearch("设计任务页")
        awaitTextDisplayed("合成列表读取故障", substring = true)

        // The failed same-layer read neither clears the typed search nor the
        // previously loaded list.
        assertEquals("设计任务页", searchFieldText())
        compose.onNodeWithText(ORGANIZE_TITLE).assertIsDisplayed()
        assertEquals(1, readerSearchTasks("设计任务页").length())

        // The search field's own action retries the same query in place.
        compose.onNodeWithContentDescription("搜索").performClick()
        awaitUiCondition("retry search shows only the matching task") {
            nodeCountWithText(DESIGN_TITLE) > 0 &&
                nodeCountWithText("共 1 项", substring = true) > 0 &&
                noVisibleNodeWithText(ORGANIZE_TITLE) &&
                noVisibleNodeWithText("合成列表读取故障", substring = true)
        }
        assertVisibleNodeWithText(DESIGN_TITLE)
        val searchGets = taskListGets().filter { it.query["search"]?.singleOrNull() == "设计任务页" }
        assertTrue("the faulted read and its retry must both use the same search: $searchGets", searchGets.size >= 2)
    }

    @Test
    fun taskSaveFailureKeepsDraftInputAndRetrySucceeds() {
        openTasksSection()
        awaitTextDisplayed(DESIGN_TITLE)

        compose.onNodeWithText("新建").performClick()
        awaitDialogOpen()
        setDialogField(TITLE_FIELD, "重试后保存的任务")
        setDialogField(DESCRIPTION_FIELD, "故障恢复描述")
        setDialogField(PRIORITY_FIELD, "4")
        selectTaskBook("生活任务本")

        failNextSave.set(true)
        compose.onNodeWithText("保存").performClick()
        awaitTextDisplayed("合成保存故障", substring = true)

        // The draft survives the failed save untouched and nothing was stored.
        assertEquals("重试后保存的任务", dialogFieldText(TITLE_FIELD))
        assertEquals("故障恢复描述", dialogFieldText(DESCRIPTION_FIELD))
        assertEquals("4", dialogFieldText(PRIORITY_FIELD))
        assertEquals(0, readerSearchTasks("重试后保存的任务").length())
        assertEquals(1, taskCreatePosts().size)

        compose.onNodeWithText("保存").performClick()
        awaitTextDisplayed("任务已创建")
        awaitNoDialog()
        assertEquals(2, taskCreatePosts().size)
        val retried = JSONObject(taskCreatePosts()[1].body)
        assertEquals("重试后保存的任务", retried.getString("title"))
        assertEquals("故障恢复描述", retried.getString("description"))
        assertEquals(4, retried.getInt("priority"))
        assertEquals(BOOK_B, retried.getString("taskBookId"))
        val stored = readerSearchTasks("重试后保存的任务")
        assertEquals(1, stored.length())
        assertEquals("故障恢复描述", stored.getJSONObject(0).getString("description"))

        searchTasks("重试后保存的任务")
        awaitTextDisplayed("重试后保存的任务")
    }

    @Test
    fun taskBooksReadFailureIsReportedBesideLoadedTasksAndClearsOnReload() {
        failTaskBooks.set(true)
        openTasksSection()
        awaitTextDisplayed(DESIGN_TITLE)
        awaitTextDisplayed("合成任务本读取故障", substring = true)
        compose.onNodeWithText("任务本 0 个", substring = true).assertIsDisplayed()

        // Same-layer retry through the header refresh reloads the books.
        failTaskBooks.set(false)
        compose.onNodeWithContentDescription("刷新").performClick()
        awaitUiCondition("task books reload clears the books error") {
            nodeCountWithText("任务本 2 个", substring = true) > 0 &&
                noVisibleNodeWithText("合成任务本读取故障", substring = true)
        }
        compose.onNodeWithText("任务本 2 个", substring = true).assertIsDisplayed()
        assertTrue(
            "the initial faulted books read and its refresh retry must both be recorded",
            requestsSnapshot().count { it.method == "GET" && it.path == TASK_BOOKS_PATH } >= 2,
        )
    }

    @Test
    fun taskListLoadsMoreWithSameFiltersAndDisplaysTheNextPage() {
        seedBulkTasks(201)
        openTasksSection()
        searchTasks("批量任务")
        awaitTextDisplayed("共 201 项，已加载 100 项", substring = true)
        compose.onNodeWithText("批量任务001").assertIsDisplayed()
        assertTrue(
            "the next page must not be prefetched",
            taskListGets().none { it.query["page"] == listOf("2") },
        )
        compose.onNodeWithTag("native-task-status-${NativeTaskStatusFilter.IN_PROCESS}").performClick()
        awaitUiCondition("first page reloads with the selected status filter") {
            taskListGets().any {
                it.query["search"] == listOf("批量任务") &&
                    it.query["status"] == listOf(NativeTaskStatusFilter.NEEDS_ACTION) &&
                    it.query["page"] == listOf("1") && it.responseBody.isNotBlank()
            } && noVisibleNodeWithText("上次结果", substring = true) && noVisibleNodeWithText("正在读取服务端…")
        }
        awaitTextDisplayed("共 201 项，已加载 100 项", substring = true)

        compose.onNodeWithTag("native-task-list").performScrollToNode(hasTestTag("native-task-load-more"))
        compose.onNodeWithTag("native-task-load-more").performClick()
        compose.onNodeWithTag("native-task-list").performScrollToKey("task-summary")
        awaitTextDisplayed("共 201 项，已加载 200 项", substring = true)
        val listGets = taskListGets().filter {
            it.query["search"] == listOf("批量任务") &&
                it.query["status"] == listOf(NativeTaskStatusFilter.NEEDS_ACTION)
        }
        val firstPageRequest = listGets.single { it.query["page"] == listOf("1") }
        val secondPageRequest = listGets.single { it.query["page"] == listOf("2") }
        assertEquals(
            firstPageRequest.query.filterKeys { it != "page" },
            secondPageRequest.query.filterKeys { it != "page" },
        )
        assertEquals(listOf("100"), firstPageRequest.query["pageSize"])
        assertTrue(listGets.none { it.query["page"] == listOf("3") })

        failNextTaskListRead.set(true)
        compose.onNodeWithContentDescription("刷新").performClick()
        awaitTextDisplayed("读取任务：合成列表读取故障", substring = true)

        compose.onNodeWithTag("native-task-list").performScrollToNode(hasTestTag("native-task-load-more"))
        compose.onNodeWithTag("native-task-load-more").performClick()
        compose.onNodeWithTag("native-task-list").performScrollToKey("task-summary")
        awaitTextDisplayed("共 201 项，已加载 201 项", substring = true)
        val thirdPageRequest = taskListGets().single {
            it.query["search"] == listOf("批量任务") &&
                it.query["status"] == listOf(NativeTaskStatusFilter.NEEDS_ACTION) &&
                it.query["page"] == listOf("3")
        }
        assertEquals(listOf("100"), thirdPageRequest.query["pageSize"])
        compose.onNodeWithTag("native-task-list").performScrollToKey("bulk-task-201")
        compose.onNodeWithText("批量任务201").assertIsDisplayed()
        compose.onNodeWithTag("native-task-list").performScrollToKey("task-summary")
        compose.onNodeWithText("共 201 项，已加载 201 项", substring = true).assertIsDisplayed()
    }

    @Test
    fun shrinkingTaskListDuringPaginationReloadsVisibleRangeWithoutStaleRows() {
        seedBulkTasks(201)
        openTasksSection()
        searchTasks("批量任务")
        awaitTextDisplayed("共 201 项，已加载 100 项", substring = true)

        shrinkTaskListOnNextRead.set(90)
        compose.onNodeWithTag("native-task-list").performScrollToNode(hasTestTag("native-task-load-more"))
        compose.onNodeWithTag("native-task-load-more").performClick()

        compose.onNodeWithTag("native-task-list").performScrollToKey("task-summary")
        awaitTextDisplayed("共 90 项，已加载 90 项", substring = true)
        compose.onAllNodesWithTag("native-task-load-more").assertCountEquals(0)
        assertTrue(
            "the invalidated second-page request must be followed by a fresh first-page read",
            taskListGets().takeLast(2).map { it.query["page"]?.singleOrNull() } == listOf("2", "1"),
        )
    }

    @Test
    fun taskLoadMoreFailureRetainsFirstPageAndRetryAppendsNextPage() {
        seedBulkTasks(201)
        openTasksSection()
        searchTasks("批量任务")
        awaitTextDisplayed("共 201 项，已加载 100 项", substring = true)
        compose.onNodeWithTag("native-task-status-${NativeTaskStatusFilter.IN_PROCESS}").performClick()
        awaitUiCondition("first page reloads with the selected status filter") {
            taskListGets().any {
                it.query["search"] == listOf("批量任务") &&
                    it.query["status"] == listOf(NativeTaskStatusFilter.NEEDS_ACTION) &&
                    it.query["page"] == listOf("1") && it.responseBody.isNotBlank()
            } && noVisibleNodeWithText("上次结果", substring = true) && noVisibleNodeWithText("正在读取服务端…")
        }
        awaitTextDisplayed("共 201 项，已加载 100 项", substring = true)
        failTaskPageNumber.set(2)

        compose.onNodeWithTag("native-task-list").performScrollToNode(hasTestTag("native-task-load-more"))
        compose.onNodeWithTag("native-task-load-more").performClick()
        awaitTextDisplayed("加载更多失败：读取任务：合成第 2 页读取故障")
        compose.onNodeWithTag("native-task-list").performScrollToKey("task-summary")
        awaitTextDisplayed("已加载 100 项", substring = true)
        compose.onNodeWithTag("native-task-list").performScrollToKey("bulk-task-001")
        compose.onNodeWithText("批量任务001").assertIsDisplayed()
        compose.onNodeWithTag("native-task-list").performScrollToNode(hasTestTag("native-task-load-more-retry"))

        compose.onNodeWithTag("native-task-load-more-retry").performClick()
        compose.onNodeWithTag("native-task-list").performScrollToKey("task-summary")
        awaitTextDisplayed("共 201 项，已加载 200 项", substring = true)
        assertTrue(
            "retry must request the same search, status and page",
            taskListGets().count {
                it.query["search"] == listOf("批量任务") &&
                    it.query["status"] == listOf(NativeTaskStatusFilter.NEEDS_ACTION) &&
                    it.query["page"] == listOf("2")
            } >= 2,
        )
        compose.onNodeWithTag("native-task-list").performScrollToNode(hasTestTag("native-task-load-more"))
        compose.onNodeWithTag("native-task-load-more").performClick()
        compose.onNodeWithTag("native-task-list").performScrollToKey("task-summary")
        awaitTextDisplayed("共 201 项，已加载 201 项", substring = true)
        assertTrue(
            "the last partial page must be requested after the retry",
            taskListGets().any {
                it.query["search"] == listOf("批量任务") &&
                    it.query["status"] == listOf(NativeTaskStatusFilter.NEEDS_ACTION) &&
                    it.query["page"] == listOf("3")
            },
        )
    }

    // ---- page driving helpers -------------------------------------------------

    private fun awaitCondition(
        description: String,
        timeoutMs: Long = 20_000,
        condition: () -> Boolean,
    ) = compose.awaitCondition(description, timeoutMs, condition)

    private fun awaitTextDisplayed(text: String, substring: Boolean = false) =
        compose.awaitTextDisplayed(text, substring)

    private fun awaitDialogOpen() = compose.awaitDialogOpen()

    private fun awaitNoDialog() = compose.awaitNoDialog()

    private fun selectTaskBook(name: String) {
        val bookId = when (name) {
            "工作任务本" -> BOOK_A
            "生活任务本" -> BOOK_B
            else -> error("unknown synthetic task book: $name")
        }
        val tag = "task-book-$bookId"
        compose.onNodeWithTag("native-task-editor-content")
            .performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag("task-book-row")
            .performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
        awaitCondition("task book $name selected") {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Selected) == true
            }
        }
    }

    private fun setDialogField(fieldIndexByTop: Int, value: String) =
        compose.setDialogField(fieldIndexByTop, value)

    private fun dialogFieldText(fieldIndexByTop: Int): String =
        compose.dialogFieldText(fieldIndexByTop)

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

    private fun searchTasks(text: String) {
        // Repo-proven driving for this field shape (NoteA03/A10): clear with
        // replacement, then type. Replacement with a non-empty value does not
        // reliably land on the merged OutlinedTextField node.
        val field = compose.onNodeWithTag("native-task-search")
        field.performTextReplacement("")
        if (text.isNotEmpty()) field.performTextInput(text)
    }

    private fun typeSearch(text: String) {
        compose.onNodeWithTag("native-task-search").performTextInput(text)
    }

    private fun searchFieldText(): String {
        val node = compose.onNodeWithTag("native-task-search").fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text
            ?: node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text.orEmpty()
    }

    private fun awaitSearchGetIssued(text: String) {
        // The request must not only arrive; the synthetic service must also
        // have produced its filtered response body.
        val deadline = System.currentTimeMillis() + 15_000
        fun matching() = taskListGets().lastOrNull {
            it.query["search"]?.singleOrNull() == text && it.responseBody.isNotBlank()
        }
        var found = matching()
        while (found == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
            found = matching()
        }
        assertTrue(
            "expected a responded task list GET with search='$text', actual GETs: ${recordedGetsDump()}",
            found != null,
        )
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

    private fun assertVisibleNodeWithText(text: String) {
        assertTrue("expected a displayed node with text '$text'", displayedTextIndexes(text).isNotEmpty())
    }

    private fun clickVisibleNodeWithText(text: String) {
        val indexes = displayedTextIndexes(text)
        assertTrue("expected a displayed node with text '$text'", indexes.isNotEmpty())
        compose.onAllNodesWithText(text)[indexes.first()].performClick()
    }

    private fun awaitUiCondition(description: String, probe: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!probe() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }
        assertTrue("$description | ${uiProbeDump()} | ${recordedGetsDump()}", probe())
    }

    private fun uiProbeDump(): String =
        "design=${nodeCountWithText(DESIGN_TITLE)}" +
            " organize=${nodeCountWithText(ORGANIZE_TITLE)}" +
            " summaryOne=${nodeCountWithText("共 1 项", substring = true)}" +
            " listFault=${nodeCountWithText("合成列表读取故障", substring = true)}" +
            " booksFault=${nodeCountWithText("合成任务本读取故障", substring = true)}" +
            " books2=${nodeCountWithText("任务本 2 个", substring = true)}" +
            " ghostOrganize=${ghostProbeDump(ORGANIZE_TITLE, substring = false)}" +
            " ghostBooksError=${ghostProbeDump("合成任务本读取故障", substring = true)}"

    private fun ghostProbeDump(text: String, substring: Boolean): String {
        val nodes = compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes()
        if (nodes.isEmpty()) return "none"
        val node = nodes.first()
        val displayed = runCatching {
            compose.onAllNodesWithText(text, substring = substring)[0].assertIsDisplayed()
            "displayed"
        }.getOrElse { "notDisplayed" }
        return "bounds=${node.boundsInRoot} $displayed"
    }

    private fun recordedGetsDump(): String =
        taskListGets().takeLast(4).joinToString(" | ") {
            "${it.method} ${it.path} q=${it.query} resp=${it.responseBody.take(160)}"
        }

    private fun displayedContentButtonIndexes(description: String): List<Int> {
        val count = compose.onAllNodes(hasContentDescription(description)).fetchSemanticsNodes().size
        return (0 until count).filter { index ->
            runCatching {
                compose.onAllNodes(hasContentDescription(description))[index].assertIsDisplayed()
            }.isSuccess
        }
    }

    private fun awaitSingleContentButton(description: String) {
        awaitCondition("single displayed $description button after filtering") {
            displayedContentButtonIndexes(description).size == 1
        }
    }

    private fun clickSingleContentButton(description: String) {
        val indexes = displayedContentButtonIndexes(description)
        assertEquals("expected exactly one displayed '$description' button", 1, indexes.size)
        compose.onAllNodes(hasContentDescription(description))[indexes.first()].performClick()
    }

    // ---- recorded request views ----------------------------------------------

    private fun requestsSnapshot(): List<Recorded> =
        synchronized(requests) { requests.filter { !it.isReader } }

    private fun taskListGets(): List<Recorded> =
        requestsSnapshot().filter { it.method == "GET" && it.path == TASKS_PATH }

    private fun taskCreatePosts(): List<Recorded> =
        requestsSnapshot().filter { it.method == "POST" && it.path == TASKS_PATH }

    private fun taskPutsFor(id: String): List<Recorded> =
        requestsSnapshot().filter { it.method == "PUT" && it.path == "$TASKS_PATH/$id" }

    private fun timerPostsFor(id: String): List<Recorded> =
        requestsSnapshot().filter {
            it.method == "POST" && it.path.startsWith("$TASKS_PATH/$id/timer/")
        }

    private fun timerResponseData(recorded: Recorded): JSONObject =
        JSONObject(recorded.responseBody).getJSONObject("data")

    // ---- independent reader against the same synthetic store ------------------

    private fun readerGet(path: String): JSONObject {
        val url = mockBaseUrl.removeSuffix("/") + "/" + path.removePrefix("/")
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $SYNTHETIC_ACCESS_TOKEN")
            .header("X-L04-Reader", "1")
            .get()
            .build()
        return readerHttp.newCall(request).execute().use { response ->
            val body = requireNotNull(response.body) { "empty synthetic response for $path" }.string()
            assertEquals("synthetic GET $path must succeed: $body", 200, response.code)
            JSONObject(body).also { envelope ->
                assertEquals("synthetic GET $path envelope code: $body", 0, envelope.getInt("code"))
            }
        }
    }

    private fun readerSearchTasks(search: String): JSONArray {
        val encoded = java.net.URLEncoder.encode(search, Charsets.UTF_8.name())
        return readerGet("calendar/tasks?search=$encoded&page=1&pageSize=100")
            .getJSONObject("data")
            .getJSONArray("items")
    }

    private fun readerTimerState(taskId: String): JSONObject =
        readerGet("calendar/tasks/$taskId/timer").getJSONObject("data")

    // ---- synthetic service -----------------------------------------------------

    private fun seedDefaultTasks() {
        synchronized(storeLock) {
            tasks.clear()
            timers.clear()
            tasks += FakeTask(
                id = DESIGN_ID, title = DESIGN_TITLE, description = "设计说明：任务页布局",
                priority = 4, status = "NEEDS-ACTION", percentComplete = 0,
                taskBookId = BOOK_A, due = DESIGN_DUE, dtStart = null, sortOrder = 0,
            )
            tasks += FakeTask(
                id = ORGANIZE_ID, title = ORGANIZE_TITLE, description = "整理归档资料清单",
                priority = 2, status = "NEEDS-ACTION", percentComplete = 0,
                taskBookId = BOOK_B, due = null, dtStart = null, sortOrder = 1,
            )
        }
    }

    private fun seedBulkTasks(count: Int) {
        synchronized(storeLock) {
            tasks.clear()
            timers.clear()
            for (index in 1..count) {
                val suffix = index.toString().padStart(3, '0')
                tasks += FakeTask(
                    id = "bulk-task-$suffix", title = "批量任务$suffix", description = null,
                    priority = 3, status = "NEEDS-ACTION", percentComplete = 0,
                    taskBookId = null, due = null, dtStart = null, sortOrder = index - 1,
                )
            }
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
            isReader = request.getHeader("X-L04-Reader") == "1",
        )
        synchronized(requests) { requests += recorded }
        val envelope = synchronized(storeLock) { dispatchLocked(method, path, query, body) }
        recorded.responseBody = envelope.body
        return jsonResponse(envelope.status, envelope.body)
    }

    private fun dispatchLocked(
        method: String,
        path: String,
        query: Map<String, List<String>>,
        body: String,
    ): Envelope = when {
        method == "GET" && path == TASKS_PATH -> {
            if (failNextTaskListRead.compareAndSet(true, false)) {
                envelopeError(50301, "合成列表读取故障")
            } else if (failTaskPage(query)) {
                envelopeError(50302, "合成第 2 页读取故障")
            } else {
                val targetCount = shrinkTaskListOnNextRead.getAndSet(0)
                if (targetCount > 0) {
                    while (tasks.size > targetCount) tasks.removeAt(tasks.lastIndex)
                }
                envelopeOk(tasksPage(query))
            }
        }
        method == "POST" && path == TASKS_PATH -> {
            if (failNextSave.compareAndSet(true, false)) {
                envelopeError(50001, "合成保存故障")
            } else {
                val created = createTaskFrom(JSONObject(body.ifBlank { "{}" }))
                envelopeOk(taskJson(created))
            }
        }
        method == "PUT" && path.startsWith("$TASKS_PATH/") && !path.contains("/timer/") -> {
            val id = path.substringAfterLast('/')
            val existing = tasks.firstOrNull { it.id == id }
            if (existing == null) {
                envelopeError(40401, "合成任务不存在")
            } else if (failNextSave.compareAndSet(true, false)) {
                envelopeError(50001, "合成保存故障")
            } else {
                updateTaskFrom(existing, JSONObject(body.ifBlank { "{}" }))
                envelopeOk(taskJson(existing))
            }
        }
        method == "GET" && path.startsWith("$TASKS_PATH/") && path.endsWith("/timer") -> {
            val id = path.removeSuffix("/timer").substringAfterLast('/')
            val timer = timers[id]
            if (timer == null || tasks.none { it.id == id }) {
                envelopeOk(emptyTimerJson(id))
            } else {
                envelopeOk(timerJson(id, timer))
            }
        }
        method == "POST" && path.startsWith("$TASKS_PATH/") && path.contains("/timer/") -> {
            val id = path.substringBefore("/timer/").substringAfterLast('/')
            val task = tasks.firstOrNull { it.id == id }
            if (task == null) {
                envelopeError(40401, "合成任务不存在")
            } else {
                envelopeOk(timerTransition(task, path.substringAfterLast('/')))
            }
        }
        method == "GET" && path == TASK_BOOKS_PATH -> {
            if (failTaskBooks.get()) {
                envelopeError(50302, "合成任务本读取故障")
            } else {
                val array = JSONArray()
                books.forEach { book ->
                    array.put(
                        JSONObject()
                            .put("id", book.id)
                            .put("name", book.name)
                            .put("kind", "taskBook")
                            .put("status", "active")
                    )
                }
                envelopeOk(array)
            }
        }
        method == "GET" && path == CALENDARS_PATH -> {
            val calendar = JSONObject()
                .put("id", "calendar-l04")
                .put("name", "合成日历")
                .put("color", "#2563EB")
                .put("kind", "calendar")
                .put("eventCount", 0)
                .put("isDefault", true)
                .put("canEdit", true)
            envelopeOk(JSONArray().put(calendar))
        }
        method == "GET" && path == EVENTS_PATH -> {
            val page = JSONObject()
                .put("items", JSONArray())
                .put("page", 1)
                .put("pageSize", 100)
                .put("totalCount", 0)
                .put("totalPages", 0)
            envelopeOk(page)
        }
        method == "GET" && path == MOBILE_SUMMARY_PATH -> {
            val summary = JSONObject()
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
            envelopeOk(summary)
        }
        else -> envelopeError(40400, "synthetic route not found: $method $path")
    }

    private fun tasksPage(query: Map<String, List<String>>): JSONObject {
        val search = query["search"]?.singleOrNull()?.trim().orEmpty()
        val statuses = query["status"].orEmpty().filter { it.isNotBlank() }.toSet()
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

    private fun failTaskPage(query: Map<String, List<String>>): Boolean {
        val page = query["page"]?.singleOrNull()?.toIntOrNull() ?: return false
        val failedPage = failTaskPageNumber.get()
        return failedPage != 0 && page == failedPage && failTaskPageNumber.compareAndSet(failedPage, 0)
    }

    private fun createTaskFrom(body: JSONObject): FakeTask {
        val seq = nextTaskSeq.incrementAndGet()
        val id = "22222222-2222-4222-8222-${seq.toString().padStart(12, '0')}"
        val task = FakeTask(
            id = id,
            title = body.optString("title"),
            description = body.optNullableString("description"),
            priority = if (body.has("priority")) body.optInt("priority", 3) else 3,
            status = body.optString("status", "NEEDS-ACTION").ifBlank { "NEEDS-ACTION" },
            percentComplete = if (body.has("percentComplete") && !body.isNull("percentComplete")) {
                body.optInt("percentComplete")
            } else {
                0
            },
            taskBookId = body.optNullableString("taskBookId"),
            due = body.optNullableString("due"),
            dtStart = body.optNullableString("dtStart"),
            sortOrder = tasks.size,
        )
        tasks += task
        return task
    }

    private fun updateTaskFrom(task: FakeTask, body: JSONObject) {
        if (body.has("title")) task.title = body.optString("title")
        if (body.has("description")) task.description = body.optNullableString("description")
        if (body.has("priority") && !body.isNull("priority")) task.priority = body.optInt("priority")
        if (body.has("status")) task.status = body.optString("status", task.status)
        if (body.has("percentComplete")) {
            task.percentComplete = if (body.isNull("percentComplete")) null else body.optInt("percentComplete")
        }
        if (body.has("taskBookId")) task.taskBookId = body.optNullableString("taskBookId")
        if (body.has("due")) task.due = body.optNullableString("due")
        if (body.has("dtStart")) task.dtStart = body.optNullableString("dtStart")
    }

    private fun timerTransition(task: FakeTask, action: String): JSONObject {
        val timer = timers.getOrPut(task.id) { FakeTimer() }
        when (action) {
            "start" -> {
                if (timer.runningSegmentId == null) {
                    timer.segmentCount += 1
                    timer.runningSegmentId = segmentId(task.id, timer.segmentCount)
                    timer.runningSince = TIMER_START
                    timer.lastSegmentId = timer.runningSegmentId
                }
                timer.lastStatus = "running"
                timer.endsAt = null
            }
            "pause" -> {
                if (timer.runningSegmentId != null) {
                    timer.accumulatedSeconds += 1_800L
                    if (timer.lastSegmentId == null) timer.lastSegmentId = timer.runningSegmentId
                    timer.runningSegmentId = null
                    timer.runningSince = null
                }
                timer.lastStatus = "paused"
                timer.endsAt = TIMER_END
            }
            "stop" -> {
                if (timer.runningSegmentId != null) {
                    timer.accumulatedSeconds += 900L
                    if (timer.lastSegmentId == null) timer.lastSegmentId = timer.runningSegmentId
                    timer.runningSegmentId = null
                    timer.runningSince = null
                }
                timer.lastStatus = "stopped"
                timer.endsAt = TIMER_END
            }
            else -> timer.lastStatus = action
        }
        return segmentJson(task, timer)
    }

    private fun segmentId(taskId: String, count: Int): String =
        "segment-${taskId.takeLast(4)}-$count"

    private fun segmentJson(task: FakeTask, timer: FakeTimer): JSONObject = JSONObject()
        .put("id", timer.lastSegmentId ?: segmentId(task.id, timer.segmentCount.coerceAtLeast(1)))
        .put("taskId", task.id)
        .put("taskTitle", task.title)
        .put("source", "synthetic-l04")
        .put("startsAt", TIMER_START)
        .put("endsAt", timer.endsAt ?: JSONObject.NULL)
        .put("status", timer.lastStatus)
        .put("confirmationId", JSONObject.NULL)
        .put("planningReason", JSONObject.NULL)

    private fun timerJson(taskId: String, timer: FakeTimer): JSONObject = JSONObject()
        .put("taskId", taskId)
        .put("taskStatus", tasks.firstOrNull { it.id == taskId }?.status.orEmpty())
        .put("runningSegmentId", timer.runningSegmentId ?: JSONObject.NULL)
        .put("runningSince", timer.runningSince ?: JSONObject.NULL)
        .put("accumulatedSeconds", timer.accumulatedSeconds)
        .put("segmentCount", timer.segmentCount)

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

    private fun envelopeError(code: Int, message: String): Envelope {
        val envelope = JSONObject()
            .put("code", code)
            .put("message", message)
            .put("timestamp", TIMESTAMP)
            .put("data", JSONObject.NULL)
        return Envelope(status = 200, body = envelope.toString())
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

    private class FakeTimer(
        var segmentCount: Int = 0,
        var accumulatedSeconds: Long = 0,
        var runningSegmentId: String? = null,
        var runningSince: String? = null,
        var lastSegmentId: String? = null,
        var lastStatus: String = "idle",
        var endsAt: String? = null,
    )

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

    private fun JSONObject.optNullableString(field: String): String? =
        if (!has(field) || isNull(field)) null else optString(field).takeIf { it.isNotEmpty() }

    private companion object {
        const val OWNER_ID = "a0000000-0000-4000-8000-000000000104"
        const val SYNTHETIC_ACCESS_TOKEN = "l04-synthetic-access"
        const val TIMESTAMP = "2026-12-15T00:00:00Z"
        const val TIMER_START = "2026-12-15T08:00:00Z"
        const val TIMER_END = "2026-12-15T08:30:00Z"
        const val TASKS_PATH = "/api/v1/calendar/tasks"
        const val TASK_BOOKS_PATH = "/api/v1/calendar/task-books"
        const val CALENDARS_PATH = "/api/v1/calendar/calendars"
        const val EVENTS_PATH = "/api/v1/calendar/events"
        const val MOBILE_SUMMARY_PATH = "/api/v1/mobile/summary"
        const val BOOK_A = "taskbook-a-0004"
        const val BOOK_B = "taskbook-b-0004"
        const val DESIGN_ID = "11111111-1111-4111-8111-111111111101"
        const val DESIGN_TITLE = "设计任务页"
        const val DESIGN_DUE = "2026-12-20T09:00:00Z"
        const val ORGANIZE_ID = "11111111-1111-4111-8111-111111111102"
        const val ORGANIZE_TITLE = "整理资料"
        const val TITLE_FIELD = 0
        const val DESCRIPTION_FIELD = 1
        const val PRIORITY_FIELD = 2
    }
}

/**
 * Formal isolated-service timer readback. The base class signs the device in
 * against the isolated calendar QA host and opens the real workbench; this
 * case then creates a task through the formal dialog, drives start/pause/
 * resume/stop from the task card, and independently reads the submitted timer
 * state from the same isolated service after every step. Without the QA host
 * argument the inherited rule skips the case, leaving the formal-service
 * evidence NOT-VERIFIED rather than fabricated.
 */
@RunWith(AndroidJUnit4::class)
class L04TasksIsolatedTimerAcceptanceTest : L05CalendarDeviceTest() {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    private val apiBaseUrl: okhttp3.HttpUrl
        get() = PimServerEndpoints.from(
            requireNotNull(InstrumentationRegistry.getArguments().getString("calendarQaApi"))
        ).apiBaseUrl
    private var readerToken: String? = null

    @Test
    fun isolatedServiceTimerStateReadbackAfterUiStartPauseResumeStop() {
        val title = "L04计时任务${(System.nanoTime() % 100_000).toString().padStart(5, '0')}"

        click("native-workbench-tasks")
        awaitTextDisplayed(title, present = false)
        compose.onNodeWithText("新建").performClick()
        awaitDialogOpen()
        setDialogField(0, title)
        compose.onNodeWithText("保存").performClick()
        awaitNoDialog()
        awaitTextDisplayed("任务已创建")

        val created = readerSearchTasks(title).single { it.getString("title") == title }
        val taskId = created.getString("id")
        assertTrue(taskId.isNotBlank())

        compose.onNodeWithTag("native-task-search").performTextReplacement(title)
        awaitTextDisplayed(title)
        awaitCondition("single isolated task card") {
            compose.onAllNodes(hasContentDescription("开始计时")).fetchSemanticsNodes().size == 1
        }

        compose.onAllNodes(hasContentDescription("开始计时"))[0].performClick()
        awaitTextDisplayed("任务计时已开始")
        var timer = readerTimerState(taskId)
        assertEquals(taskId, timer.getString("taskId"))
        assertTrue("isolated service must report a running segment", timerRunningSegmentId(timer).isNotBlank())

        compose.onAllNodes(hasContentDescription("暂停计时"))[0].performClick()
        awaitTextDisplayed("任务计时已暂停")
        timer = readerTimerState(taskId)
        assertEquals("", timerRunningSegmentId(timer))

        compose.onAllNodes(hasContentDescription("开始计时"))[0].performClick()
        awaitTextDisplayed("任务计时已开始")
        timer = readerTimerState(taskId)
        assertTrue(timerRunningSegmentId(timer).isNotBlank())

        compose.onAllNodes(hasContentDescription("结束计时"))[0].performClick()
        awaitTextDisplayed("任务计时已结束")
        timer = readerTimerState(taskId)
        assertEquals(taskId, timer.getString("taskId"))
        assertEquals("", timerRunningSegmentId(timer))
        assertTrue(timer.getInt("segmentCount") >= 1)
        assertTrue(timer.getLong("accumulatedSeconds") >= 0)

        val reread = readerSearchTasks(title).single { it.getString("id") == taskId }
        assertEquals(title, reread.getString("title"))
    }

    private fun awaitCondition(
        description: String,
        timeoutMs: Long = 20_000,
        condition: () -> Boolean,
    ) = compose.awaitCondition(description, timeoutMs, condition)

    private fun awaitDialogOpen() = compose.awaitDialogOpen()

    private fun awaitNoDialog() = compose.awaitNoDialog()

    private fun setDialogField(fieldIndexByTop: Int, value: String) =
        compose.setDialogField(fieldIndexByTop, value)

    private fun awaitTextDisplayed(text: String, present: Boolean = true) = if (present) {
        awaitCondition("text present: $text") {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    } else {
        awaitCondition("text absent before create: $text") {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun token(): String = readerToken ?: run {
        val login = qa("device-login")
        val credentials = JSONObject()
            .put("username", login.getString("username"))
            .put("password", login.getString("password"))
        readerToken = request("auth/login", credentials, authenticated = false)
            .getJSONObject("data")
            .getString("accessToken")
        requireNotNull(readerToken)
    }

    private fun request(path: String, post: JSONObject? = null, authenticated: Boolean = true): JSONObject {
        val url = requireNotNull(apiBaseUrl.resolve(path)) { "bad isolated path $path" }
        val builder = Request.Builder().url(url)
        if (authenticated) builder.header("Authorization", "Bearer ${token()}")
        if (post != null) builder.post(post.toString().toRequestBody("application/json".toMediaType()))
        return http.newCall(builder.build()).execute().use { response ->
            val body = requireNotNull(response.body) { "empty isolated response for $path" }.string()
            assertEquals("isolated request $path must succeed: $body", 200, response.code)
            JSONObject(body).also { envelope ->
                assertEquals("isolated request $path envelope: $body", 0, envelope.getInt("code"))
            }
        }
    }

    private fun readerSearchTasks(search: String): List<JSONObject> {
        val url = apiBaseUrl.newBuilder()
            .addPathSegment("calendar")
            .addPathSegment("tasks")
            .addQueryParameter("search", search)
            .addQueryParameter("page", "1")
            .addQueryParameter("pageSize", "100")
            .build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer ${token()}").get().build()
        val envelope = http.newCall(request).execute().use { response ->
            val body = requireNotNull(response.body) { "empty isolated task search response" }.string()
            assertEquals("isolated task search must succeed: $body", 200, response.code)
            JSONObject(body)
        }
        assertEquals(0, envelope.getInt("code"))
        val items = envelope.getJSONObject("data").getJSONArray("items")
        return (0 until items.length()).map(items::getJSONObject)
    }

    private fun readerTimerState(taskId: String): JSONObject =
        request("calendar/tasks/$taskId/timer").getJSONObject("data")

    private fun timerRunningSegmentId(timer: JSONObject): String =
        if (timer.isNull("runningSegmentId")) "" else timer.optString("runningSegmentId")
}

// ---- shared Compose driving helpers -------------------------------------------

private fun AndroidComposeTestRule<*, *>.awaitCondition(
    description: String,
    timeoutMs: Long = 20_000,
    condition: () -> Boolean,
) {
    try {
        waitUntil(timeoutMs) { condition() }
    } catch (failure: AssertionError) {
        throw AssertionError("Timed out waiting for: $description", failure)
    }
}

private fun AndroidComposeTestRule<*, *>.awaitDialogOpen() {
    awaitCondition("dialog open") {
        onAllNodes(hasAnyAncestor(isDialog()), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }
}

private fun AndroidComposeTestRule<*, *>.awaitNoDialog() {
    awaitCondition("dialog closed") {
        onAllNodes(hasAnyAncestor(isDialog()), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
    }
}

private fun AndroidComposeTestRule<*, *>.awaitTextDisplayed(text: String, substring: Boolean = false) {
    awaitCondition("text displayed: $text") {
        onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
    }
}

private fun AndroidComposeTestRule<*, *>.dialogFieldCollectionIndex(fieldIndexByTop: Int): Int {
    val collection = onAllNodes(
        hasSetTextAction() and hasAnyAncestor(isDialog()),
        useUnmergedTree = true,
    )
    val nodes = collection.fetchSemanticsNodes()
    val orderByTop = nodes.indices.sortedBy { nodes[it].boundsInRoot.top }
    check(fieldIndexByTop in orderByTop.indices) {
        "dialog field $fieldIndexByTop not present among ${nodes.size} editable dialog fields"
    }
    return orderByTop[fieldIndexByTop]
}

private fun AndroidComposeTestRule<*, *>.setDialogField(fieldIndexByTop: Int, value: String) {
    val collection = onAllNodes(
        hasSetTextAction() and hasAnyAncestor(isDialog()),
        useUnmergedTree = true,
    )
    val index = dialogFieldCollectionIndex(fieldIndexByTop)
    collection[index].performTextReplacement(value)
}

private fun AndroidComposeTestRule<*, *>.dialogFieldText(fieldIndexByTop: Int): String {
    val collection = onAllNodes(
        hasSetTextAction() and hasAnyAncestor(isDialog()),
        useUnmergedTree = true,
    )
    val nodes = collection.fetchSemanticsNodes()
    val orderByTop = nodes.indices.sortedBy { nodes[it].boundsInRoot.top }
    val node = nodes[orderByTop[fieldIndexByTop]]
    return node.config.getOrNull(SemanticsProperties.EditableText)?.text
        ?: node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text.orEmpty()
}
