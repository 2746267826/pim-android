package com.pim.app.nativework

import com.pim.core.contract.CalendarLayerItem
import com.pim.core.contract.EventResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeCalendarViewStateTest {
    private val newYork = ZoneId.of("America/New_York")

    @Test
    fun dayAndWeekRangesUseLocalCalendarBoundaries() {
        val saturday = LocalDate.of(2026, 1, 31)

        assertEquals(
            NativeCalendarDateRange(saturday, LocalDate.of(2026, 2, 1)),
            NativeCalendarViewState(NativeCalendarViewMode.Day, saturday).dateRange(),
        )
        assertEquals(
            NativeCalendarDateRange(LocalDate.of(2026, 1, 26), LocalDate.of(2026, 2, 2)),
            NativeCalendarViewState(NativeCalendarViewMode.Week, saturday).dateRange(),
        )
        assertEquals(
            "2026年1月31日 周六",
            NativeCalendarViewState(NativeCalendarViewMode.Day, saturday).periodTitle(),
        )
    }

    @Test
    fun monthRangeCoversTheCompleteMondayToSundayGrid() {
        val february = LocalDate.of(2026, 2, 15)
        val range = NativeCalendarViewState(NativeCalendarViewMode.Month, february).dateRange()

        assertEquals(LocalDate.of(2026, 1, 26), range.start)
        assertEquals(LocalDate.of(2026, 3, 2), range.endExclusive)
        assertEquals(35, range.dates.size)
        assertTrue(range.contains(LocalDate.of(2026, 2, 1)))
        assertTrue(range.contains(LocalDate.of(2026, 2, 28)))
        assertFalse(range.contains(range.endExclusive))
        assertEquals(
            "2026年2月",
            NativeCalendarViewState(NativeCalendarViewMode.Month, february).periodTitle(),
        )
    }

    @Test
    fun monthNavigationClampsToTargetMonthEndAndLeapFebruary() {
        val january31 = NativeCalendarViewState(
            NativeCalendarViewMode.Month,
            LocalDate.of(2026, 1, 31),
        )
        assertEquals(LocalDate.of(2026, 2, 28), january31.shift(1).anchorDate)
        assertEquals(
            LocalDate.of(2026, 3, 28),
            january31.shift(1).shift(1).anchorDate,
        )

        val leapJanuary31 = january31.copy(anchorDate = LocalDate.of(2028, 1, 31))
        assertEquals(LocalDate.of(2028, 2, 29), leapJanuary31.shift(1).anchorDate)
        assertEquals(
            LocalDate.of(2028, 3, 29),
            leapJanuary31.shift(1).shift(1).anchorDate,
        )

        val march31 = january31.copy(anchorDate = LocalDate.of(2026, 3, 31))
        assertEquals(LocalDate.of(2026, 2, 28), march31.shift(-1).anchorDate)
        assertEquals(
            LocalDate.of(2026, 1, 28),
            march31.shift(-1).shift(-1).anchorDate,
        )

        val february28 = january31.copy(anchorDate = LocalDate.of(2026, 2, 28))
        assertEquals(LocalDate.of(2026, 1, 28), february28.shift(-1).anchorDate)
        assertEquals(LocalDate.of(2026, 3, 28), february28.shift(1).anchorDate)
    }

    @Test
    fun monthNavigationFromANonMonthEndClampsButDoesNotForceMonthEnd() {
        val january30 = NativeCalendarViewState(
            NativeCalendarViewMode.Month,
            LocalDate.of(2026, 1, 30),
        )
        assertEquals(LocalDate.of(2026, 2, 28), january30.shift(1).anchorDate)

        val february15 = january30.copy(anchorDate = LocalDate.of(2026, 2, 15))
        assertEquals(LocalDate.of(2026, 3, 15), february15.shift(1).anchorDate)
        assertEquals(LocalDate.of(2026, 1, 15), february15.shift(-1).anchorDate)
    }

    @Test
    fun dayWeekAndMonthNavigationCrossYearBoundaries() {
        val state = NativeCalendarViewState(
            NativeCalendarViewMode.Day,
            LocalDate.of(2026, 12, 31),
        )
        assertEquals(LocalDate.of(2027, 1, 1), state.shift(1).anchorDate)
        assertEquals(
            LocalDate.of(2027, 1, 7),
            state.withMode(NativeCalendarViewMode.Week).shift(1).anchorDate,
        )
        assertEquals(
            LocalDate.of(2027, 1, 31),
            state.withMode(NativeCalendarViewMode.Month).shift(1).anchorDate,
        )
    }

    @Test
    fun todayAndDatePickerNavigationKeepTheSelectedViewMode() {
        val state = NativeCalendarViewState(
            NativeCalendarViewMode.Week,
            LocalDate.of(2026, 1, 31),
        )
        val today = LocalDate.of(2026, 11, 25)

        assertEquals(state.copy(anchorDate = today), state.goToToday(today))
        assertEquals(
            NativeCalendarViewMode.Week,
            state.goToToday(today).mode,
        )
        assertEquals(
            state.copy(anchorDate = LocalDate.of(2026, 7, 4)),
            state.goToDate(LocalDate.of(2026, 7, 4)),
        )
    }

    @Test
    fun openingAMonthCellSwitchesToTheSelectedDay() {
        val state = NativeCalendarViewState(
            NativeCalendarViewMode.Month,
            LocalDate.of(2026, 2, 15),
        )
        val selected = LocalDate.of(2026, 3, 2)

        assertEquals(
            NativeCalendarViewState(NativeCalendarViewMode.Day, selected),
            state.openDay(selected),
        )
    }

    @Test
    fun datePickerMillisRoundTripIsStableAcrossDstAndOffsets() {
        val date = LocalDate.of(2026, 3, 8)

        assertEquals(date, datePickerMillisToLocalDate(localDateToDatePickerMillis(date)))
        assertEquals(
            "2026-03-08T00:00:00Z",
            Instant.ofEpochMilli(localDateToDatePickerMillis(date)).toString(),
        )
    }

    @Test
    fun springForwardTimedEventsUseInstantThenDisplayZone() {
        val beforeGap = timedEvent(
            id = "before-gap",
            start = "2026-03-08T06:30:00Z",
            end = "2026-03-08T07:00:00Z",
        )
        val afterGap = timedEvent(
            id = "after-gap",
            start = "2026-03-08T07:30:00Z",
            end = "2026-03-08T08:30:00Z",
        )
        val date = LocalDate.of(2026, 3, 8)

        assertEquals(
            listOf("before-gap", "after-gap"),
            eventsForLocalDate(listOf(afterGap, beforeGap), date, newYork).map { it.id },
        )
        assertEquals(
            "03-08 03:30 – 03-08 04:30",
            formatCalendarEventRange(afterGap, newYork),
        )
    }

    @Test
    fun fallBackKeepsBothRepeatedLocalHoursAsDistinctOccurrences() {
        val first = timedEvent(
            id = "first-0130",
            start = "2026-11-01T05:30:00Z",
            end = "2026-11-01T06:30:00Z",
        )
        val second = timedEvent(
            id = "second-0130",
            start = "2026-11-01T06:30:00Z",
            end = "2026-11-01T07:30:00Z",
        )
        val date = LocalDate.of(2026, 11, 1)

        val events = eventsForLocalDate(listOf(second, first), date, newYork)

        assertEquals(listOf("first-0130", "second-0130"), events.map { it.id })
        assertEquals(
            "01:30",
            Instant.parse(first.dtStart).atZone(newYork).toLocalTime().toString().take(5),
        )
        assertEquals(
            "01:30",
            Instant.parse(second.dtStart).atZone(newYork).toLocalTime().toString().take(5),
        )
    }

    @Test
    fun offsetTimestampsAreAcceptedForTimedEvents() {
        val event = timedEvent(
            id = "offset",
            start = "2026-11-01T01:30:00-04:00",
            end = "2026-11-01T02:30:00-04:00",
        )

        assertEquals(
            listOf("offset"),
            eventsForLocalDate(listOf(event), LocalDate.of(2026, 11, 1), newYork).map { it.id },
        )
        assertEquals("2026-11-01T05:30:00Z", eventStartInstant(event).toString())
    }

    @Test
    fun allDayEventsKeepTheirSerializedLocalDateAcrossOffsetsAndDst() {
        val allDay = event(
            id = "all-day",
            start = "2026-03-08T00:00:00Z",
            end = "2026-03-10T00:00:00Z",
            isAllDay = true,
        )

        val newYorkDates = requireNotNull(allDay.nativeCalendarDates(newYork))
        val tokyoDates = requireNotNull(
            allDay.nativeCalendarDates(ZoneId.of("Asia/Tokyo"))
        )

        assertEquals(LocalDate.of(2026, 3, 8), newYorkDates.start)
        assertEquals(LocalDate.of(2026, 3, 10), newYorkDates.endExclusive)
        assertEquals(newYorkDates, tokyoDates)
        assertTrue(eventsForLocalDate(listOf(allDay), LocalDate.of(2026, 3, 9), newYork).isNotEmpty())
        assertFalse(eventsForLocalDate(listOf(allDay), LocalDate.of(2026, 3, 10), newYork).isNotEmpty())
    }

    @Test
    fun allDayEventsUseTheirOwnDateBoundaryInsteadOfTheDisplayZone() {
        val allDay = event(
            id = "all-day-shanghai",
            start = "2026-03-08T00:00:00+08:00",
            end = "2026-03-10T00:00:00+08:00",
            isAllDay = true,
        )

        val newYorkDates = requireNotNull(allDay.nativeCalendarDates(newYork))

        assertEquals(LocalDate.of(2026, 3, 8), newYorkDates.start)
        assertEquals(LocalDate.of(2026, 3, 10), newYorkDates.endExclusive)
        assertTrue(
            eventsForLocalDate(listOf(allDay), LocalDate.of(2026, 3, 8), newYork).isNotEmpty(),
        )
        assertFalse(
            eventsForLocalDate(listOf(allDay), LocalDate.of(2026, 3, 10), newYork).isNotEmpty(),
        )
    }

    @Test
    fun allDayEventsWithoutAnExplicitEndCoverOnlyTheirStartDate() {
        val allDay = event(
            id = "single-all-day",
            start = "2026-12-31T00:00:00+08:00",
            end = "2026-12-31T00:00:00+08:00",
            isAllDay = true,
        )

        val dates = requireNotNull(allDay.nativeCalendarDates(ZoneId.of("Asia/Shanghai")))

        assertEquals(LocalDate.of(2026, 12, 31), dates.start)
        assertEquals(LocalDate.of(2027, 1, 1), dates.endExclusive)
    }

    @Test
    fun recurringOccurrencesFollowTheirLocalStartOnBothSidesOfDst() {
        val spring = event(
            id = "spring-occurrence",
            start = "2026-03-08T14:00:00Z",
            end = "2026-03-08T15:00:00Z",
        ).copy(rRule = "FREQ=WEEKLY", recurrenceId = "2026-03-08T14:00:00Z")
        val fall = event(
            id = "fall-occurrence",
            start = "2026-11-01T14:00:00Z",
            end = "2026-11-01T15:00:00Z",
        ).copy(rRule = "FREQ=WEEKLY", recurrenceId = "2026-11-01T14:00:00Z")

        assertEquals(
            listOf("spring-occurrence"),
            eventsForLocalDate(listOf(spring), LocalDate.of(2026, 3, 8), newYork).map { it.id },
        )
        assertEquals(
            "10:00",
            Instant.parse(spring.dtStart).atZone(newYork).toLocalTime().toString().take(5),
        )
        assertEquals(
            listOf("fall-occurrence"),
            eventsForLocalDate(listOf(fall), LocalDate.of(2026, 11, 1), newYork).map { it.id },
        )
        assertEquals(
            "09:00",
            Instant.parse(fall.dtStart).atZone(newYork).toLocalTime().toString().take(5),
        )
    }

    @Test
    fun timedEventCrossingMidnightAppearsOnBothLocalDates() {
        val event = timedEvent(
            id = "overnight",
            start = "2026-11-01T23:30:00Z",
            end = "2026-11-02T00:30:00Z",
        )
        val range = NativeCalendarDateRange(
            LocalDate.of(2026, 11, 1),
            LocalDate.of(2026, 11, 3),
        )

        val grouped = calendarEventsByDate(listOf(event), range, ZoneId.of("UTC"))

        assertEquals(listOf("overnight"), grouped[LocalDate.of(2026, 11, 1)]?.map { it.id })
        assertEquals(listOf("overnight"), grouped[LocalDate.of(2026, 11, 2)]?.map { it.id })
    }

    @Test
    fun recurringOccurrencesAreGroupedByServerExpandedStartWithoutLocalRruleExpansion() {
        val first = event(
            id = "occurrence-1",
            start = "2026-11-01T09:00:00Z",
            end = "2026-11-01T10:00:00Z",
        ).copy(rRule = "FREQ=DAILY", recurrenceId = "2026-11-01T09:00:00Z")
        val second = event(
            id = "occurrence-2",
            start = "2026-11-02T09:00:00Z",
            end = "2026-11-02T10:00:00Z",
        ).copy(rRule = "FREQ=DAILY", recurrenceId = "2026-11-02T09:00:00Z")

        val range = NativeCalendarDateRange(
            LocalDate.of(2026, 11, 1),
            LocalDate.of(2026, 11, 5),
        )
        val grouped = calendarEventsByDate(listOf(second, first), range, ZoneId.of("UTC"))

        assertEquals(listOf("occurrence-1"), grouped[LocalDate.of(2026, 11, 1)]?.map { it.id })
        assertEquals(listOf("occurrence-2"), grouped[LocalDate.of(2026, 11, 2)]?.map { it.id })
        assertTrue(grouped[LocalDate.of(2026, 11, 3)].orEmpty().isEmpty())
    }

    @Test
    fun queryWindowUsesLocalMidnightAndIncludesBothDstTransitions() {
        val spring = nativeWorkbenchRange(
            LocalDate.of(2026, 3, 8),
            LocalDate.of(2026, 3, 9),
            newYork,
        )
        val fall = nativeWorkbenchRange(
            LocalDate.of(2026, 11, 1),
            LocalDate.of(2026, 11, 2),
            newYork,
        )

        assertEquals(Duration.ofHours(23), Duration.between(
            Instant.parse(spring.start),
            Instant.parse(spring.endExclusive),
        ))
        assertEquals(Duration.ofHours(25), Duration.between(
            Instant.parse(fall.start),
            Instant.parse(fall.endExclusive),
        ))
    }

    @Test
    fun explicitAllDayDatesWinAcrossMonthAndDstInEveryDisplayZone() {
        val item = event("explicit", "2026-10-30T16:00:00Z", "2026-11-02T16:00:00Z", true)
            .copy(allDayStartDate = "2026-10-31", allDayEndDateExclusive = "2026-11-03")
        val expected = NativeCalendarEventDates(LocalDate.parse("2026-10-31"), LocalDate.parse("2026-11-03"))
        for (zone in listOf(newYork, ZoneId.of("Asia/Shanghai"))) {
            assertEquals(expected, item.nativeCalendarDates(zone))
            assertEquals("全天 · 10月31日 – 11月2日", formatCalendarEventRange(item, zone))
            assertTrue(eventsForLocalDate(listOf(item), expected.endExclusive, zone).isEmpty())
        }
    }

    @Test
    fun legacyAllDayUtcUsesSourceZoneBeforeTheSerializedOffset() {
        val item = event("legacy", "2026-01-31T16:00:00Z", "2026-02-01T16:00:00Z", true)
        val expected = NativeCalendarEventDates(LocalDate.parse("2026-02-01"), LocalDate.parse("2026-02-02"))
        assertEquals(expected, item.copy(timeZoneId = "Asia/Shanghai").nativeCalendarDates(newYork))
        assertEquals(expected, item.copy(sourceTimeZoneId = "Asia/Shanghai").nativeCalendarDates(newYork))
    }

    @Test
    fun unknownSourceZoneUsesRecordedOffsetAndLongTimedEventKeepsMidnightExclusive() {
        val item = event("unknown", "2026-02-01T00:00:00+08:00", "2026-02-02T00:00:00+08:00", true)
            .copy(timeZoneId = "unknown/location")
        assertEquals("全天 · 2月1日", formatCalendarEventRange(item, newYork))
        assertEquals("全天 · 2月1日 – 2月2日", formatCalendarEventRange(
            item.copy(dtEnd = "2026-02-02T01:30:00+08:00"), newYork))
        val timed = event("long", "2026-10-31T00:00:00-04:00", "2026-11-02T00:00:00-05:00")
        assertEquals(NativeCalendarEventDates(LocalDate.parse("2026-10-31"), LocalDate.parse("2026-11-02")),
            timed.nativeCalendarDates(newYork))
        assertEquals("10-31 00:00 – 11-02 00:00", formatCalendarEventRange(timed, newYork))
    }

    @Test
    fun listUsesOriginalStartGroupsAndStableOccurrenceOrderAtBothWindowEdges() {
        val window = NativeCalendarViewState(NativeCalendarViewMode.List, LocalDate.parse("2026-02-04")).dateRange()
        assertEquals(NativeCalendarDateRange(LocalDate.parse("2026-02-02"), LocalDate.parse("2026-03-02")), window)
        val carry = timedEvent("carry", "2026-01-31T20:00:00Z", "2026-02-03T00:00:00Z")
        val ended = carry.copy(id = "ended", dtEnd = "2026-02-02T00:00:00Z")
        val next = timedEvent("next", "2026-03-02T00:00:00Z", "2026-03-02T01:00:00Z")
        val early = timedEvent("series", "2026-02-03T09:00:00Z", "2026-02-03T10:00:00Z")
            .copy(recurrenceId = "2026-02-03T09:00:00Z")
        val late = early.copy(dtStart = "2026-02-03T11:00:00Z", dtEnd = "2026-02-03T12:00:00Z",
            recurrenceId = "2026-02-03T11:00:00Z")
        val groups = calendarListGroups(listOf(next, late, carry, ended, early, carry, early), window, ZoneId.of("UTC"))
        assertEquals(listOf(LocalDate.parse("2026-01-31"), LocalDate.parse("2026-02-03")), groups.keys.toList())
        assertEquals(listOf(carry, early, late), groups.values.flatten())
    }

    @Test
    fun plannedAndExecutedSegmentsUsePublishedStatusAndTheirOwnIdentityNamespace() {
        val first = LocalDate.parse("2026-03-02")
        val range = NativeCalendarDateRange(first, first.plusDays(1))
        val statuses = listOf("planned", "active", "paused", "completed", "cancelled", "unknown")
        val segments = statuses.map { status ->
            CalendarLayerItem(
                id = "task-segment:$status", objectId = status, objectType = "task-segment", layer = "task-segments",
                startsAt = "2026-03-01T15:00:00Z", endsAt = "2026-03-01T17:00:00Z", status = status,
                color = "#22C55E", source = "manual", title = "同名记录", requiresConfirmation = false,
            )
        }
        val event = timedEvent("planned", "2026-03-01T16:30:00Z", "2026-03-01T16:40:00Z")
        val outside = segments.first().copy(objectId = "outside", endsAt = "2026-03-01T16:00:00Z")
        val window = NativeCalendarWindow(listOf(event), segments + outside + segments.first())
        val day = window.page(range, NativeCalendarLayer.all, byStartDate = false)
        assertEquals(6, day.count)
        assertEquals(setOf("event-planned", "segment-planned", "segment-active", "segment-paused",
            "segment-completed", "segment-cancelled"), day.byDate.getValue(first).map { it.key }.toSet())
        val actual = window.page(range, setOf(NativeCalendarLayer.Actual), byStartDate = true)
        assertEquals(setOf(first.minusDays(1)), actual.byDate.keys)
        assertEquals(setOf("active", "paused", "completed", "cancelled"), actual.byDate.values.flatten().map { it.id }.toSet())
        assertTrue(actual.byDate.values.flatten().all { it.timeLabel == "03-01 23:00 – 03-02 01:00" })
        assertEquals(0, window.page(range, emptySet(), byStartDate = true).count)
    }

    private fun timedEvent(id: String, start: String, end: String) = event(
        id = id,
        start = start,
        end = end,
    )

    private fun event(
        id: String,
        start: String,
        end: String,
        isAllDay: Boolean = false,
    ) = EventResponse(
        calendarId = "cal-1",
        dtEnd = end,
        dtStart = start,
        id = id,
        isAllDay = isAllDay,
        source = "local",
        status = "CONFIRMED",
        title = id,
        uid = "uid-$id",
    )
}
