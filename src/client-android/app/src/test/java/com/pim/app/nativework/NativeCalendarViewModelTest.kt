package com.pim.app.nativework

import com.pim.app.nativework.quicknotes.LegacyQuickNoteRepository
import com.pim.core.contract.CalendarLayerResponse
import com.pim.core.contract.CalendarLayerResponseApiResponse
import com.pim.core.contract.CalendarResponseListApiResponse
import com.pim.core.contract.EventResponse
import com.pim.core.contract.EventResponsePagedResult
import com.pim.core.contract.EventResponsePagedResultApiResponse
import com.pim.core.network.ApiService
import com.pim.core.network.BoundUploadSession
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativeCalendarViewModelTest {
    private val anchor = LocalDate.parse("2026-02-04")
    private val first = LocalDate.parse("2026-02-02")
    private val second = LocalDate.parse("2026-03-02")

    @Test
    fun emptyFirstWindowAndFailureOnAppendPageTwoKeepTheCommittedBoundaryForRetry() = calendarTest {
        val calls = mutableListOf<Pair<LocalDate, Int>>()
        var failOnce = true
        val model = openList { range, page, _ ->
            calls += range.start to page
            when {
                range.start == first -> response()
                page == 1 -> response(1, 2, event("carry"))
                failOnce -> {
                    failOnce = false
                    error("读取中断")
                }
                else -> response(2, 2, event("carry"), event("later"))
            }
        }
        runCurrent()
        assertEquals(second, model.state.value.calendarList?.endExclusive)
        assertTrue(model.state.value.calendarWindow.events.isEmpty())
        model.loadMoreCalendar()
        runCurrent()
        val failed = requireNotNull(model.state.value.calendarList)
        assertEquals(second, failed.endExclusive)
        assertTrue(failed.window.events.isEmpty())
        assertTrue(failed.error.orEmpty().contains("2026-03-02"))
        assertTrue(failed.error.orEmpty().contains("读取中断"))

        model.loadMoreCalendar()
        runCurrent()
        assertEquals(listOf(first to 1, second to 1, second to 2, second to 1, second to 2), calls)
        val completed = requireNotNull(model.state.value.calendarList)
        assertNull(completed.error)
        assertEquals(LocalDate.parse("2026-03-30"), completed.endExclusive)
        assertEquals(listOf("carry", "later"), completed.window.events.map { it.id })
        assertEquals(anchor, model.state.value.calendarView.anchorDate)
    }

    @Test
    fun oldNonCancellableAppendCannotOverwriteAFreshReadOfTheSameAnchor() = calendarTest {
        var pending: Continuation<Any?>? = null
        var revisions = 0
        val model = openList { range, _, continuation ->
            if (range.start == second) {
                pending = continuation
                COROUTINE_SUSPENDED
            } else response(1, 1, event("read-${++revisions}"))
        }
        runCurrent()
        model.loadMoreCalendar()
        runCurrent()
        val delayed = requireNotNull(pending)
        model.selectCalendarDate(anchor.plusWeeks(12))
        runCurrent()
        model.selectCalendarDate(anchor)
        runCurrent()
        delayed.resumeWith(Result.success(response(1, 1, event("stale"))))
        runCurrent()
        assertEquals(listOf("read-3"), model.state.value.calendarList?.window?.events?.map { it.id })
        assertEquals(second, model.state.value.calendarList?.endExclusive)
        assertNull(model.state.value.error)
    }

    @Test
    fun refreshPastOneYearReplaysCompleteBoundedWindowsAndRetainsTheReadingTarget() = calendarTest {
        val windows = mutableListOf<NativeCalendarDateRange>()
        val model = openList { range, _, _ ->
            windows += range
            response(1, 1, event(range.start.toString()))
        }
        runCurrent()
        repeat(13) { model.loadMoreCalendar(); runCurrent() }
        val before = windows.toList()
        assertEquals(14, before.size)
        assertEquals(first.plusDays(392), model.state.value.calendarList?.endExclusive)
        val position = NativeCalendarReadingPosition("event-2026-03-02", 8, 17)
        model.rememberCalendarReadingPosition(model.state.value.calendarNavigationId, position)
        model.selectCalendarViewMode(NativeCalendarViewMode.Month)
        runCurrent()
        windows.clear()
        model.selectCalendarViewMode(NativeCalendarViewMode.List)
        runCurrent()
        assertTrue(windows.isEmpty())
        model.refresh()
        runCurrent()
        assertEquals(before, windows)
        assertEquals(position, model.state.value.calendarList?.readingPosition)
        assertEquals(14, model.state.value.calendarWindow.events.size)
    }

    private fun calendarTest(block: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try { block() } finally { Dispatchers.resetMain() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun openList(read: (NativeCalendarDateRange, Int, Continuation<Any?>) -> Any): NativeWorkbenchViewModel {
        val zone = ZoneId.of("Asia/Shanghai")
        val api = Proxy.newProxyInstance(ApiService::class.java.classLoader, arrayOf(ApiService::class.java)) { _, method, args ->
            when (method.name) {
                "getCalendars" -> CalendarResponseListApiResponse(0, emptyList(), "ok", "now")
                "getCalendarLayers" -> {
                    assertEquals("task-segments", args[2])
                    assertNull(args[3])
                    assertEquals("Asia/Shanghai", args[4])
                    CalendarLayerResponseApiResponse(0,
                        CalendarLayerResponse(end = args[1] as String, start = args[0] as String, items = emptyList()),
                        "ok", "now",
                    )
                }
                "getEvents" -> {
                    val start = Instant.parse(args[0] as String).atZone(zone).toLocalDate()
                    val end = Instant.parse(args[1] as String).atZone(zone).toLocalDate()
                    read(NativeCalendarDateRange(start, end), args[2] as Int, args.last() as Continuation<Any?>)
                }
                else -> error("Unexpected ${method.name}")
            }
        } as ApiService
        val session = NativeWorkbenchSession(BoundUploadSession("https://calendar.example", "11111111-1111-4111-8111-111111111111"), 1L)
        val transport = object : NativeWorkbenchTransport {
            override fun currentSession() = session
            override fun isCurrent(session: NativeWorkbenchSession) = currentSession() == session
            override fun apiFor(session: NativeWorkbenchSession) = api
        }
        return NativeWorkbenchViewModel(NativeWorkbenchRepository(api), LegacyQuickNoteRepository(api), transport).apply {
            selectSection(NativeWorkbenchSection.Calendar)
            selectCalendarDate(anchor)
            selectCalendarViewMode(NativeCalendarViewMode.List)
        }
    }

    private fun response(page: Int = 1, pages: Int = 0, vararg events: EventResponse) =
        EventResponsePagedResultApiResponse(0, EventResponsePagedResult(events.toList(), page, 100, events.size, pages), "ok", "now")

    private fun event(id: String) = EventResponse(calendarId = "calendar", id = id, uid = id, title = id,
        dtStart = "2026-03-01T22:00:00Z", dtEnd = "2026-03-03T00:00:00Z", source = "local", status = "CONFIRMED")
}
