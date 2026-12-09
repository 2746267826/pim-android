package com.pim.app.nativework

import com.pim.core.contract.EventResponse
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

enum class NativeCalendarViewMode(val label: String) {
    Day("日"),
    Week("周"),
    Month("月"),
    List("列表"),
}

internal const val CALENDAR_LIST_WINDOW_DAYS = 28L
internal val nativeCalendarZone: ZoneId = ZoneId.of("Asia/Shanghai")

data class NativeCalendarReadingPosition(val key: String?, val index: Int, val offset: Int)

data class NativeCalendarListState(
    val start: LocalDate,
    val endExclusive: LocalDate = start,
    val window: NativeCalendarWindow = NativeCalendarWindow(),
    val error: String? = null,
    val retryRefresh: Boolean = false,
    val readingPosition: NativeCalendarReadingPosition? = null,
) {
    val loaded: Boolean get() = endExclusive > start
}

data class NativeCalendarViewState(
    val mode: NativeCalendarViewMode = NativeCalendarViewMode.Day,
    val anchorDate: LocalDate = LocalDate.now(nativeCalendarZone),
)

data class NativeCalendarDateRange(
    val start: LocalDate,
    val endExclusive: LocalDate,
) {
    init {
        require(endExclusive.isAfter(start)) { "日历范围结束日期必须晚于开始日期。" }
    }

    val dates: List<LocalDate>
        get() = generateSequence(start) { current ->
            current.plusDays(1).takeIf { it.isBefore(endExclusive) }
        }.toList()

    fun contains(date: LocalDate): Boolean =
        !date.isBefore(start) && date.isBefore(endExclusive)
}

data class NativeCalendarEventDates(
    val start: LocalDate,
    val endExclusive: LocalDate,
)

fun NativeCalendarViewState.shift(delta: Int): NativeCalendarViewState {
    if (delta == 0) return this
    return copy(
        anchorDate = when (mode) {
            NativeCalendarViewMode.Day -> anchorDate.plusDays(delta.toLong())
            NativeCalendarViewMode.Week, NativeCalendarViewMode.List -> anchorDate.plusWeeks(delta.toLong())
            NativeCalendarViewMode.Month -> anchorDate.plusMonths(delta.toLong())
        }
    )
}

fun NativeCalendarViewState.goToToday(today: LocalDate): NativeCalendarViewState =
    copy(anchorDate = today)

fun NativeCalendarViewState.goToDate(date: LocalDate): NativeCalendarViewState =
    copy(anchorDate = date)

fun NativeCalendarViewState.openDay(date: LocalDate): NativeCalendarViewState =
    copy(mode = NativeCalendarViewMode.Day, anchorDate = date)

fun NativeCalendarViewState.withMode(mode: NativeCalendarViewMode): NativeCalendarViewState =
    copy(mode = mode)

/**
 * Day and week pages use their natural local calendar bounds. A month page uses
 * the complete Monday-to-Sunday grid so events in the leading/trailing cells
 * remain visible. LocalDate.plusMonths clamps Jan 31 to Feb 28/29.
 */
fun NativeCalendarViewState.dateRange(): NativeCalendarDateRange = when (mode) {
    NativeCalendarViewMode.Day -> NativeCalendarDateRange(
        start = anchorDate,
        endExclusive = anchorDate.plusDays(1),
    )
    NativeCalendarViewMode.Week, NativeCalendarViewMode.List -> {
        val start = anchorDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val days = if (mode == NativeCalendarViewMode.List) CALENDAR_LIST_WINDOW_DAYS else 7L
        NativeCalendarDateRange(start = start, endExclusive = start.plusDays(days))
    }
    NativeCalendarViewMode.Month -> {
        val month = YearMonth.from(anchorDate)
        val start = month.atDay(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val lastDay = month.atEndOfMonth()
        val endExclusive = lastDay.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY)).plusDays(1)
        NativeCalendarDateRange(start = start, endExclusive = endExclusive)
    }
}

fun NativeCalendarViewState.periodTitle(): String {
    val range = dateRange()
    val endInclusive = range.endExclusive.minusDays(1)
    return when (mode) {
        NativeCalendarViewMode.Day -> {
            val weekday = anchorDate.dayOfWeek.getDisplayName(
                TextStyle.SHORT,
                Locale.SIMPLIFIED_CHINESE,
            )
            "${anchorDate.year}年${anchorDate.monthValue}月${anchorDate.dayOfMonth}日 $weekday"
        }
        NativeCalendarViewMode.Week -> if (range.start.year == endInclusive.year) {
            "${range.start.year}年${range.start.monthValue}月${range.start.dayOfMonth}日 – " +
                "${endInclusive.monthValue}月${endInclusive.dayOfMonth}日"
        } else {
            "${range.start.year}年${range.start.monthValue}月${range.start.dayOfMonth}日 – " +
                "${endInclusive.year}年${endInclusive.monthValue}月${endInclusive.dayOfMonth}日"
        }
        NativeCalendarViewMode.Month -> "${anchorDate.year}年${anchorDate.monthValue}月"
        NativeCalendarViewMode.List -> "${range.start.year}年${range.start.monthValue}月${range.start.dayOfMonth}日起"
    }
}

fun EventResponse.nativeCalendarDates(zoneId: ZoneId): NativeCalendarEventDates? {
    if (isAllDay == true) {
        val explicitStart = parseCalendarDate(allDayStartDate)
        val explicitEnd = parseCalendarDate(allDayEndDateExclusive)
        if (explicitStart != null && explicitEnd != null && explicitEnd > explicitStart) {
            return NativeCalendarEventDates(explicitStart, explicitEnd)
        }
        val sourceZone = calendarSourceZone(timeZoneId) ?: calendarSourceZone(sourceTimeZoneId)
        val start = explicitStart ?: allDayLocalDate(dtStart, sourceZone) ?: return null
        val endExclusive = explicitEnd?.takeIf { it > start }
            ?: allDayLocalDate(dtEnd, sourceZone, exclusiveEnd = true)?.takeIf { it > start }
            ?: start.plusDays(1)
        return NativeCalendarEventDates(start = start, endExclusive = endExclusive)
    }

    return timedCalendarDates(dtStart, dtEnd, zoneId)
}

internal fun timedCalendarDates(start: String, end: String, zoneId: ZoneId): NativeCalendarEventDates? {
    val startInstant = parseCalendarInstant(start) ?: return null
    val endInstant = parseCalendarInstant(end) ?: return null
    val startDate = startInstant.atZone(zoneId).toLocalDate()
    val endLocal = endInstant.atZone(zoneId)
    val endExclusive = if (endInstant == endLocal.toLocalDate().atStartOfDay(zoneId).toInstant()) {
        endLocal.toLocalDate()
    } else {
        endLocal.toLocalDate().plusDays(1)
    }
    return NativeCalendarEventDates(
        start = startDate,
        endExclusive = if (endExclusive.isAfter(startDate)) endExclusive else startDate.plusDays(1),
    )
}

private fun parseCalendarDate(raw: String?): LocalDate? =
    raw?.let { runCatching { LocalDate.parse(it.trim()) }.getOrNull() }

private fun calendarSourceZone(raw: String?): ZoneId? {
    val id = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { ZoneId.of(id) }.getOrNull() ?: runCatching {
        android.icu.util.TimeZone.getIDForWindowsID(id, null)?.let(ZoneId::of)
    }.getOrNull()
}

// Legacy timestamps describe midnight at the source. If its zone is unknown, the
// recorded offset is still meaningful even on a device in another time zone.
private fun allDayLocalDate(raw: String, sourceZone: ZoneId?, exclusiveEnd: Boolean = false): LocalDate? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    return runCatching {
        val time = OffsetDateTime.parse(value)
        val zone = sourceZone ?: time.offset
        val day = time.atZoneSameInstant(zone).toLocalDate()
        if (exclusiveEnd && time.toInstant() != day.atStartOfDay(zone).toInstant()) day.plusDays(1) else day
    }
        .recoverCatching {
            val local = LocalDateTime.parse(value)
            val day = local.toLocalDate()
            if (exclusiveEnd && local.toLocalTime() != LocalTime.MIDNIGHT) day.plusDays(1) else day
        }
        .recoverCatching { LocalDate.parse(value) }
        .getOrNull()
}

fun calendarEventsByDate(
    events: List<EventResponse>,
    range: NativeCalendarDateRange,
    zoneId: ZoneId,
): Map<LocalDate, List<EventResponse>> {
    return calendarEventGroups(events, range, zoneId, byStartDate = false)
}

fun eventsForLocalDate(
    events: List<EventResponse>,
    date: LocalDate,
    zoneId: ZoneId,
): List<EventResponse> = calendarEventsByDate(
    events, NativeCalendarDateRange(date, date.plusDays(1)), zoneId,
)[date].orEmpty()

// The published id identifies the expanded occurrence. Legacy responses may reuse
// an event id for several original recurrence instants.
internal fun EventResponse.calendarOccurrenceKey(): String =
    recurrenceId?.takeIf { it.isNotBlank() }?.let { "$id@${parseCalendarInstant(it) ?: it}" } ?: id

internal fun calendarListGroups(
    events: List<EventResponse>,
    range: NativeCalendarDateRange,
    zoneId: ZoneId,
): Map<LocalDate, List<EventResponse>> {
    return calendarEventGroups(events, range, zoneId, byStartDate = true)
}

private fun calendarEventGroups(
    events: List<EventResponse>,
    range: NativeCalendarDateRange,
    zoneId: ZoneId,
    byStartDate: Boolean,
): Map<LocalDate, List<EventResponse>> =
    NativeCalendarWindow(events).page(range, setOf(NativeCalendarLayer.Events), byStartDate, zoneId)
        .byDate.mapValues { (_, rows) -> rows.mapNotNull { it.event } }

fun eventStartInstant(event: EventResponse): Instant? =
    parseCalendarInstant(event.dtStart)

internal fun parseCalendarInstant(raw: String): Instant? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    return runCatching { Instant.parse(value) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
}

fun localDateToDatePickerMillis(date: LocalDate): Long =
    date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

fun datePickerMillisToLocalDate(millis: Long): LocalDate =
    Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()

fun formatCalendarEventRange(event: EventResponse, zoneId: ZoneId): String {
    if (event.isAllDay == true) {
        val dates = event.nativeCalendarDates(zoneId) ?: return "${event.dtStart} – ${event.dtEnd}"
        val endInclusive = dates.endExclusive.minusDays(1)
        val pattern = if (dates.start.year == endInclusive.year) "M月d日" else "yyyy年M月d日"
        val formatter = DateTimeFormatter.ofPattern(pattern, Locale.SIMPLIFIED_CHINESE)
        return if (dates.start == endInclusive) {
            "全天 · ${formatter.format(dates.start)}"
        } else {
            "全天 · ${formatter.format(dates.start)} – ${formatter.format(endInclusive)}"
        }
    }
    return formatTimedCalendarRange(event.dtStart, event.dtEnd, zoneId)
}

internal fun formatTimedCalendarRange(rawStart: String, rawEnd: String, zoneId: ZoneId): String {
    val start = parseCalendarInstant(rawStart)
    val end = parseCalendarInstant(rawEnd)
    if (start == null || end == null) return "$rawStart – $rawEnd"
    val pattern = if (start.atZone(zoneId).year == end.atZone(zoneId).year) "MM-dd HH:mm" else "yyyy-MM-dd HH:mm"
    val formatter = DateTimeFormatter.ofPattern(pattern, Locale.SIMPLIFIED_CHINESE).withZone(zoneId)
    return "${formatter.format(start)} – ${formatter.format(end)}"
}
