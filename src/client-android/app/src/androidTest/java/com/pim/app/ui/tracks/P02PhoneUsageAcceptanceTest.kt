package com.pim.app.ui.tracks

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.nativework.BoundNativeWorkbenchTransport
import com.pim.app.nativework.NativeWorkbenchSession
import com.pim.app.ui.theme.PimTheme
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.TokenManager
import com.pim.core.contract.DeviceListDto
import com.pim.core.contract.MobileAppUsageSummaryDto
import com.pim.core.contract.MobileTimelineItemDto
import com.pim.core.contract.MobileTimelineResponse
import com.pim.core.contract.MobileUsageSummaryResponse
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.AuthInterceptor
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
    fun partialSecondPageFailureKeepsCompleteFallbackDetailOnDeviceCard() {
        val day = MobileUsageHistoryDay(
            date = LocalDate.parse("2026-11-01"),
            deviceTotals = listOf(
                MobileUsageDeviceTotal(
                    deviceId = "device-a",
                    displayName = "Phone A",
                    fallbackSeconds = 300,
                    reportedTotalSeconds = 300,
                    detailError = "读取第 2 页时间线失败：HTTP 503 page two timeout",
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
        composeTestRule.onNodeWithText("时长汇总 5分0秒", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("读取第 2 页时间线失败：HTTP 503 page two timeout")
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("mobile-usage-device-retry-device-a").assertIsDisplayed()
        composeTestRule.onNodeWithText("Phone A · 累计 4分10秒").assertDoesNotExist()
        composeTestRule.onNodeWithText("Phone B · 累计 1分30秒").assertIsDisplayed()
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

class P02PhoneUsageIsolatedServiceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext.applicationContext
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()
    private val requests = CopyOnWriteArrayList<String>()
    private val receipts = CopyOnWriteArrayList<Pair<String, String>>()
    private val rawSummaryBodies = CopyOnWriteArrayList<String>()
    private val rewrittenSummaryBodies = CopyOnWriteArrayList<String>()
    private lateinit var base: String
    private lateinit var accessToken: String
    private lateinit var tokenManager: TokenManager
    private lateinit var settingsStore: ServerSettingsStore
    private lateinit var transport: BoundNativeWorkbenchTransport
    private lateinit var session: NativeWorkbenchSession
    private var summaryMode = SummaryMode.REAL
    private var zeroSummaryDevice: String? = null
    private var failTimelineDevice: String? = null
    private var failTimelineFromPage = 1
    private var summaryRewrites = 0
    private var timelineFaults = 0

    @Before
    fun setUp() {
        val supplied = InstrumentationRegistry.getArguments().getString("nativeNotesQaApi")
        assumeTrue("No isolated P02 API supplied", supplied != null)
        base = checkNotNull(supplied).let { if (it.endsWith("/")) it else "$it/" }
        val endpoint = PimServerEndpoints.from(base)
        require(endpoint.webOrigin.host == "127.0.0.1" && endpoint.webOrigin.port != 5858) {
            "P02 QA must use its own loopback port"
        }

        val login = postJson(
            "/auth/login",
            JSONObject()
                .put("username", "notes-qa-alice")
                .put("password", "password123"),
            token = null,
        )
        val auth = checkNotNull(login.optJSONObject("data")) { "Login returned no data: $login" }
        accessToken = auth.getString("accessToken")
        tokenManager = TokenManager(context)
        settingsStore = ServerSettingsStore(context, tokenManager)
        settingsStore.setBaseUrl(base)
        assertTrue(
            tokenManager.saveOwned(
                accessToken = accessToken,
                refreshToken = auth.getString("refreshToken"),
                expiresAtUtcMillis = Instant.parse(auth.getString("expiresAt")).toEpochMilli(),
                serverIdentity = endpoint.trustedOrigin,
                ownerId = auth.getJSONObject("user").getString("id"),
                ownerName = auth.getJSONObject("user").getString("username"),
            ),
        )
        val authInterceptor = AuthInterceptor(
            tokenManager,
            AuthRefreshCoordinator(
                tokenManager,
                AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected },
            ),
            settingsStore,
        )
        val provider = ApiClientProvider(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor(authInterceptor)
                .addInterceptor(RecordingInterceptor())
                .addInterceptor(SummaryRewriteInterceptor())
                .addInterceptor(TimelineFaultInterceptor())
                .build(),
            json = Json { ignoreUnknownKeys = true },
            settingsStore = settingsStore,
        )
        transport = BoundNativeWorkbenchTransport(tokenManager, provider)
        session = checkNotNull(transport.currentSession())
    }

    @Test
    fun missingSummaryDataStillReadsValidRealTimeline() {
        val date = "2026-11-01"
        val deviceId = uniqueDevice("empty")
        register(deviceId)
        seedUsage(deviceId, date, sessionDurations = listOf(150L))
        awaitTimelineRows(deviceId, date, expected = 1)
        summaryMode = SummaryMode.NULL_DATA

        val total = loadDeviceTotal(deviceId, date)
        writeReceipt(
            "missing-summary-valid-timeline",
            evidence("missing-summary-valid-timeline", date, deviceId)
                .put("rawSummaryBodies", JSONArray(rawSummaryBodies))
                .put("pageOneRequested", requests.any { it.contains("/mobile/timeline") && it.contains("page=1") })
                .put("eventSeconds", total.eventSeconds)
                .put("fallbackSeconds", total.fallbackSeconds)
                .put("totalSeconds", total.totalSeconds)
                .put("eventSessionCount", total.eventSessionCount)
                .put("timelineSessionTotalCount", total.timelineSessionTotalCount),
        )

        assertTrue("real summary must have been fetched before the unreadable rewrite", rawSummaryBodies.isNotEmpty())
        assertEquals(1, summaryRewrites)
        assertTrue(requests.any { it.contains("/mobile/timeline") && it.contains("page=1") })
        assertEquals(150L, total.eventSeconds)
        assertEquals(0L, total.fallbackSeconds)
        assertEquals(150L, total.totalSeconds)
        assertEquals(1, total.eventSessionCount)
        assertEquals(1, total.timelineSessionTotalCount)
        assertFalse(total.hasReferencedSummary)
        assertFalse(total.fallbackOnly)
        assertNull(total.error)
        assertNull(total.detailError)
    }

    @Test
    fun unreadableSummaryUsesAllRealMixedTimelinePages() {
        val date = "2026-11-02"
        val deviceId = uniqueDevice("mixed")
        register(deviceId)
        summaryMode = SummaryMode.NULL_DATA
        seedUsage(
            deviceId,
            date,
            sessionDurations = List(26) { 10L },
            fallbackDurations = List(30) { 5L },
        )
        awaitTimelineRows(deviceId, date, expected = 56)

        val total = loadDeviceTotal(deviceId, date)
        val evidence = evidence("unreadable-summary-mixed-pages", date, deviceId)
            .put("eventSeconds", total.eventSeconds)
            .put("fallbackSeconds", total.fallbackSeconds)
            .put("totalSeconds", total.totalSeconds)
            .put("eventSessionCount", total.eventSessionCount)
            .put("timelineSessionTotalCount", total.timelineSessionTotalCount)
            .put("rawSummaryBodies", JSONArray(rawSummaryBodies))
            .put("pageTwoRequested", requests.any { it.contains("/mobile/timeline") && it.contains("page=2") })
        writeReceipt("unreadable-summary-mixed-pages", evidence)

        assertTrue("real summary must have been fetched before the unreadable rewrite", rawSummaryBodies.isNotEmpty())
        assertEquals(1, summaryRewrites)
        assertTrue(requests.any { it.contains("/mobile/timeline") && it.contains("page=2") })
        assertEquals(260L, total.eventSeconds)
        assertEquals(150L, total.fallbackSeconds)
        assertEquals(410L, total.totalSeconds)
        assertEquals(26, total.eventSessionCount)
        assertEquals(26, total.timelineSessionTotalCount)
        assertFalse(total.fallbackOnly)
        assertNull(total.error)
        assertNull(total.detailError)
    }

    @Test
    fun zeroSummaryRefreshPreservesPreviouslyLoadedPositiveTotalAndFailureReason() {
        val (date, deviceId, otherId) = seedRetainedPositiveScenario("refresh")
        val viewModel = MobileUsageHistoryViewModel(transport)
        viewModel.setStartDate(date)
        viewModel.setEndDate(date)
        viewModel.refresh()
        val initial = awaitDay(viewModel, listOf(deviceId, otherId))
        val initialDevice = initial.deviceTotals.first { it.deviceId == deviceId }
        val initialOther = initial.deviceTotals.first { it.deviceId == otherId }
        writeReceipt(
            "zero-summary-initial-positive",
            evidence("zero-summary-initial-positive", date, deviceId)
                .put("totalSeconds", initialDevice.totalSeconds)
                .put("fallbackSeconds", initialDevice.fallbackSeconds)
                .put("otherTotalSeconds", initialOther.totalSeconds),
        )
        assertEquals(300L, initialDevice.totalSeconds)
        assertEquals(300L, initialDevice.fallbackSeconds)
        assertEquals(90L, initialOther.totalSeconds)

        summaryMode = SummaryMode.ZERO_DEVICE
        zeroSummaryDevice = deviceId
        failTimelineDevice = deviceId
        viewModel.refresh()
        val refreshed = awaitDay(viewModel, listOf(deviceId, otherId))
        val retained = refreshed.deviceTotals.first { it.deviceId == deviceId }
        val untouched = refreshed.deviceTotals.first { it.deviceId == otherId }
        writeReceipt(
            "zero-summary-refresh-retains-positive",
            evidence("zero-summary-refresh-retains-positive", date, deviceId)
                .put("totalSeconds", retained.totalSeconds)
                .put("eventSeconds", retained.eventSeconds)
                .put("fallbackSeconds", retained.fallbackSeconds)
                .put("reportedTotalSeconds", retained.reportedTotalSeconds)
                .put("detailError", retained.detailError)
                .put("otherTotalSeconds", untouched.totalSeconds)
                .put("rawSummaryBodies", JSONArray(rawSummaryBodies)),
        )
        assertTrue("real positive summary must precede the zero rewrite", rawSummaryBodies.isNotEmpty())
        assertEquals(1, summaryRewrites)
        assertTrue(rewrittenSummaryBodies.single().contains("\"totalForegroundSeconds\":0"))
        assertEquals(300L, retained.totalSeconds)
        assertEquals(300L, retained.fallbackSeconds)
        assertEquals(300L, retained.reportedTotalSeconds)
        assertNull(retained.error)
        assertTrue(retained.detailError.orEmpty().contains("503"))
        assertEquals(90L, untouched.totalSeconds)
    }

    @Test
    fun zeroSummaryDeviceRetryPreservesPositiveTotalAndOnlyRequestsTargetDevice() {
        val (date, deviceId, otherId) = seedRetainedPositiveScenario("retry")
        val viewModel = MobileUsageHistoryViewModel(transport)
        viewModel.setStartDate(date)
        viewModel.setEndDate(date)
        viewModel.refresh()
        val initial = awaitDay(viewModel, listOf(deviceId, otherId))
        assertEquals(
            300L,
            initial.deviceTotals.first { it.deviceId == deviceId }.totalSeconds,
        )

        summaryMode = SummaryMode.ZERO_DEVICE
        zeroSummaryDevice = deviceId
        failTimelineDevice = deviceId
        viewModel.refresh()
        val failed = awaitDay(viewModel, listOf(deviceId, otherId))
        val failedDevice = failed.deviceTotals.first { it.deviceId == deviceId }
        assertEquals(300L, failedDevice.totalSeconds)
        assertTrue(failedDevice.detailError.orEmpty().contains("503"))

        requests.clear()
        receipts.clear()
        viewModel.retryDevice(LocalDate.parse(date), deviceId)
        val retried = awaitDay(viewModel, listOf(deviceId, otherId))
        val retriedDevice = retried.deviceTotals.first { it.deviceId == deviceId }
        val retriedOther = retried.deviceTotals.first { it.deviceId == otherId }
        writeReceipt(
            "zero-summary-device-retry-only-target",
            evidence("zero-summary-device-retry-only-target", date, deviceId)
                .put("totalSeconds", retriedDevice.totalSeconds)
                .put("fallbackSeconds", retriedDevice.fallbackSeconds)
                .put("detailError", retriedDevice.detailError)
                .put("otherTotalSeconds", retriedOther.totalSeconds)
                .put("rawSummaryBodies", JSONArray(rawSummaryBodies)),
        )
        assertEquals(2, summaryRewrites)
        assertTrue(rawSummaryBodies.size >= 2)
        assertTrue(rewrittenSummaryBodies.last().contains("\"totalForegroundSeconds\":0"))
        assertEquals(300L, retriedDevice.totalSeconds)
        assertEquals(300L, retriedDevice.fallbackSeconds)
        assertTrue(retriedDevice.detailError.orEmpty().contains("503"))
        assertEquals(90L, retriedOther.totalSeconds)
        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { it.contains("deviceId=$deviceId") })
        assertTrue(requests.none { it.contains("deviceId=$otherId") })
        assertTrue(requests.count { it.contains("/mobile/summary") } == 1)
        assertTrue(requests.count { it.contains("/mobile/timeline") } == 1)
    }

    @Test
    fun partialSecondPageFailureKeepsCompleteFallbackDetailOnRefreshAndTargetRetry() {
        val date = "2026-11-04"
        val deviceId = uniqueDevice("partial")
        val otherId = uniqueDevice("partial-other")
        register(deviceId)
        register(otherId)
        seedUsage(
            deviceId,
            date,
            sessionDurations = emptyList(),
            fallbackDurations = List(60) { 5L },
            fallbackWindowSeconds = 30,
        )
        seedUsage(otherId, date, sessionDurations = listOf(90L))
        awaitTimelineRows(deviceId, date, expected = 60)
        awaitTimelineRows(otherId, date, expected = 1)

        val viewModel = MobileUsageHistoryViewModel(transport)
        viewModel.setStartDate(date)
        viewModel.setEndDate(date)
        viewModel.refresh()
        val initial = awaitDay(viewModel, listOf(deviceId, otherId))
        val initialDevice = initial.deviceTotals.first { it.deviceId == deviceId }
        writeReceipt(
            "partial-page-two-initial-complete",
            evidence("partial-page-two-initial-complete", date, deviceId)
                .put("totalSeconds", initialDevice.totalSeconds)
                .put("fallbackSeconds", initialDevice.fallbackSeconds)
                .put("eventSessionCount", initialDevice.eventSessionCount),
        )
        assertEquals(300L, initialDevice.totalSeconds)
        assertEquals(300L, initialDevice.fallbackSeconds)
        assertEquals(0, initialDevice.eventSessionCount)
        assertNull(initialDevice.error)
        assertNull(initialDevice.detailError)

        summaryMode = SummaryMode.ZERO_DEVICE
        zeroSummaryDevice = deviceId
        failTimelineDevice = deviceId
        failTimelineFromPage = 2
        requests.clear()
        viewModel.refresh()
        val refreshed = awaitDay(viewModel, listOf(deviceId, otherId))
        val retained = refreshed.deviceTotals.first { it.deviceId == deviceId }
        val retainedOther = refreshed.deviceTotals.first { it.deviceId == otherId }
        writeReceipt(
            "partial-page-two-refresh-retains-complete-detail",
            evidence("partial-page-two-refresh-retains-complete-detail", date, deviceId)
                .put("totalSeconds", retained.totalSeconds)
                .put("fallbackSeconds", retained.fallbackSeconds)
                .put("reportedTotalSeconds", retained.reportedTotalSeconds ?: JSONObject.NULL)
                .put("detailError", retained.detailError ?: JSONObject.NULL)
                .put("otherTotalSeconds", retainedOther.totalSeconds)
                .put("pageOneRequested", requests.any { it.contains("/mobile/timeline") && it.contains("page=1") })
                .put("pageTwoRequested", requests.any { it.contains("/mobile/timeline") && it.contains("page=2") }),
        )
        assertEquals(300L, retained.totalSeconds)
        assertEquals(300L, retained.fallbackSeconds)
        assertNull(retained.error)
        assertTrue(retained.detailError.orEmpty().contains("第 2 页"))
        assertTrue(retained.detailError.orEmpty().contains("503"))
        assertEquals(90L, retainedOther.totalSeconds)
        assertTrue(requests.any { it.contains("/mobile/timeline") && it.contains("page=1") })
        assertTrue(requests.any { it.contains("/mobile/timeline") && it.contains("page=2") })

        requests.clear()
        viewModel.retryDevice(LocalDate.parse(date), deviceId)
        val retried = awaitDay(viewModel, listOf(deviceId, otherId))
        val retriedDevice = retried.deviceTotals.first { it.deviceId == deviceId }
        val retriedOther = retried.deviceTotals.first { it.deviceId == otherId }
        writeReceipt(
            "partial-page-two-retry-retains-complete-detail",
            evidence("partial-page-two-retry-retains-complete-detail", date, deviceId)
                .put("totalSeconds", retriedDevice.totalSeconds)
                .put("fallbackSeconds", retriedDevice.fallbackSeconds)
                .put("detailError", retriedDevice.detailError ?: JSONObject.NULL)
                .put("otherTotalSeconds", retriedOther.totalSeconds)
                .put("summaryRequestCount", requests.count { it.contains("/mobile/summary") })
                .put("timelineRequestCount", requests.count { it.contains("/mobile/timeline") }),
        )
        assertEquals(300L, retriedDevice.totalSeconds)
        assertEquals(300L, retriedDevice.fallbackSeconds)
        assertTrue(retriedDevice.detailError.orEmpty().contains("第 2 页"))
        assertTrue(retriedDevice.detailError.orEmpty().contains("503"))
        assertEquals(90L, retriedOther.totalSeconds)
        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { it.contains("deviceId=$deviceId") })
        assertTrue(requests.count { it.contains("/mobile/summary") } == 1)
        assertTrue(requests.count { it.contains("/mobile/timeline") } == 2)
    }

    private fun seedRetainedPositiveScenario(prefix: String): Triple<String, String, String> {
        val date = "2026-11-03"
        val deviceId = uniqueDevice(prefix)
        val otherId = uniqueDevice("$prefix-other")
        register(deviceId)
        register(otherId)
        seedUsage(
            deviceId,
            date,
            sessionDurations = emptyList(),
            fallbackDurations = listOf(300L),
            fallbackWindowSeconds = 600,
        )
        seedUsage(otherId, date, sessionDurations = listOf(90L))
        awaitTimelineRows(deviceId, date, expected = 1)
        awaitTimelineRows(otherId, date, expected = 1)
        return Triple(date, deviceId, otherId)
    }

    private fun loadDeviceTotal(deviceId: String, date: String): MobileUsageDeviceTotal {
        val device = runBlocking { MobileUsageHistoryRepository(transport).devices(session) }
            .first { it.deviceId == deviceId }
        return runBlocking {
            MobileUsageHistoryRepository(transport).loadAllDeviceDay(
                session,
                LocalDate.parse(date),
                listOf(device),
            ).deviceTotals.single()
        }
    }

    private fun awaitDay(
        viewModel: MobileUsageHistoryViewModel,
        requiredDeviceIds: List<String>,
    ): MobileUsageHistoryDay =
        runBlocking {
            withTimeout(90_000) {
                viewModel.state.first { state ->
                    val day = state.days.singleOrNull()
                    !state.loading && day != null && !day.loadingMore &&
                        requiredDeviceIds.all { deviceId ->
                            day.deviceTotals.any { it.deviceId == deviceId }
                        }
                }.days.single()
            }
        }

    private fun register(deviceId: String) {
        val response = postJson(
            "/mobile/devices/register",
            JSONObject()
                .put("deviceId", deviceId)
                .put("androidIdHash", JSONObject.NULL)
                .put("displayName", "P02 $deviceId")
                .put("manufacturer", "P02")
                .put("brand", "P02")
                .put("model", "P02 model")
                .put("androidVersion", "14")
                .put("sdkInt", 34)
                .put("appVersion", "26.12.1")
                .put("metadataJson", "{}"),
        )
        assertEquals(0, response.optInt("code", -1))
    }

    private fun seedUsage(
        deviceId: String,
        date: String,
        sessionDurations: List<Long>,
        fallbackDurations: List<Long> = emptyList(),
        fallbackWindowSeconds: Long = 30,
    ) {
        val baseTime = Instant.parse("${date}T02:00:00Z")
        val apps = JSONArray()
        val events = JSONArray()
        val fallbacks = JSONArray()
        if (sessionDurations.isNotEmpty()) {
            apps.put(app("com.p02.session", "P02 Session"))
            sessionDurations.forEachIndexed { index, duration ->
                val start = baseTime.plusSeconds(index * 60L)
                events.put(event("com.p02.session", "MOVE_TO_FOREGROUND", start))
                events.put(event("com.p02.session", "MOVE_TO_BACKGROUND", start.plusSeconds(duration)))
            }
        }
        fallbackDurations.forEachIndexed { index, duration ->
            val packageName = "com.p02.fallback$index"
            apps.put(app(packageName, "P02 Fallback $index"))
            val start = baseTime.plusSeconds(index * 20L)
            fallbacks.put(
                JSONObject()
                    .put("packageName", packageName)
                    .put("windowStartUtc", start.toString())
                    .put("windowEndUtc", start.plusSeconds(fallbackWindowSeconds).toString())
                    .put("totalTimeForegroundMs", duration * 1000L)
                    .put("lastTimeUsedUtc", start.toString())
                    .put("sourceKind", "usage-stats-fallback")
                    .put("rawJson", "{}"),
            )
        }
        val response = postJson(
            "/mobile/usage/events",
            JSONObject()
                .put("deviceId", deviceId)
                .put("clientBatchId", UUID.randomUUID().toString())
                .put("sourceWindowStartUtc", baseTime.minusSeconds(3600).toString())
                .put("sourceWindowEndUtc", baseTime.plusSeconds(6 * 3600L).toString())
                .put("apps", apps)
                .put("events", events)
                .put("fallbackSummaries", fallbacks),
        )
        assertEquals(0, response.optInt("code", -1))
    }

    private fun awaitTimelineRows(deviceId: String, date: String, expected: Int) {
        var last = ""
        repeat(120) {
            val data = getJson("/mobile/timeline?date=$date&deviceId=$deviceId&page=1&pageSize=1")
                .optJSONObject("data")
            val total = data?.optInt("totalCount", 0) ?: 0
            if (total >= expected) return
            last = data?.toString().orEmpty()
            Thread.sleep(250)
        }
        throw AssertionError("Timeline for $deviceId/$date did not reach $expected rows: $last")
    }

    private fun app(packageName: String, displayName: String) = JSONObject()
        .put("packageName", packageName)
        .put("displayName", displayName)
        .put("versionName", "1.0")
        .put("versionCode", 1)
        .put("isSystemApp", false)
        .put("categoryName", JSONObject.NULL)
        .put("installerPackageName", JSONObject.NULL)
        .put("firstInstallTimeUtc", JSONObject.NULL)
        .put("lastUpdateTimeUtc", JSONObject.NULL)
        .put("rawJson", "{}")
        .put("clientItemKey", JSONObject.NULL)

    private fun event(packageName: String, eventType: String, timestamp: Instant) = JSONObject()
        .put("packageName", packageName)
        .put("eventType", eventType)
        .put("eventTimestampUtc", timestamp.toString())
        .put("className", "MainActivity")
        .put("collectedAtUtc", timestamp.plusSeconds(1).toString())
        .put("rawJson", "{}")
        .put("clientItemKey", JSONObject.NULL)

    private fun evidence(name: String, date: String, deviceId: String) = JSONObject()
        .put("test", name)
        .put("base", base)
        .put("date", date)
        .put("deviceId", deviceId)
        .put("summaryMode", summaryMode.name)
        .put("zeroSummaryDevice", zeroSummaryDevice ?: JSONObject.NULL)
        .put("summaryRewrites", summaryRewrites)
        .put("rewrittenSummaryBodies", JSONArray(rewrittenSummaryBodies))
        .put("timelineFaults", timelineFaults)
        .put("requests", JSONArray(requests))
        .put("receipts", JSONArray().apply {
            receipts.forEach { (line, body) ->
                put(JSONObject().put("line", line).put("body", body))
            }
        })

    private fun writeReceipt(name: String, evidence: JSONObject) {
        val dir = File(context.filesDir, "native-note-upload-qa/p02")
        dir.mkdirs()
        evidence.put("writtenAt", Instant.now().toString())
        val text = evidence.toString(2)
        File(dir, "$name.json").writeText(text)
        android.util.Log.i("P02Isolated", "$name $text")
    }

    private fun postJson(path: String, body: JSONObject, token: String? = accessToken): JSONObject {
        val request = Request.Builder()
            .url(url(path))
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        return executeJson(request)
    }

    private fun getJson(path: String): JSONObject {
        val request = Request.Builder()
            .url(url(path))
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        return executeJson(request)
    }

    private fun executeJson(request: Request): JSONObject =
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { "HTTP ${response.code} ${request.url}: $text" }
            JSONObject(text)
        }

    private fun url(path: String): String = base.trimEnd('/') + path

    private fun uniqueDevice(prefix: String) = "p02-$prefix-${UUID.randomUUID().toString().take(8)}"

    private inner class RecordingInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += "${request.method} ${request.url.encodedPath}?${request.url.encodedQuery.orEmpty()}"
            val response = chain.proceed(request)
            val body = response.peekBody(4_000_000).string()
            receipts += "${request.method} ${request.url} ${response.code}" to body
            return response
        }
    }

    private inner class SummaryRewriteInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val response = chain.proceed(request)
            if (request.url.encodedPath != "/api/v1/mobile/summary") return response
            val mode = summaryMode
            if (mode == SummaryMode.REAL) return response
            if (mode == SummaryMode.ZERO_DEVICE &&
                request.url.queryParameter("deviceId") != zeroSummaryDevice
            ) return response
            val raw = response.body?.string().orEmpty()
            rawSummaryBodies += raw
            val root = JSONObject(raw)
            val rewritten = when (mode) {
                SummaryMode.NULL_DATA -> {
                    root.put("data", JSONObject.NULL)
                    true
                }
                SummaryMode.ZERO_DEVICE -> {
                    val data = root.optJSONObject("data")
                    if (data != null) {
                        data.put("totalForegroundSeconds", 0L)
                        data.put("fallbackForegroundSeconds", 0L)
                        data.put("appRanking", JSONArray())
                        true
                    } else {
                        false
                    }
                }
                SummaryMode.REAL -> false
            }
            if (rewritten) {
                summaryRewrites++
                rewrittenSummaryBodies += root.toString()
            }
            response.close()
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "application/json")
                .body(root.toString().toRequestBodyBytes())
                .build()
        }
    }

    private inner class TimelineFaultInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val target = failTimelineDevice
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            if (target != null &&
                request.url.encodedPath == "/api/v1/mobile/timeline" &&
                request.url.queryParameter("deviceId") == target &&
                page >= failTimelineFromPage
            ) {
                timelineFaults++
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(503)
                    .message("Injected timeline failure")
                    .header("Content-Type", "application/json")
                    .body("""{"code":503,"message":"timeline first page timeout"}""".toRequestBodyBytes())
                    .build()
            }
            return chain.proceed(request)
        }
    }

    private fun String.toRequestBodyBytes() =
        toByteArray().toResponseBody("application/json".toMediaType())

    private enum class SummaryMode {
        REAL,
        NULL_DATA,
        ZERO_DEVICE,
    }

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
