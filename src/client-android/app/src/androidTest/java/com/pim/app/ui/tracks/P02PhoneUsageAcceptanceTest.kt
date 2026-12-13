package com.pim.app.ui.tracks

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.DeviceListDto
import com.pim.core.contract.MobileAppUsageSummaryDto
import com.pim.core.contract.MobileTimelineItemDto
import com.pim.core.contract.MobileTimelineResponse
import com.pim.core.contract.MobileUsageSummaryResponse
import java.time.LocalDate
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class P02PhoneUsageAcceptanceTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var previousTimeZone: TimeZone

    @Before
    fun useUtcDeviceTimeZone() {
        previousTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun restoreDeviceTimeZone() {
        TimeZone.setDefault(previousTimeZone)
    }

    @Test
    fun fallbackOnlyDayShowsCumulativeWithoutSpecificPeriodOrDrilldown() {
        val fallback = item("fallback-1", "fallback", durationSeconds = 180)
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            summary = summary(totalSeconds = 180, fallbackSeconds = 180),
            timeline = timeline(
                items = listOf(fallback),
                sessions = emptyList(),
                fallbackSummaries = listOf(fallback),
            ),
        )

        render(state(day))

        composeTestRule.onNodeWithTag("mobile-usage-fallback-notice")
            .assertTextContains("仅有时长汇总")
        composeTestRule.onNodeWithTag("mobile-usage-fallback-total")
            .assertTextContains("累计时长", substring = true)
        composeTestRule.onNodeWithTag("mobile-usage-session-section").assertDoesNotExist()
        composeTestRule.onNodeWithTag("mobile-usage-details-fallback-1").assertDoesNotExist()
        composeTestRule.onNodeWithText("11-01 10:00–10:01", substring = true).assertDoesNotExist()
    }

    @Test
    fun eventSessionShowsStartEndRangeAndOpensSessionDrilldown() {
        val session = item("session-1", "session", durationSeconds = 60)
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            summary = summary(totalSeconds = 0, fallbackSeconds = 0),
            timeline = timeline(items = listOf(session), sessions = listOf(session)),
        )

        render(state(day))

        composeTestRule.onNodeWithTag("mobile-usage-session-section").assertIsDisplayed()
        composeTestRule.onNodeWithTag("mobile-usage-session-time-session-1")
            .assertTextContains("11-01 10:00–10:01", substring = true)
        composeTestRule.onNodeWithTag("mobile-usage-details-session-1").performClick()
        composeTestRule.onNodeWithText("开始：11-01 10:00").assertExists()
        composeTestRule.onNodeWithText("结束：11-01 10:01").assertExists()
        composeTestRule.onNodeWithText("应用包：synthetic.app").assertExists()
    }

    @Test
    fun allDevicesShowsPerDeviceCumulativeAndNoSessionPeriods() {
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    eventSeconds = 3600,
                    eventSessionCount = 2,
                ),
                MobileUsageDeviceTotal(
                    deviceId = "device-b",
                    displayName = "Phone B",
                    fallbackSeconds = 1800,
                ),
            ),
        )

        render(state(day, selectedDeviceId = null))

        composeTestRule.onNodeWithTag("mobile-usage-scope")
            .assertTextContains("全部设备", substring = true)
        composeTestRule.onNodeWithTag("mobile-usage-all-device-scope").assertIsDisplayed()
        composeTestRule.onNodeWithText("Phone A · 累计 1小时0分").assertIsDisplayed()
        composeTestRule.onNodeWithText("Phone B · 累计 30分0秒").assertIsDisplayed()
        composeTestRule.onNodeWithText("仅有时长汇总", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("mobile-usage-session-section").assertDoesNotExist()
        composeTestRule.onNodeWithTag("mobile-usage-all-device-hint").assertIsDisplayed()
    }

    @Test
    fun blockFailureKeepsLoadedSessionsAndRetryStaysInTheBlock() {
        val session = item("session-1", "session", durationSeconds = 60)
        var retried: LocalDate? = null
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            summary = summary(totalSeconds = 0, fallbackSeconds = 0),
            timeline = timeline(items = listOf(session), sessions = listOf(session)),
            error = "读取更多手机使用记录失败：page timeout",
            retry = MobileUsageDayRetry.MORE,
        )

        render(state(day), onLoadMore = { retried = it })

        composeTestRule.onNodeWithTag("mobile-usage-session-session-1").assertIsDisplayed()
        composeTestRule.onNodeWithText("读取更多手机使用记录失败：page timeout").assertIsDisplayed()
        composeTestRule.onNodeWithTag("mobile-usage-day-retry-2026-11-01").performClick()
        assertEquals(LocalDate.parse("2026-11-01"), retried)
        composeTestRule.onNodeWithTag("mobile-usage-session-session-1").assertIsDisplayed()
    }

    @Test
    fun mixedSourceDayKeepsEventAppOutOfFallbackRows() {
        val session = item("session-1", "session", durationSeconds = 60)
        val fallback = item("fallback-1", "fallback", durationSeconds = 30)
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            summary = summary(totalSeconds = 90, fallbackSeconds = 30).copy(
                appRanking = listOf(
                    MobileAppUsageSummaryDto(
                        categoryName = null,
                        displayName = "Synthetic app",
                        foregroundSeconds = 90,
                        lastUsedAt = null,
                        launchCount = 1,
                        packageName = "synthetic.app",
                        sessionCount = 1,
                        share = 1.0,
                        source = "events",
                    ),
                ),
            ),
            timeline = timeline(
                items = listOf(session, fallback),
                sessions = listOf(session),
                fallbackSummaries = listOf(fallback),
            ),
        )

        render(state(day))

        composeTestRule.onNodeWithTag("mobile-usage-fallback-notice")
            .assertTextContains("含时长汇总", substring = true)
        composeTestRule.onNodeWithTag("mobile-usage-fallback-total")
            .assertTextContains("30秒", substring = true)
        composeTestRule.onNodeWithText("约1分30秒", substring = true).assertDoesNotExist()
        composeTestRule.onNodeWithTag("mobile-usage-session-time-session-1")
            .assertTextContains("11-01 10:00–10:01", substring = true)
    }

    @Test
    fun fallbackFirstPageWithServerSessionsIsNotLabelledFallbackOnly() {
        val fallback = item("fallback-1", "fallback", durationSeconds = 30)
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            summary = summary(totalSeconds = 30, fallbackSeconds = 30),
            timeline = timeline(
                items = listOf(fallback),
                sessions = emptyList(),
                fallbackSummaries = listOf(fallback),
            ).copy(hasMore = true, sessionTotalCount = 1),
        )

        render(state(day))

        composeTestRule.onNodeWithTag("mobile-usage-fallback-notice")
            .assertTextContains("含时长汇总", substring = true)
        composeTestRule.onNodeWithText("仅有时长汇总").assertDoesNotExist()
    }

    @Test
    fun allDevicesUsesSummaryCumulativeAndShowsPageCapTruncation() {
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    eventSeconds = 500,
                    eventSessionCount = 500,
                    truncated = true,
                    reportedTotalSeconds = 501,
                ),
            ),
        )

        render(state(day, selectedDeviceId = null))

        composeTestRule.onNodeWithText("Phone A · 累计 8分21秒").assertIsDisplayed()
        composeTestRule.onNodeWithText("时间线明细超过客户端单日上限，事件明细可能不完整。").assertIsDisplayed()
    }

    @Test
    fun zeroSummaryWithEventsShowsCumulativeAndFullDayTruncationWarning() {
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    eventSeconds = 60,
                    eventSessionCount = 1,
                    truncated = true,
                    reportedTotalSeconds = 0,
                ),
            ),
        )

        render(state(day, selectedDeviceId = null))

        composeTestRule.onNodeWithText("Phone A · 累计 1分0秒").assertIsDisplayed()
        composeTestRule.onNodeWithText("事件会话 1 个", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Phone A · 暂无使用记录").assertDoesNotExist()
        composeTestRule.onNodeWithText("记录超过客户端单日上限，累计可能不完整。").assertIsDisplayed()
    }

    @Test
    fun summaryCumulativeStaysVisibleWhenTimelineDetailFails() {
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    reportedTotalSeconds = 300,
                    detailError = "读取时间线明细失败：timeline timeout",
                ),
            ),
        )

        render(state(day, selectedDeviceId = null))

        composeTestRule.onNodeWithText("Phone A · 累计 5分0秒").assertIsDisplayed()
        composeTestRule.onNodeWithText("读取时间线明细失败：timeline timeout").assertIsDisplayed()
        composeTestRule.onNodeWithTag("mobile-usage-device-retry-device-a").assertIsDisplayed()
    }

    @Test
    fun laterPageFailureKeepsEventSourceAndPageError() {
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    eventSeconds = 60,
                    fallbackSeconds = 30,
                    eventSessionCount = 1,
                    timelineSessionTotalCount = 2,
                    reportedTotalSeconds = 90,
                    detailError = "读取第 2 页时间线失败：page two timeout",
                ),
            ),
        )

        render(state(day, selectedDeviceId = null))

        composeTestRule.onNodeWithText("事件会话 1 个", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("仅有时长汇总").assertDoesNotExist()
        composeTestRule.onNodeWithText("读取第 2 页时间线失败：page two timeout").assertIsDisplayed()
    }

    @Test
    fun knownServerEventsBypassFallbackOnlyNoticeOnDeviceCard() {
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    fallbackSeconds = 30,
                    timelineSessionTotalCount = 1,
                    reportedTotalSeconds = 30,
                    detailError = "读取第 2 页时间线失败：page two timeout",
                ),
            ),
        )

        render(state(day, selectedDeviceId = null))

        composeTestRule.onNodeWithText("仅有时长汇总").assertDoesNotExist()
        composeTestRule.onNodeWithText("服务端确认事件 1 个", substring = true).assertIsDisplayed()
    }

    @Test
    fun zeroSummaryMultiPageTotalShowsCombinedEventAndFallbackSources() {
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    eventSeconds = 50,
                    fallbackSeconds = 50,
                    eventSessionCount = 2,
                    timelineSessionTotalCount = 2,
                    reportedTotalSeconds = 0,
                ),
            ),
        )

        render(state(day, selectedDeviceId = null))

        composeTestRule.onNodeWithText("Phone A · 累计 1分40秒").assertIsDisplayed()
        composeTestRule.onNodeWithText("事件会话 2 个", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("时长汇总 50秒", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Phone A · 暂无使用记录").assertDoesNotExist()
        composeTestRule.onNodeWithText("仅有时长汇总").assertDoesNotExist()
    }

    @Test
    fun zeroSummaryTimelineFailureKeepsPreviouslyShownDeviceCumulative() {
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    eventSeconds = 180,
                    fallbackSeconds = 120,
                    eventSessionCount = 1,
                    timelineSessionTotalCount = 1,
                    reportedTotalSeconds = 300,
                    detailError = "读取时间线明细失败：timeline first page timeout",
                ),
                MobileUsageDeviceTotal(
                    deviceId = "device-b",
                    displayName = "Phone B",
                    eventSeconds = 90,
                    eventSessionCount = 1,
                ),
            ),
        )

        render(state(day, selectedDeviceId = null))

        composeTestRule.onNodeWithText("Phone A · 累计 5分0秒").assertIsDisplayed()
        composeTestRule.onNodeWithText("时长汇总 2分0秒", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("读取时间线明细失败：timeline first page timeout")
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("mobile-usage-device-retry-device-a").assertIsDisplayed()
        composeTestRule.onNodeWithText("Phone B · 累计 1分30秒").assertIsDisplayed()
        composeTestRule.onNodeWithText("Phone A · 暂无使用记录").assertDoesNotExist()
    }

    @Test
    fun failedDeviceCardOffersRetryInThatCard() {
        var retriedDate: LocalDate? = null
        var retriedDeviceId: String? = null
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    eventSeconds = 60,
                    eventSessionCount = 1,
                    error = "summary timeout",
                ),
                MobileUsageDeviceTotal(
                    deviceId = "device-b",
                    displayName = "Phone B",
                    eventSeconds = 90,
                    eventSessionCount = 1,
                ),
            ),
        )

        render(
            state(day, selectedDeviceId = null),
            onRetryDevice = { date, deviceId ->
                retriedDate = date
                retriedDeviceId = deviceId
            },
        )

        composeTestRule.onNodeWithText("读取失败：summary timeout").assertIsDisplayed()
        composeTestRule.onNodeWithTag("mobile-usage-device-retry-device-a").performClick()
        assertEquals(LocalDate.parse("2026-11-01"), retriedDate)
        assertEquals("device-a", retriedDeviceId)
        composeTestRule.onNodeWithText("Phone B · 累计 1分30秒").assertIsDisplayed()
    }

    private fun render(
        state: MobileUsageHistoryUiState,
        onLoadMore: (LocalDate) -> Unit = {},
        onRetryDevice: (LocalDate, String) -> Unit = { _, _ -> },
    ) {
        composeTestRule.setContent {
            PimTheme {
                MobileUsageHistoryContent(
                    modifier = Modifier.fillMaxSize(),
                    state = state,
                    onStartDateChange = {},
                    onEndDateChange = {},
                    onDeviceChange = {},
                    onSearch = {},
                    onLoadMore = onLoadMore,
                    onRetryDevice = onRetryDevice,
                )
            }
        }
    }

    private fun state(
        day: MobileUsageHistoryDay,
        selectedDeviceId: String? = "device-a",
    ) = MobileUsageHistoryUiState(
        startDate = "2026-11-01",
        endDate = "2026-11-01",
        selectedDeviceId = selectedDeviceId,
        devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B")),
        days = listOf(day),
    )

    private fun device(deviceId: String, displayName: String) = DeviceListDto(
        appVersion = "26.12.1",
        brand = "Synthetic",
        dataQuality = "ok",
        deviceId = deviceId,
        displayName = displayName,
        eventCount = 0,
        isOnline = true,
        lastSeenAtUtc = "2026-11-02T00:00:00Z",
        locationCount = 0,
        model = displayName,
        osVersion = "Android 14",
        registeredAtUtc = "2026-11-01T00:00:00Z",
        sessionCount = 0,
        storageEstimateKb = 0,
        storagePressure = "low",
        summaryCount = 0,
        syncStatus = "ok",
    )

    private fun summary(totalSeconds: Long, fallbackSeconds: Long) = MobileUsageSummaryResponse(
        appRanking = if (totalSeconds > 0) {
            listOf(
                MobileAppUsageSummaryDto(
                    categoryName = null,
                    displayName = "Synthetic app",
                    foregroundSeconds = totalSeconds,
                    lastUsedAt = null,
                    launchCount = 1,
                    packageName = "synthetic.app",
                    sessionCount = 1,
                    share = 1.0,
                    source = if (fallbackSeconds > 0) "usage-stats-fallback" else "events",
                ),
            )
        } else {
            emptyList()
        },
        appSwitchCount = 0,
        appsUsed = if (totalSeconds > 0) 1 else 0,
        completeness = 1.0,
        date = "2026-11-01",
        deviceId = "device-a",
        fallbackForegroundSeconds = fallbackSeconds,
        generatedAt = "2026-11-02T00:00:00Z",
        qualityIssueCount = 0,
        syncBatches = emptyList(),
        totalForegroundSeconds = totalSeconds,
    )

    private fun timeline(
        items: List<MobileTimelineItemDto>,
        sessions: List<MobileTimelineItemDto>,
        fallbackSummaries: List<MobileTimelineItemDto> = emptyList(),
    ) = MobileTimelineResponse(
        date = "2026-11-01",
        deviceId = "device-a",
        fallbackSummaries = fallbackSummaries,
        fallbackTotalCount = fallbackSummaries.size,
        generatedAt = "2026-11-02T00:00:00Z",
        hasMore = false,
        items = items,
        page = 1,
        pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
        sessionTotalCount = sessions.size,
        sessions = sessions,
        totalCount = items.size,
        truncated = false,
    )

    private fun item(id: String, kind: String, durationSeconds: Long) = MobileTimelineItemDto(
        confidence = if (kind == "fallback") 0.6 else 1.0,
        deviceId = "device-a",
        displayName = "Synthetic app",
        durationSeconds = durationSeconds,
        end = "2026-11-01T10:01:00Z",
        id = id,
        kind = kind,
        packageName = "synthetic.app",
        reason = if (kind == "fallback") "汇总数据" else "",
        source = if (kind == "fallback") "fallback" else "events",
        start = "2026-11-01T10:00:00Z",
    )
}
