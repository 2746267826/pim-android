package com.pim.app.nativework

import com.pim.app.nativework.quicknotes.LegacyQuickNoteRepository
import com.pim.core.contract.CreateTaskRequest
import com.pim.core.contract.CreateCalendarRequest
import com.pim.core.contract.CreateQuickNoteRequest
import com.pim.core.contract.CreateTaskBookRequest
import com.pim.core.contract.CalendarResponse
import com.pim.core.contract.CalendarResponseApiResponse
import com.pim.core.contract.CalendarResponseListApiResponse
import com.pim.core.contract.EventResponse
import com.pim.core.contract.EventResponseApiResponse
import com.pim.core.contract.EventResponsePagedResult
import com.pim.core.contract.EventResponsePagedResultApiResponse
import com.pim.core.contract.QuickNoteDetailDto
import com.pim.core.contract.QuickNoteDetailDtoApiResponse
import com.pim.core.contract.QuickNoteListItemDtoPagedResult
import com.pim.core.contract.QuickNoteListItemDtoPagedResultApiResponse
import com.pim.core.contract.ReminderResponse
import com.pim.core.contract.ReminderResponseApiResponse
import com.pim.core.contract.ReminderResponseIReadOnlyListApiResponse
import com.pim.core.contract.RestoreQuickNoteRequest
import com.pim.core.contract.StringApiResponse
import com.pim.core.contract.TaskResponse
import com.pim.core.contract.TaskResponseApiResponse
import com.pim.core.contract.TaskResponsePagedResult
import com.pim.core.contract.TaskResponsePagedResultApiResponse
import com.pim.core.contract.TaskBookDto
import com.pim.core.contract.TaskBookDtoApiResponse
import com.pim.core.contract.UpdateQuickNoteRequest
import com.pim.core.contract.UpdateTaskRequest
import com.pim.core.network.ApiService
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class NativeWorkbenchRepositoryTest {
    @Test
    fun taskListSendsBoundedPageAndTrimmedSearch() = runBlocking {
        val calls = mutableListOf<List<Any?>>()
        val api = fakeApi { method, args ->
            when (method) {
                "getTasksPaged" -> {
                    calls += args.dropLast(1)
                    taskPage()
                }
                else -> error("Unexpected $method")
            }
        }

        NativeWorkbenchRepository(api).loadTasks("  设计  ")

        assertEquals(listOf(null, "设计", null, null, null, null, null, null, null, 1, 100), calls.single())
    }

    @Test
    fun taskListReadsRequestedPageWithTheSameFilters() = runBlocking {
        val calls = mutableListOf<List<Any?>>()
        val api = fakeApi { method, args ->
            when (method) {
                "getTasksPaged" -> {
                    val values = args.dropLast(1)
                    calls += values
                    TaskResponsePagedResultApiResponse(
                        0,
                        TaskResponsePagedResult(
                            items = listOf(task().copy(id = "task-2"), task().copy(id = "task-3")),
                            page = 2,
                            pageSize = 100,
                            totalCount = 102,
                            totalPages = 2,
                        ),
                        "ok",
                        "now",
                    )
                }
                else -> error("Unexpected $method")
            }
        }

        val loaded = NativeWorkbenchRepository(api).loadTasks(
            search = "  设计  ",
            statuses = listOf("IN-PROCESS"),
            pageNumber = 2,
        )

        assertEquals(1, calls.size)
        assertEquals(listOf(null, "设计", null, listOf("IN-PROCESS"), null, null, null, null, null, 2, 100), calls.single())
        assertEquals(102, loaded.totalCount)
        assertEquals(2, loaded.totalPages)
        assertEquals(2, loaded.page)
        assertEquals(listOf("task-2", "task-3"), loaded.items.map { it.id })
    }

    @Test
    fun todayTaskPreviewContinuesPastTheFirstPageUntilItFindsTodayTasks() = runBlocking {
        val requestedPages = mutableListOf<Int>()
        val api = fakeApi { method, args ->
            check(method == "getTasksPaged")
            val page = args[9] as Int
            requestedPages += page
            val items = if (page == 1) {
                (1..100).map { index ->
                    task().copy(id = "task-$index", due = "2026-11-02T12:00:00Z")
                }
            } else {
                listOf(
                    task().copy(id = "today-due", due = "2026-11-01T12:00:00Z"),
                    task().copy(id = "today-planned", dtStart = "2026-11-01T08:00:00Z"),
                )
            }
            TaskResponsePagedResultApiResponse(
                0,
                TaskResponsePagedResult(
                    items = items,
                    page = page,
                    pageSize = 100,
                    totalCount = 102,
                    totalPages = 2,
                ),
                "ok",
                "now",
            )
        }

        val loaded = NativeWorkbenchRepository(api).loadTodayTasks(
            today = LocalDate.of(2026, 11, 1),
            zoneId = ZoneOffset.UTC,
        )

        assertEquals(listOf(1, 2), requestedPages)
        assertEquals(listOf("today-due", "today-planned"), loaded.items.map { it.id })
        assertEquals(102, loaded.totalCount)
        assertEquals(2, loaded.totalPages)
    }

    @Test
    fun taskListRejectsMismatchedPageWithoutReturningPartialResults() {
        val requestedPages = mutableListOf<Int>()
        val api = fakeApi { method, args ->
            check(method == "getTasksPaged")
            requestedPages += args[9] as Int
            taskPage()
        }

        val failure = assertThrows(NativeWorkbenchRequestException::class.java) {
            runBlocking { NativeWorkbenchRepository(api).loadTasks(pageNumber = 2) }
        }

        assertEquals("读取任务：服务端分页回执无效", failure.message)
        assertEquals(listOf(2), requestedPages)
    }

    @Test
    fun taskListRejectsInconsistentPageSizeTotalsAndItemCounts() {
        val invalidPages = listOf(
            TaskResponsePagedResult(items = listOf(task()), page = 1, pageSize = 99, totalCount = 1, totalPages = 1),
            TaskResponsePagedResult(items = listOf(task()), page = 1, pageSize = 100, totalCount = 101, totalPages = 1),
            TaskResponsePagedResult(items = emptyList(), page = 1, pageSize = 100, totalCount = 1, totalPages = 1),
        )

        invalidPages.forEach { invalidPage ->
            val api = fakeApi { method, _ ->
                check(method == "getTasksPaged")
                TaskResponsePagedResultApiResponse(0, invalidPage, "ok", "now")
            }

            assertThrows(NativeWorkbenchRequestException::class.java) {
                runBlocking { NativeWorkbenchRepository(api).loadTasks() }
            }
        }
    }

    @Test
    fun taskListMarksPageOutsideUpdatedRangeAsInvalidated() {
        val api = fakeApi { method, args ->
            check(method == "getTasksPaged")
            val page = args[9] as Int
            TaskResponsePagedResultApiResponse(
                0,
                TaskResponsePagedResult(
                    items = emptyList(),
                    page = page,
                    pageSize = 100,
                    totalCount = 90,
                    totalPages = 1,
                ),
                "ok",
                "now",
            )
        }

        assertThrows(NativeTaskPageInvalidatedException::class.java) {
            runBlocking { NativeWorkbenchRepository(api).loadTasks(pageNumber = 2) }
        }
    }

    @Test
    fun appendingTaskPageKeepsExistingOrderAndReplacesDuplicateIds() {
        val original = listOf(
            task().copy(id = "task-1", title = "首条"),
            task().copy(id = "task-2", title = "旧版本"),
        )
        val nextPage = listOf(
            task().copy(id = "task-2", title = "新版本"),
            task().copy(id = "task-3", title = "追加项"),
        )

        val merged = appendTaskPage(original, nextPage)

        assertEquals(listOf("task-1", "task-2", "task-3"), merged.map { it.id })
        assertEquals("新版本", merged[1].title)
    }

    @Test
    fun taskListSendsRepeatedStatusValuesAsOneOrSet() = runBlocking {
        val calls = mutableListOf<List<Any?>>()
        val api = fakeApi { method, args ->
            when (method) {
                "getTasksPaged" -> {
                    calls += args.dropLast(1)
                    taskPage()
                }
                else -> error("Unexpected $method")
            }
        }

        NativeWorkbenchRepository(api).loadTasks(
            search = "设计",
            statuses = listOf("IN-PROCESS", "COMPLETED", "IN-PROCESS"),
        )

        assertEquals(
            listOf(null, "设计", null, listOf("IN-PROCESS", "COMPLETED"), null, null, null, null, null, 1, 100),
            calls.single(),
        )
    }

    @Test
    fun taskListOmitsStatusForNoSelectionAndRejectsInvalidSelection() = runBlocking {
        val calls = mutableListOf<List<Any?>>()
        val api = fakeApi { method, args ->
            when (method) {
                "getTasksPaged" -> {
                    calls += args.dropLast(1)
                    taskPage()
                }
                else -> error("Unexpected $method")
            }
        }
        val repository = NativeWorkbenchRepository(api)

        repository.loadTasks(statuses = listOf(" ", ""))
        assertNull(calls.single()[3])

        assertThrows(NativeTaskStatusFilterException::class.java) {
            runBlocking { repository.loadTasks(statuses = listOf("NEEDS-ACTION,IN-PROCESS")) }
        }
        assertEquals("invalid selection must not reach the API", 1, calls.size)
    }

    @Test
    fun onlyHttp400WithCode2057IsReportedAsAnInvalidTaskFilter() {
        val errorBody = """{"code":2057,"message":"internal detail"}""".toResponseBody()
        val rejected = HttpException(Response.error<Any>(400, errorBody))
        val repository = NativeWorkbenchRepository(fakeApi { _, _ -> throw rejected })
        val failure = assertThrows(NativeWorkbenchRequestException::class.java) {
            runBlocking { repository.loadTasks(statuses = NativeTaskStatusFilter.unfinished) }
        }
        assertSame(rejected, failure.cause)
        assertEquals("读取任务：状态筛选无效（HTTP 400，错误码 2057），请重新选择状态。", failure.message)

        val unrelatedErrors = listOf(
            400 to "invalid JSON",
            400 to """{"code":2058}""",
            500 to """{"code":2057}""",
        )
        for ((status, body) in unrelatedErrors) {
            val original = HttpException(Response.error<Any>(status, body.toResponseBody()))
            val failingRepository = NativeWorkbenchRepository(fakeApi { _, _ -> throw original })
            val otherFailure = assertThrows(HttpException::class.java) {
                runBlocking { failingRepository.loadTasks(statuses = NativeTaskStatusFilter.unfinished) }
            }
            assertSame(original, otherFailure)
            assertEquals(body, otherFailure.response()?.errorBody()?.string())
        }
    }

    @Test
    fun createTaskSendsExplicitNeedsActionAndTrimsOptionalFields() = runBlocking {
        var request: CreateTaskRequest? = null
        val api = fakeApi { method, args ->
            when (method) {
                "createTask" -> {
                    request = args[0] as CreateTaskRequest
                    TaskResponseApiResponse(0, task(), "ok", "now")
                }
                else -> error("Unexpected $method")
            }
        }

        NativeWorkbenchRepository(api).createTask(
            NativeTaskDraft(title = " 新任务 ", description = " ", priority = 2)
        )

        assertEquals("新任务", request?.title)
        assertNull(request?.description)
        assertEquals("NEEDS-ACTION", request?.status)
        assertEquals(2, request?.priority)
        assertNull(request?.taskBookId)
    }

    @Test
    fun taskWritesRejectOutOfRangePrioritiesBeforeCallingApi() {
        val repository = NativeWorkbenchRepository(fakeApi { method, _ -> error("Unexpected $method") })
        for (priority in listOf(0, 10)) {
            val draft = NativeTaskDraft(title = "任务", priority = priority)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { repository.createTask(draft) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { repository.updateTask(task(), draft) }
            }
        }
    }

    @Test
    fun taskPriorityOnlyEditDoesNotResubmitSnapshotFields() = runBlocking {
        val original = task()
        var request: UpdateTaskRequest? = null
        val api = fakeApi { method, args ->
            check(method == "updateTask")
            assertEquals(original.id, args[0])
            request = args[1] as UpdateTaskRequest
            TaskResponseApiResponse(0, original.copy(priority = 9), "ok", "now")
        }

        val saved = NativeWorkbenchRepository(api).updateTask(
            original,
            NativeTaskDraft(
                title = original.title,
                description = original.description.orEmpty(),
                priority = 9,
                due = original.due,
                dtStart = original.dtStart,
                taskBookId = original.taskBookId,
            ),
        )

        assertEquals(UpdateTaskRequest(priority = 9), request)
        assertEquals(9, saved.priority)
    }

    @Test
    fun updateTaskReusesCompleteReplacementPayload() = runBlocking {
        var request: UpdateTaskRequest? = null
        val original = task()
        val api = fakeApi { method, args ->
            when (method) {
                "updateTask" -> {
                    request = args[1] as UpdateTaskRequest
                    TaskResponseApiResponse(0, original, "ok", "now")
                }
                else -> error("Unexpected $method")
            }
        }

        NativeWorkbenchRepository(api).updateTask(
            original,
            NativeTaskDraft(title = "改后", priority = 1, due = null, dtStart = null)
        )

        assertEquals("PT1H", request?.estimatedDuration)
        assertEquals("book-1", request?.taskBookId)
        assertEquals("cal-1", request?.calendarId)
        assertEquals(1, request?.priority)
    }

    @Test
    fun eventMutationsRejectOutlookAndRecurringRecordsBeforeCallingApi() = runBlocking {
        val calls = mutableListOf<String>()
        val api = fakeApi { method, _ ->
            calls += method
            error("Mutation must not reach the API")
        }
        val repository = NativeWorkbenchRepository(api)
        val draft = NativeEventDraft(
            calendarId = "cal-1",
            title = "改后日程",
            dtStart = "2026-11-02T09:00:00Z",
            dtEnd = "2026-11-02T10:00:00Z",
        )

        assertThrows(NativeWorkbenchRequestException::class.java) {
            runBlocking {
                repository.updateEvent(
                    event().copy(source = "local", rRule = null, outlookEventId = "mirror-1"),
                    draft
                )
            }
        }
        assertThrows(NativeWorkbenchRequestException::class.java) {
            runBlocking {
                repository.deleteEvent(event())
            }
        }
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun eventTimesAreComparedAsInstantsNotOffsets() {
        runBlocking {
            val api = fakeApi { method, _ ->
                when (method) {
                    "createEvent" -> EventResponseApiResponse(
                        0,
                        event().copy(rRule = null),
                        "ok",
                        "now"
                    )
                    else -> error("Unexpected $method")
                }
            }

            NativeWorkbenchRepository(api).createEvent(
                NativeEventDraft(
                    calendarId = "cal-1",
                    title = "跨时区日程",
                    dtStart = "2026-11-02T09:00:00+08:00",
                    dtEnd = "2026-11-02T02:00:00Z",
                )
            )
        }
    }

    @Test
    fun taskBookAndCalendarCreatesUseOnlyDeclaredFields() = runBlocking {
        var taskBookRequest: CreateTaskBookRequest? = null
        var calendarRequest: CreateCalendarRequest? = null
        val api = fakeApi { method, args ->
            when (method) {
                "createTaskBook" -> {
                    taskBookRequest = args[0] as CreateTaskBookRequest
                    TaskBookDtoApiResponse(
                        0,
                        TaskBookDto(id = "book", name = "工作", kind = "task", status = "active"),
                        "ok",
                        "now"
                    )
                }
                "createCalendar" -> {
                    calendarRequest = args[0] as CreateCalendarRequest
                    CalendarResponseApiResponse(
                        0,
                        CalendarResponse(
                            color = "#2563EB",
                            eventCount = 0,
                            id = "cal",
                            isDefault = false,
                            kind = "calendar",
                            name = "课程",
                        ),
                        "ok",
                        "now"
                    )
                }
                else -> error("Unexpected $method")
            }
        }
        val repository = NativeWorkbenchRepository(api)

        repository.createTaskBook(" 工作 ")
        repository.createCalendar(" 课程 ", "#2563EB")

        assertEquals("工作", taskBookRequest?.name)
        assertNull(taskBookRequest?.kind)
        assertNull(taskBookRequest?.status)
        assertEquals("课程", calendarRequest?.name)
        assertEquals("#2563EB", calendarRequest?.color)
        assertNull(calendarRequest?.kind)
    }

    @Test
    fun calendarPickerExcludesReadOnlySources() = runBlocking {
        val api = fakeApi { method, _ ->
            when (method) {
                "getCalendars" -> CalendarResponseListApiResponse(
                    0,
                    listOf(
                        CalendarResponse(
                            canEdit = true,
                            color = "#2563EB",
                            eventCount = 0,
                            id = "writable",
                            isDefault = true,
                            kind = "calendar",
                            name = "本地",
                        ),
                        CalendarResponse(
                            canEdit = false,
                            color = "#7C3AED",
                            eventCount = 2,
                            id = "mirror",
                            isDefault = false,
                            kind = "calendar",
                            name = "Outlook",
                        ),
                    ),
                    "ok",
                    "now",
                )
                else -> error("Unexpected $method")
            }
        }

        assertEquals(listOf("writable"), NativeWorkbenchRepository(api).loadCalendars().map { it.id })
    }

    @Test
    fun calendarRangeLoadsEveryPageUsingLocalMidnightWindow() = runBlocking {
        val calls = mutableListOf<List<Any?>>()
        val api = fakeApi { method, args ->
            when (method) {
                "getEvents" -> {
                    calls += args.dropLast(1)
                    val page = args[2] as Int
                    val items = if (page == 1) {
                        listOf(event().copy(id = "event-1"), event().copy(id = "event-2"))
                    } else {
                        listOf(event().copy(id = "event-3"))
                    }
                    EventResponsePagedResultApiResponse(
                        code = 0,
                        data = EventResponsePagedResult(
                            items = items,
                            page = page,
                            pageSize = 100,
                            totalCount = 3,
                            totalPages = 2,
                        ),
                        message = "ok",
                        timestamp = "now",
                    )
                }
                else -> error("Unexpected $method")
            }
        }

        val result = NativeWorkbenchRepository(api).loadEvents(
            startDate = LocalDate.of(2026, 3, 8),
            endExclusive = LocalDate.of(2026, 3, 10),
            zoneId = ZoneId.of("America/New_York"),
        )

        assertEquals(listOf("event-1", "event-2", "event-3"), result.items.map { it.id })
        assertEquals(3, result.totalCount)
        assertEquals(
            listOf("2026-03-08T05:00:00Z", "2026-03-10T04:00:00Z", 1, 100),
            calls[0],
        )
        assertEquals(
            listOf("2026-03-08T05:00:00Z", "2026-03-10T04:00:00Z", 2, 100),
            calls[1],
        )
    }

    @Test
    fun calendarRangeKeepsDistinctOccurrencesAcrossDuplicateAndEmptyPages() = runBlocking {
        val first = event().copy(id = "occ-1", seriesMasterId = "series", recurrenceId = "2026-02-01T09:00:00Z")
        val second = first.copy(id = "occ-2", recurrenceId = "2026-02-02T09:00:00Z")
        val calls = mutableListOf<Int>()
        val api = fakeApi { method, args ->
            check(method == "getEvents")
            val page = args[2] as Int
            calls += page
            val items = when (page) {
                1 -> listOf(first)
                2 -> emptyList()
                3 -> listOf(first, second)
                else -> error("Read beyond advertised pages")
            }
            EventResponsePagedResultApiResponse(0, EventResponsePagedResult(items, page, 100, 3, 3), "ok", "now")
        }

        val result = NativeWorkbenchRepository(api).loadEvents(
            LocalDate.parse("2026-02-01"), LocalDate.parse("2026-02-04"), ZoneId.of("UTC"),
        )
        assertEquals(listOf(1, 2, 3), calls)
        assertEquals(listOf("occ-1", "occ-2"), result.items.map { it.id })
    }

    @Test
    fun calendarRangeReadsPastTheFormerTwentyPageBoundary() = runBlocking {
        val requestedPages = mutableListOf<Int>()
        val api = fakeApi { method, args ->
            when (method) {
                "getEvents" -> {
                    val page = args[2] as Int
                    requestedPages += page
                    EventResponsePagedResultApiResponse(
                        code = 0,
                        data = EventResponsePagedResult(
                            items = listOf(event().copy(id = "event-$page")),
                            page = page,
                            pageSize = 100,
                            totalCount = 21,
                            totalPages = 21,
                        ),
                        message = "ok",
                        timestamp = "now",
                    )
                }
                else -> error("Unexpected $method")
            }
        }

        val result = NativeWorkbenchRepository(api).loadEvents(
            startDate = LocalDate.of(2026, 3, 8),
            endExclusive = LocalDate.of(2026, 3, 10),
            zoneId = ZoneId.of("America/New_York"),
        )

        assertEquals((1..21).toList(), requestedPages)
        assertEquals(21, result.items.size)
        assertEquals("event-21", result.items.last().id)
        assertEquals(21, result.totalCount)
        assertEquals(21, result.totalPages)
    }

    @Test
    fun quickNotePagingIsBoundedAndUpdateKeepsAttachments() = runBlocking {
        var pageArgs: List<Any?>? = null
        var create: CreateQuickNoteRequest? = null
        var update: UpdateQuickNoteRequest? = null
        val detail = quickNote().copy(source = "manual", metadataJson = "{}")
        val api = fakeApi { method, args ->
            when (method) {
                "getQuickNotes" -> {
                    pageArgs = args.dropLast(1)
                    QuickNoteListItemDtoPagedResultApiResponse(
                        0,
                        QuickNoteListItemDtoPagedResult(emptyList(), 1, 50, 0, 0),
                        "ok",
                        "now"
                    )
                }
                "createQuickNote" -> {
                    create = args[0] as CreateQuickNoteRequest
                    QuickNoteDetailDtoApiResponse(0, detail, "ok", "now")
                }
                "getQuickNote" -> QuickNoteDetailDtoApiResponse(0, detail, "ok", "now")
                "updateQuickNote" -> {
                    update = args[1] as UpdateQuickNoteRequest
                    QuickNoteDetailDtoApiResponse(0, detail, "ok", "now")
                }
                else -> error("Unexpected $method")
            }
        }
        val repository = LegacyQuickNoteRepository(api)

        repository.create("新记录")
        repository.load("旧")
        val loaded = repository.get(detail.id)
        repository.update(loaded, "改后正文")

        assertEquals(listOf(null, "旧", 1, 50), pageArgs)
        assertEquals("新记录", create?.contentMarkdown)
        assertNull(create?.source)
        assertEquals(listOf("attachment-1"), update?.attachmentIds)
        assertEquals("改后正文", update?.contentMarkdown)
        assertEquals("inbox", update?.status)
    }

    @Test
    fun legacyQuickNoteLifecycleUsesDedicatedContractActions() = runBlocking {
        val detail = quickNote()
        val methods = mutableListOf<String>()
        var restoreRequest: RestoreQuickNoteRequest? = null
        val api = fakeApi { method, args ->
            methods += method
            when (method) {
                "archiveQuickNote" -> QuickNoteDetailDtoApiResponse(
                    0,
                    detail.copy(status = "archived"),
                    "ok",
                    "now",
                )
                "processQuickNote" -> QuickNoteDetailDtoApiResponse(
                    0,
                    detail.copy(status = "processed"),
                    "ok",
                    "now",
                )
                "restoreQuickNote" -> {
                    restoreRequest = args[1] as RestoreQuickNoteRequest
                    QuickNoteDetailDtoApiResponse(0, detail, "ok", "now")
                }
                "deleteQuickNote" -> StringApiResponse(0, "deleted", "ok", "now")
                else -> error("Unexpected $method")
            }
        }
        val repository = LegacyQuickNoteRepository(api)

        repository.archive(detail)
        repository.process(detail)
        repository.restore(detail)
        repository.delete(detail)

        assertEquals(
            listOf("archiveQuickNote", "processQuickNote", "restoreQuickNote", "deleteQuickNote"),
            methods,
        )
        assertEquals("inbox", restoreRequest?.status)
    }

    @Test
    fun reminderListMapsTheCompleteContractPayload() = runBlocking {
        val reminder = reminder()
        val api = fakeApi { method, _ ->
            when (method) {
                "getReminders" -> ReminderResponseIReadOnlyListApiResponse(
                    0,
                    listOf(reminder),
                    "ok",
                    "now",
                )
                else -> error("Unexpected $method")
            }
        }

        val result = NativeWorkbenchRepository(api).loadReminders().single()

        assertEquals(reminder.id, result.id)
        assertEquals(reminder.title, result.title)
        assertEquals(reminder.scheduledAt, result.scheduledAt)
        assertEquals(reminder.isMissed, result.isMissed)
        assertEquals(reminder.riskLevel, result.riskLevel)
        assertEquals(reminder.relatedObjectType, result.relatedObjectType)
        assertEquals(reminder.relatedObjectId, result.relatedObjectId)
    }

    @Test
    fun reminderActionsCallOnlyTheSelectedContractOperation() = runBlocking {
        val calls = mutableListOf<List<Any?>>()
        val api = fakeApi { method, args ->
            calls += mutableListOf<Any?>(method).apply { addAll(args.dropLast(1)) }
            when (method) {
                "dismissReminder", "restoreReminder", "snoozeReminder" ->
                    ReminderResponseApiResponse(0, reminder(), "ok", "now")
                else -> error("Unexpected $method")
            }
        }
        val repository = NativeWorkbenchRepository(api)
        val future = Instant.now().plusSeconds(3_600).toString()

        repository.dismissReminder("reminder-1")
        repository.restoreReminder("reminder-1")
        repository.snoozeReminder("reminder-1", future)

        assertEquals(
            listOf(
                listOf("dismissReminder", "reminder-1"),
                listOf("restoreReminder", "reminder-1"),
                listOf("snoozeReminder", "reminder-1", future),
            ),
            calls,
        )
    }

    @Test
    fun reminderRestoreReturnsTheSameOpenRowWithoutRescheduling() = runBlocking {
        val original = reminder()
        val restored = original.copy(status = "Open", isMissed = true)
        var requested: String? = null
        val api = fakeApi { method, args ->
            when (method) {
                "restoreReminder" -> {
                    requested = args[0] as String
                    ReminderResponseApiResponse(0, restored, "ok", "now")
                }
                else -> error("Unexpected $method")
            }
        }

        val result = NativeWorkbenchRepository(api).restoreReminder(original.id)

        assertEquals(original.id, requested)
        assertEquals(original.id, result.id)
        assertEquals(original.scheduledAt, result.scheduledAt)
        assertEquals("Open", result.status)
        assertTrue(result.isMissed)
    }

    @Test
    fun reminderSnoozeRejectsPastAndMalformedTimesBeforeCallingApi() = runBlocking {
        val calls = mutableListOf<String>()
        val api = fakeApi { method, _ ->
            calls += method
            error("Snooze must not reach the API")
        }
        val repository = NativeWorkbenchRepository(api)

        assertThrows(NativeWorkbenchRequestException::class.java) {
            runBlocking {
                repository.snoozeReminder(
                    "reminder-1",
                    Instant.now().minusSeconds(60).toString(),
                )
            }
        }
        assertThrows(NativeWorkbenchRequestException::class.java) {
            runBlocking {
                repository.snoozeReminder("reminder-1", "tomorrow")
            }
        }
        assertEquals(emptyList<String>(), calls)
    }

    private fun fakeApi(handler: (String, List<Any?>) -> Any): ApiService =
        Proxy.newProxyInstance(
            ApiService::class.java.classLoader,
            arrayOf(ApiService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "toString" -> "NativeWorkbenchFakeApi"
                "hashCode" -> System.identityHashCode(method)
                "equals" -> false
                else -> handler(method.name, args?.toList().orEmpty())
            }
        } as ApiService

    private fun taskPage() = TaskResponsePagedResultApiResponse(
        code = 0,
        data = TaskResponsePagedResult(
            items = listOf(task()),
            page = 1,
            pageSize = 100,
            totalCount = 1,
            totalPages = 1,
        ),
        message = "ok",
        timestamp = "now",
    )

    private fun task() = TaskResponse(
        calendarId = "cal-1",
        description = "desc",
        dtStart = null,
        due = null,
        estimatedDuration = "PT1H",
        id = "task-1",
        isInbox = true,
        minimumSegment = "PT15M",
        percentComplete = 0,
        plannedEnd = null,
        priority = 3,
        sortOrder = 0,
        status = "NEEDS-ACTION",
        subTasks = emptyList(),
        taskBookId = "book-1",
        title = "任务",
        uid = "uid",
    )

    private fun quickNote() = QuickNoteDetailDto(
        attachments = listOf(
            com.pim.core.contract.QuickNoteAttachmentDto(
                contentType = "image/png",
                createdAt = "then",
                downloadUrl = "/a",
                fileName = "receipt.png",
                id = "attachment-1",
                sizeBytes = 10,
            )
        ),
        contentMarkdown = "旧",
        createdAt = "then",
        id = "note-1",
        metadataJson = """{"legacyHtml":"<p>旧</p>"}""",
        source = "quick-html",
        status = "inbox",
        updatedAt = "then",
    )

    private fun reminder() = ReminderResponse(
        body = "该开始工作了",
        channels = listOf("in_app"),
        id = "reminder-1",
        isMissed = false,
        relatedObjectId = "task-1",
        relatedObjectType = "task",
        riskLevel = "medium",
        scheduledAt = "2026-11-01T09:00:00Z",
        status = "pending",
        title = "任务提醒",
        triggerReason = "due_soon",
    )

    private fun event() = EventResponse(
        calendarId = "cal-1",
        dtEnd = "2026-11-02T10:00:00Z",
        dtStart = "2026-11-02T09:00:00Z",
        id = "event-1",
        rRule = "FREQ=WEEKLY",
        source = "local",
        status = "CONFIRMED",
        title = "日程",
        uid = "event-uid",
    )
}
