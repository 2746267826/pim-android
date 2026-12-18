package com.pim.app.nativework

import android.content.Context
import android.os.Bundle
import android.os.Process
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.core.auth.TokenManager
import com.pim.core.settings.PimServerEndpoints
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestName

abstract class L05CalendarDeviceTest {
    protected val compose = createAndroidComposeRule<MainActivity>()
    protected val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext.applicationContext
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    private lateinit var server: PimServerEndpoints

    @get:Rule
    val testName = TestName()

    @get:Rule
    val calendarRules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val args = InstrumentationRegistry.getArguments()
            val base = args.getString("calendarQaApi")
            assumeTrue("L05 requires the isolated calendar host", base != null)
            server = PimServerEndpoints.from(requireNotNull(base))
            require(server.webOrigin.scheme == "http" && server.webOrigin.host == "127.0.0.1" &&
                server.webOrigin.port != 5858)
            val prefs = context.getSharedPreferences("pim_calendar_view", Context.MODE_PRIVATE)
            when (args.getString("calendarPreferenceFixture")) {
                "newProcessRestoresMonth" -> Unit
                "unknownModeFallsBackToDay" -> check(prefs.edit().putString("view", "not-a-mode").commit())
                "wrongTypeFallsBackToDay" -> check(prefs.edit().putInt("view", 77).commit())
                else -> check(prefs.edit().clear().commit())
            }
        }
    }).around(compose)

    @Before
    fun openCalendarFromWorkbench() {
        qa("window?action=reset&case=${testName.methodName}")
        val login = qa("device-login")
        val username = login.getString("username")
        if (TokenManager(context).snapshot().ownerName != username) {
            click("pim-nav-settings")
            compose.onNodeWithTag("settings-entry-account-server").performScrollTo().performClick()
            compose.onNode(hasSetTextAction() and hasText("API 地址")).performScrollTo()
                .performTextReplacement(server.apiBaseUrl.toString())
            Espresso.closeSoftKeyboard()
            compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
            compose.onNode(hasSetTextAction() and hasText("用户名")).performScrollTo().performTextReplacement(username)
            compose.onNode(hasSetTextAction() and hasText("密码")).performScrollTo()
                .performTextReplacement(login.getString("password"))
            Espresso.closeSoftKeyboard()
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText("登录") and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("登录", useUnmergedTree = true).performScrollTo().performClick()
            compose.waitUntil(25_000) { TokenManager(context).snapshot().ownerName == username }
        }
        enterWorkbench()
        click("native-workbench-calendar")
    }

    protected fun enterWorkbench() {
        click("pim-nav-more")
        compose.onNodeWithTag("pim-more-workbench").performScrollTo().performClick()
    }

    protected fun click(tag: String) = compose.onNodeWithTag(tag).performClick()
    protected fun mode(name: String) = click("native-calendar-mode-$name")

    protected fun qa(path: String): JSONObject {
        val request = Request.Builder().url("${server.trustedOrigin}/__qa/$path").build()
        return client.newCall(request).execute().use {
            check(it.isSuccessful) { "Calendar fixture HTTP ${it.code}" }
            JSONObject(requireNotNull(it.body).string())
        }
    }

    protected fun expectText(value: String) {
        compose.waitUntil(20_000) { compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(value).assertExists()
    }

    protected fun pick(date: LocalDate) {
        click("native-calendar-date-picker")
        val input = hasContentDescription("Switch to text input mode", ignoreCase = true) or
            hasContentDescription("切换到文本输入模式", substring = true)
        compose.onNode(input).performClick()
        val digits = android.text.format.DateFormat.getDateFormatOrder(context).joinToString("") { token ->
            when (token) {
                'd' -> "%02d".format(Locale.ROOT, date.dayOfMonth)
                'M' -> "%02d".format(Locale.ROOT, date.monthValue)
                'y' -> "%04d".format(Locale.ROOT, date.year)
                else -> error("Unsupported date token $token")
            }
        }
        compose.onNode(hasSetTextAction()).performTextReplacement(digits)
        Espresso.closeSoftKeyboard()
        compose.onNodeWithText("确定").performClick()
    }

    protected fun assertTodayInDayMode() {
        expectText("上一日")
        val date = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
        val title = date.format(DateTimeFormatter.ofPattern("yyyy年M月d日", Locale.ROOT))
        compose.onNodeWithText(title, substring = true).assertExists()
    }
}

// Each method runs in a fresh Android instrumentation process over the same installed data.
class L05CalendarColdStartTest : L05CalendarDeviceTest() {
    @Before
    fun recordProcess() {
        instrumentation.addResults(Bundle().apply { putString("calendarPid", Process.myPid().toString()) })
    }

    @Test
    fun firstOpenTodayAndSelectMonth() {
        assertTodayInDayMode()
        mode("month")
        expectText("上一月")
        val actual = compose.onNodeWithTag("native-calendar-layer-actual")
        actual.assertIsSelected().performClick()
        actual.assertIsNotSelected()
        click("native-workbench-tasks")
        click("native-workbench-calendar")
        expectText("上一月")
    }

    @Test
    fun newProcessRestoresMonth() {
        expectText("上一月")
        compose.onNodeWithTag("native-calendar-layer-actual").assertIsNotSelected()
        compose.onNodeWithTag("native-calendar-layer-planned").assertIsSelected()
        compose.onNodeWithTag("native-calendar-layer-events").assertIsSelected()
    }

    @Test
    fun unknownModeFallsBackToDay() = assertTodayInDayMode()

    @Test
    fun wrongTypeFallsBackToDay() = assertTodayInDayMode()
}

class L05CalendarIsolatedAcceptanceTest : L05CalendarDeviceTest() {
    private val selected = LocalDate.of(2026, 2, 4)
    private val list get() = compose.onNodeWithTag("native-calendar-content")

    private fun openList(date: LocalDate = selected) {
        pick(date)
        mode("list")
    }

    private fun revealEvent(id: String, title: String, recurrence: Instant? = null) {
        val key = if (recurrence == null) id else "$id@$recurrence"
        compose.waitUntil(15_000) {
            runCatching { list.performScrollToKey("event-$key") }.isSuccess
        }
        val card = hasTestTag("native-calendar-event-$id")
        compose.onNode(card).assertIsDisplayed()
        compose.onNode(hasText(title) and hasAnyAncestor(card), useUnmergedTree = true).assertExists()
    }

    private fun reachFooter() = list.performScrollToKey("list-more")

    private fun append() {
        reachFooter()
        compose.onNodeWithTag("native-calendar-more").performClick()
    }

    private fun waitForCounter(counter: String) {
        compose.waitUntil(20_000) { qa("summary").getInt(counter) > 0 }
    }

    @Test
    fun publishedSeriesAndBothPagesAppearOnceAtTheirActualStarts() {
        val fixture = qa("fixture")
        openList()
        expectText("列表视图 · 111 项")
        val reads = qa("summary").getJSONArray("reads")
        val firstWeekPages = (0 until reads.length()).map(reads::getJSONObject).filter {
            Instant.parse(it.getString("start").replace("+00:00", "Z")) == Instant.parse("2026-02-01T16:00:00Z") &&
                it.getInt("totalPages") == 2 && it.getBoolean("authenticated")
        }
        assertEquals(listOf(1, 2), firstWeekPages.map { it.getInt("page") })
        val carry = fixture.getString("carry")
        list.performScrollToKey("date-2026-02-01")
        expectText("2月1日 周日")
        revealEvent(carry, "L05 跨入事项")
        expectText("全天 · 2月1日 – 2月3日")
        val occurrences = fixture.getJSONArray("occurrences")
        assertEquals(3, occurrences.length())
        for (i in 0 until occurrences.length()) {
            val occurrence = occurrences.getJSONObject(i)
            val day = 10 + i
            assertEquals(fixture.getString("series"), occurrence.getString("master"))
            val scheduled = Instant.parse("2026-02-${day}T01:00:00Z")
            assertEquals(scheduled,
                java.time.OffsetDateTime.parse(occurrence.getString("recurrence")).toInstant())
            revealEvent(occurrence.getString("id"), "L05 三次组会", scheduled)
            expectText("02-$day 09:00 – 02-$day 10:00")
        }
        // Loading fails after the real second-window read. Retry the same window in place.
        qa("window?action=fail")
        val spanning = fixture.getString("spanning")
        revealEvent(spanning, "L05 跨窗计时")
        list.performTouchInput { swipeUp() }
        waitForCounter("faults")
        reachFooter()
        expectText("重试加载")
        revealEvent(spanning, "L05 跨窗计时")
        val spanningCard = hasTestTag("native-calendar-event-$spanning")
        compose.onNode(hasAnyAncestor(spanningCard) and hasText("03-01 22:00 – 03-03 00:00"), useUnmergedTree = true)
            .assertExists()
        reachFooter()
        compose.onNodeWithText("重试加载").performClick()
        val next = fixture.getString("next")
        compose.waitUntil(20_000) {
            val rows = qa("summary").getJSONArray("reads")
            (0 until rows.length()).map(rows::getJSONObject).any {
                !it.getBoolean("fail") && it.getJSONArray("ids").let { ids ->
                    (0 until ids.length()).any { idx -> ids.getString(idx) == next }
                }
            }
        }
        revealEvent(next, "L05 相邻窗口")
        expectText("03-02 00:00 – 03-02 01:00")
        click("native-calendar-event-$next")
        expectText("日程摘要")
        Espresso.pressBack()
        compose.onNodeWithTag("native-calendar-event-$next").assertIsDisplayed()
        // The mode selector remains reachable while reading far beyond the initial segment.
        mode("month")
        mode("list")
        compose.onNodeWithTag("native-calendar-event-$next").assertIsDisplayed()
        click("native-workbench-tasks")
        click("native-workbench-calendar")
        compose.onNodeWithTag("native-calendar-event-$next").assertIsDisplayed()
        Espresso.pressBack()
        compose.onNodeWithTag("pim-more-workbench").performScrollTo().performClick()
        compose.onNodeWithTag("native-calendar-event-$next").assertIsDisplayed()
        list.performScrollToIndex(0)
        expectText("列表视图 · 113 项")
    }

    @Test
    fun isolatedServiceReturnsTheSamePlanAndActualSegmentAcrossBothWindows() {
        val fixture = qa("fixture")
        assertEquals(0, fixture.getInt("plannedStartFilterCount"))
        assertEquals(2, fixture.getInt("perTaskSegmentCount"))
        val windows = fixture.getJSONArray("layerWindows")
        val expected = listOf("2026-02-01T16:00:00Z", "2026-03-01T16:00:00Z", "2026-03-29T16:00:00Z")
        assertEquals(2, windows.length())
        for (i in 0 until windows.length()) {
            val window = windows.getJSONObject(i)
            assertEquals(expected[i], window.getString("from"))
            assertEquals(expected[i + 1], window.getString("to"))
            val rows = window.getJSONArray("rows")
            val statuses = (0 until rows.length()).map(rows::getJSONObject).associate {
                assertEquals("task-segments", it.getString("layer"))
                it.getString("objectId") to it.getString("status")
            }
            assertEquals(mapOf(fixture.getString("planId") to "planned", fixture.getString("segmentId") to "completed"), statuses)
        }
    }

    @Test
    fun emptyFirstWindowCanReachAnEventInTheFollowingWindow() {
        openList(LocalDate.of(2025, 12, 30))
        expectText("本时间段暂无日程")
        append()
        val fixture = qa("fixture")
        revealEvent(fixture.getString("left"), "L05 左边界已结束")
        revealEvent(fixture.getString("carry"), "L05 跨入事项")
    }

    @Test
    fun lateWindowCannotReplaceTheSelectedDay() {
        openList()
        expectText("列表视图 · 111 项")
        qa("window?action=hold")
        append()
        waitForCounter("held")
        try {
            mode("day")
            pick(LocalDate.of(2026, 2, 3))
            expectText("2月3日 周二")
            expectText("L05 跨入事项")
        } finally {
            qa("window?action=release")
        }
        waitForCounter("released")
        expectText("2月3日 周二")
        compose.onNodeWithText("L05 相邻窗口").assertDoesNotExist()
    }

    @Test
    fun sameAllDayRangeSurvivesDayWeekMonthListAndDateNavigation() {
        val title = "L05 跨入事项"
        val carry = qa("fixture").getString("carry")
        val interval = "全天 · 2月1日 – 2月3日"
        pick(LocalDate.of(2026, 2, 3))
        expectText("日视图 · 5 项")
        val occurrence = hasTestTag("native-calendar-event-$carry")
        compose.onNode(hasAnyAncestor(occurrence) and hasText(interval), useUnmergedTree = true).assertExists()
        mode("week")
        expectText("周视图 · 29 项")
        val wide = compose.onAllNodes(hasTestTag("native-calendar-week-wide")).fetchSemanticsNodes().isNotEmpty()
        for (day in 2..4) {
            val date = LocalDate.of(2026, 2, day)
            val parent = if (wide) {
                hasTestTag("native-calendar-week-column-$date")
            } else {
                compose.onNodeWithTag("native-calendar-week-day-$date").performScrollTo().performClick()
                expectText("周视图 · 29 项")
                hasTestTag("native-calendar-week-narrow")
            }
            val eventTitle = compose.onNode(hasAnyAncestor(parent) and hasText(title), useUnmergedTree = true)
            if (day < 4) eventTitle.assertExists() else eventTitle.assertDoesNotExist()
        }
        mode("month")
        // Four daily paging fixtures occupy Feb 2–4. Only Feb 2 and 3 also
        // contain the all-day occurrence; Feb 4 is its exclusive end.
        for ((date, count) in listOf("2026-02-02" to 5, "2026-02-03" to 5, "2026-02-04" to 4)) {
            val cell = hasTestTag("native-calendar-date-$date")
            compose.onNode(cell).performScrollTo()
            // Wide cells show two titles and the remaining count. Narrow cells
            // show the total. Check the same expected count inside this date.
            val countInCell = hasAnyAncestor(cell) and (hasText("$count 项") or hasText("+${count - 2}"))
            compose.waitUntil(20_000) {
                compose.onAllNodes(countInCell, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        val februaryThird = hasTestTag("native-calendar-date-2026-02-03")
        compose.onNode(februaryThird).performScrollTo()
        compose.onNode(hasAnyAncestor(februaryThird) and hasText("3"), useUnmergedTree = true).performClick()
        expectText("日视图 · 5 项")
        compose.onNode(hasAnyAncestor(occurrence) and hasText(interval), useUnmergedTree = true).assertExists()
        click("native-calendar-next")
        expectText("2月4日 周三")
        expectText("日视图 · 4 项")
        compose.onNode(occurrence).assertDoesNotExist()
        mode("list")
        revealEvent(carry, title)
        expectText(interval)
        mode("month")
        pick(LocalDate.of(2026, 1, 31))
        click("native-calendar-next")
        expectText("2026年2月")
        mode("day")
        expectText("2月28日 周六")
        click("native-calendar-today")
        assertTodayInDayMode()
    }
}
