package com.pim.app.nativework

import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class L05CalendarRepairAcceptanceTest : L05CalendarDeviceTest() {
    private val content get() = compose.onNodeWithTag("native-calendar-content")
    private val deviceZone get() = ZoneId.systemDefault().id

    private fun observe(label: String, vararg values: Pair<String, Any>) {
        val record = JSONObject().put("label", label).put("zone", deviceZone)
        for ((key, value) in values) record.put(key, value)
        qa("observation?data=" + Uri.encode(record.toString()))
    }

    private fun texts(matcher: SemanticsMatcher): List<String> =
        compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }

    private fun reads(key: String): List<JSONObject> {
        val array = qa("summary").getJSONArray(key)
        return (0 until array.length()).map(array::getJSONObject)
    }

    private fun JSONObject.instant(key: String): Instant = OffsetDateTime.parse(getString(key)).toInstant()

    private fun countText(view: String): String = texts(hasText("${view}视图 · ", substring = true)).singleOrNull().orEmpty()

    private fun showControls() {
        content.performScrollToIndex(0)
        compose.onNodeWithTag("native-calendar-mode-day").assertExists()
    }

    private fun control(layer: String) = compose.onNodeWithTag("native-calendar-layer-$layer")

    private fun toggle(layer: String) {
        control(layer).assertIsDisplayed().performClick()
    }

    private fun segment(id: String, interval: String, kind: String) {
        content.performScrollToKey("segment-$id")
        val card = hasTestTag("native-calendar-segment-$id")
        val actual = texts(hasAnyAncestor(card))
        observe("segment", "id" to id, "texts" to JSONArray(actual))
        compose.onNode(card).assertIsDisplayed()
        assertTrue("Segment $id title: $actual", "L05 跨窗计划" in actual)
        assertTrue("Segment $id kind: $actual", kind in actual)
        assertTrue("Segment $id interval: $actual", interval in actual)
    }

    @Test
    fun bothSegmentsShareTheEventWindowsAndKeepIndependentVisibilityAcrossViews() {
        val fixture = qa("fixture")
        val plan = fixture.getString("planId")
        val actual = fixture.getString("segmentId")
        assertNotEquals(plan, actual)
        pick(LocalDate.parse("2026-02-04"))
        mode("list")
        compose.waitUntil(20_000) { countText("列表") in setOf("列表视图 · 109 项", "列表视图 · 111 项") }
        val before = countText("列表")
        content.performScrollToKey("list-more")
        click("native-calendar-more")
        compose.waitUntil(20_000) { reads("reads").any { it.instant("start") == Instant.parse("2026-03-01T16:00:00Z") } }
        showControls()
        compose.waitUntil(20_000) { countText("列表") != before && countText("列表").isNotBlank() }
        val after = countText("列表")
        val starts = listOf("2026-02-01T16:00:00Z", "2026-03-01T16:00:00Z")
        val ends = listOf("2026-03-01T16:00:00Z", "2026-03-29T16:00:00Z")
        val layers = reads("layerReads").filter { r -> starts.indices.any { i ->
            r.instant("start") == Instant.parse(starts[i]) && r.instant("end") == Instant.parse(ends[i])
        } }
        observe("merged-list", "first" to before, "merged" to after, "rangeReads" to layers.size,
            "planId" to plan, "actualId" to actual)
        assertEquals("Committed first window including both segments", "列表视图 · 111 项", before)
        assertEquals("111 different events plus two distinct segments", "列表视图 · 113 项", after)
        assertEquals(starts, layers.map { it.instant("start").toString() })
        for ((index, layer) in layers.withIndex()) {
            assertEquals(Instant.parse(ends[index]), layer.instant("end"))
            assertEquals("task-segments", layer.getString("layers"))
            assertTrue(layer.getBoolean("authenticated"))
            val rows = layer.getJSONArray("rows")
            assertEquals(setOf(plan, actual), (0 until rows.length()).map { rows.getJSONObject(it).getString("objectId") }.toSet())
        }
        segment(plan, "03-01 22:00 – 03-03 00:00", "任务安排")
        segment(actual, "03-01 23:00 – 03-02 01:00", "实际执行")
        // With the event layer hidden, both cross-window segments must still have
        // exactly one selectable row each, even though their display titles match.
        toggle("events")
        showControls()
        expectText("列表视图 · 2 项")
        segment(plan, "03-01 22:00 – 03-03 00:00", "任务安排")
        segment(actual, "03-01 23:00 – 03-02 01:00", "实际执行")
        toggle("planned")
        showControls()
        expectText("列表视图 · 1 项")
        pick(LocalDate.parse("2026-03-02"))
        singleLayerAcrossViews("actual", actual, "planned", plan, "03-01 23:00 – 03-02 01:00")
        toggle("actual")
        showControls()
        expectText("列表视图 · 0 项")
        toggle("planned")
        singleLayerAcrossViews("planned", plan, "actual", actual, "03-01 22:00 – 03-03 00:00")
    }

    private fun singleLayerAcrossViews(enabled: String, id: String, disabled: String, hiddenId: String, interval: String) {
        for ((view, label) in listOf("day" to "日", "week" to "周", "month" to "月", "list" to "列表")) {
            showControls()
            mode(view)
            control("events").assertIsNotSelected()
            control(disabled).assertIsNotSelected()
            control(enabled).assertIsSelected()
            showControls()
            expectText("${label}视图 · 1 项")
            val row = hasTestTag("native-calendar-segment-$id")
            val target = when (view) {
                "list" -> {
                    content.performScrollToKey("segment-$id")
                    row
                }
                "day" -> {
                    content.performScrollToKey("calendar-day-segment-$id")
                    row
                }
                "month" -> {
                    val parent = hasTestTag("native-calendar-date-2026-03-02")
                    compose.onNode(parent).performScrollTo()
                    row and hasAnyAncestor(parent)
                }
                else -> {
                    val narrow = hasTestTag("native-calendar-week-narrow")
                    val parent = if (compose.onAllNodes(narrow).fetchSemanticsNodes().isNotEmpty()) narrow
                        else hasTestTag("native-calendar-week-column-2026-03-02")
                    row and hasAnyAncestor(parent)
                }
            }
            compose.waitUntil(15_000) {
                compose.onAllNodes(target, useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            compose.onNode(target, useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
            val summary = hasTestTag("native-calendar-summary-$id")
            val detail = texts(hasAnyAncestor(summary))
            assertTrue("Wrong $view summary for $id: $detail", "L05 跨窗计划" in detail && interval in detail)
            observe("$enabled-only", "mode" to view, "id" to id, "count" to 1, "texts" to JSONArray(detail))
            Espresso.pressBack()
            compose.onNodeWithTag("native-calendar-segment-$hiddenId").assertDoesNotExist()
        }
    }

    @Test
    fun selectedBeijingDayReadsAndOpensTheMidnightOccurrence() {
        assertEquals(InstrumentationRegistry.getArguments().getString("calendarExpectedZone"), deviceZone)
        val id = qa("fixture").getString("midnight")
        pick(LocalDate.parse("2026-03-02"))
        expectText("3月2日 周一")
        val wanted = Instant.parse("2026-03-01T16:00:00Z")
        val end = Instant.parse("2026-03-02T16:00:00Z")
        compose.waitUntil(20_000) { countText("日").let { it.isNotBlank() && it != "日视图 · 0 项" } }
        val read = reads("reads").last { it.instant("start").isBefore(Instant.parse("2026-03-03T00:00:00Z")) }
        val layerWindow = reads("layerReads").lastOrNull { it.instant("start") == wanted }
        val found = runCatching { content.performScrollToKey("calendar-day-$id") }.isSuccess
        val card = hasTestTag("native-calendar-event-$id")
        val ui = if (found) texts(hasAnyAncestor(card)) else emptyList()
        observe("beijing-day", "selected" to "2026-03-02", "id" to id, "found" to found,
            "start" to read.instant("start").toString(), "end" to read.instant("end").toString(),
            "layerWindow" to (layerWindow != null), "texts" to JSONArray(ui))
        assertEquals("Beijing day start on $deviceZone, event shown=$found", wanted, read.instant("start"))
        assertEquals(end, read.instant("end"))
        assertTrue("Missing occurrence $id in native day: $ui", found && "北京零点读书" in ui)
        val interval = "03-02 00:30 – 03-02 00:40"
        assertTrue("Clock labels on $deviceZone: $ui", interval in ui)
        assertEquals("Layer end on $deviceZone", end, layerWindow?.instant("end"))
        compose.onNode(card).performSemanticsAction(SemanticsActions.OnClick)
        val summary = hasTestTag("native-calendar-summary-$id")
        compose.onNode(summary).assertExists()
        val detail = texts(hasAnyAncestor(summary))
        assertTrue(detail.toString(), "北京零点读书" in detail && interval in detail)
        observe("midnight-summary", "id" to id, "texts" to JSONArray(detail))
    }

    @Test
    fun narrowMonthTitlesOpenTheMatchingAllDayOccurrenceAndDatesStillOpenDay() {
        val fixture = qa("fixture")
        val occurrences = fixture.getJSONArray("monthOccurrences")
        assertEquals(2, occurrences.length())
        assertNotEquals(occurrences.getJSONObject(0).getString("id"), occurrences.getJSONObject(1).getString("id"))
        pick(LocalDate.parse("2026-09-08"))
        mode("month")
        expectText("月视图 · 2 项")
        val bounds = content.getUnclippedBoundsInRoot()
        val width = (bounds.right - bounds.left).value
        assertTrue("Device viewport width $width dp", width > 0 && width < 600)
        for ((date, index) in listOf("2026-09-07" to 0, "2026-09-08" to 0, "2026-09-15" to 1)) {
            val cell = hasTestTag("native-calendar-date-$date")
            compose.onNode(cell).performScrollTo()
            val labels = texts(hasAnyAncestor(cell))
            val row = occurrences.getJSONObject(index)
            assertEquals(fixture.getString("monthSeries"), row.getString("master"))
            val id = row.getString("id")
            observe("month-cell", "date" to date, "id" to id, "widthDp" to width, "texts" to JSONArray(labels))
            assertTrue("At $width dp on $date the visible cell labels were $labels", labels.any { it.startsWith("巡检") })
            val title = compose.onNode(hasAnyAncestor(cell) and hasText("巡检", substring = true), useUnmergedTree = true)
            title.assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertTrue("First two title characters must fit at $width dp",
                layout.getLineEnd(0, visibleEnd = true) >= 2 && layout.getBoundingBox(1).right <= layout.size.width)
            title.performClick()
            val detail = hasTestTag("native-calendar-summary-$id")
            compose.onNode(detail).assertExists()
            val interval = if (index == 0) "全天 · 9月7日 – 9月9日" else "全天 · 9月14日 – 9月16日"
            val values = texts(hasAnyAncestor(detail))
            assertTrue("Occurrence $id: $values", "巡检交接" in values && interval in values)
            observe("month-summary", "date" to date, "id" to id, "texts" to JSONArray(values))
            Espresso.pressBack()
            compose.onNodeWithText("2026年9月").assertExists()
        }
        val cell = hasTestTag("native-calendar-date-2026-09-08")
        val number = compose.onNode(hasAnyAncestor(cell) and hasText("8") and hasClickAction(), useUnmergedTree = true)
        number.performScrollTo().assertIsDisplayed().performTouchInput { click(center) }
        expectText("9月8日 周二")
        expectText("日视图 · 1 项")
        observe("month-date", "date" to "2026-09-08", "count" to countText("日"))
    }

    @Test
    fun failedLayerAppendKeepsThePreviousRowsAndDelayedLayerReadCannotReplaceANewDay() {
        val firstDate = LocalDate.parse("2026-02-04")
        val fixture = qa("fixture")
        pick(firstDate)
        mode("list")
        expectText("列表视图 · 111 项")
        qa("window?action=fail-layer")
        content.performScrollToKey("list-more")
        click("native-calendar-more")
        compose.waitUntil(20_000) { qa("summary").getInt("faults") == 1 }
        expectText("重试加载")
        showControls()
        expectText("列表视图 · 111 项")
        observe("layer-error", "retained" to countText("列表"))
        segment(fixture.getString("planId"), "03-01 22:00 – 03-03 00:00", "任务安排")
        content.performScrollToKey("list-more")
        compose.onNodeWithText("重试加载").performClick()
        showControls()
        expectText("列表视图 · 113 项")
        observe("layer-retry", "retained" to countText("列表"))

        pick(firstDate)
        expectText("列表视图 · 111 项")
        qa("window?action=hold-layer")
        content.performScrollToKey("list-more")
        click("native-calendar-more")
        compose.waitUntil(20_000) { qa("summary").getInt("held") == 1 }
        try {
            mode("day")
            pick(LocalDate.parse("2026-09-08"))
            expectText("9月8日 周二")
            expectText("日视图 · 1 项")
        } finally {
            qa("window?action=release")
        }
        compose.waitUntil(20_000) { qa("summary").getInt("released") == 1 }
        expectText("9月8日 周二")
        expectText("日视图 · 1 项")
        val sept = fixture.getJSONArray("monthOccurrences").getJSONObject(0).getString("id")
        compose.onNodeWithTag("native-calendar-event-$sept").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("native-calendar-segment-${fixture.getString("segmentId")}").assertDoesNotExist()
        observe("late-layer", "visibleId" to sept, "date" to "2026-09-08")
    }
}
