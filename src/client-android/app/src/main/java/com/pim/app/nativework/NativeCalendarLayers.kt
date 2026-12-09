package com.pim.app.nativework

import com.pim.core.contract.CalendarLayerItem
import com.pim.core.contract.EventResponse
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class NativeCalendarLayer(val label: String, val tag: String) {
    Events("日程", "events"),
    Planned("任务安排", "planned"),
    Actual("实际执行", "actual");

    companion object {
        val all = entries.toSet()
    }
}

/** Both reads belong to the same half-open window and are committed together. */
data class NativeCalendarWindow(
    val events: List<EventResponse> = emptyList(),
    val segments: List<CalendarLayerItem> = emptyList(),
)

internal data class NativeCalendarItem(
    val key: String,
    val id: String,
    val layer: NativeCalendarLayer,
    val title: String,
    val dates: NativeCalendarEventDates,
    val start: Instant?,
    val timeLabel: String,
    val event: EventResponse? = null,
) {
    val tag: String get() = if (event == null) "native-calendar-segment-$id" else "native-calendar-event-$id"
}

internal data class NativeCalendarPage(
    val count: Int,
    val byDate: Map<LocalDate, List<NativeCalendarItem>>,
)

private fun CalendarLayerItem.calendarLayer(): NativeCalendarLayer? {
    if (layer != "task-segments" || objectType != "task-segment") return null
    return when (status) {
        "planned" -> NativeCalendarLayer.Planned
        "active", "paused", "completed", "cancelled" -> NativeCalendarLayer.Actual
        else -> null
    }
}

private val calendarItemOrder = compareByDescending<NativeCalendarItem> { it.event?.isAllDay == true }
    .thenBy { it.start }
    .thenBy { it.title }
    .thenBy { it.key }

internal fun NativeCalendarWindow.page(
    range: NativeCalendarDateRange,
    visible: Set<NativeCalendarLayer>,
    byStartDate: Boolean,
    zone: ZoneId = nativeCalendarZone,
): NativeCalendarPage {
    val items = buildList {
        if (NativeCalendarLayer.Events in visible) {
            for (event in events) {
                val dates = event.nativeCalendarDates(zone) ?: continue
                add(NativeCalendarItem(
                    key = "event-${event.calendarOccurrenceKey()}",
                    id = event.id,
                    layer = NativeCalendarLayer.Events,
                    title = event.title,
                    dates = dates,
                    start = eventStartInstant(event),
                    timeLabel = formatCalendarEventRange(event, zone),
                    event = event,
                ))
            }
        }
        for (segment in segments) {
            val layer = segment.calendarLayer() ?: continue
            if (layer !in visible) continue
            val dates = timedCalendarDates(segment.startsAt, segment.endsAt, zone) ?: continue
            add(NativeCalendarItem(
                key = "segment-${segment.objectId}",
                id = segment.objectId,
                layer = layer,
                title = segment.title,
                dates = dates,
                start = parseCalendarInstant(segment.startsAt),
                timeLabel = formatTimedCalendarRange(segment.startsAt, segment.endsAt, zone),
            ))
        }
    }.filter { it.dates.start < range.endExclusive && it.dates.endExclusive > range.start }
        .distinctBy { it.key }
        .sortedWith(calendarItemOrder)

    val grouped = sortedMapOf<LocalDate, MutableList<NativeCalendarItem>>()
    if (!byStartDate) range.dates.forEach { grouped[it] = mutableListOf() }
    for (item in items) {
        if (byStartDate) {
            grouped.getOrPut(item.dates.start) { mutableListOf() }.add(item)
        } else {
            var date = maxOf(item.dates.start, range.start)
            val end = minOf(item.dates.endExclusive, range.endExclusive)
            while (date < end) {
                grouped.getValue(date).add(item)
                date = date.plusDays(1)
            }
        }
    }
    return NativeCalendarPage(items.size, grouped)
}
