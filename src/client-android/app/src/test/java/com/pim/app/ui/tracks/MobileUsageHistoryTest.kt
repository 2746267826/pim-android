package com.pim.app.ui.tracks

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.nativework.NativeWorkbenchSession
import com.pim.app.nativework.NativeWorkbenchTransport
import com.pim.app.nativework.BoundNativeWorkbenchTransport
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.contract.DeviceListDto
import com.pim.core.contract.DeviceListDtoIReadOnlyListApiResponse
import com.pim.core.contract.MobileAppUsageSummaryDto
import com.pim.core.contract.MobileTimelineItemDto
import com.pim.core.contract.MobileTimelineResponse
import com.pim.core.contract.MobileTimelineResponseApiResponse
import com.pim.core.contract.MobileUsageSummaryResponse
import com.pim.core.contract.MobileUsageSummaryResponseApiResponse
import com.pim.core.network.ApiService
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.AuthInterceptor
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.network.BoundUploadSession
import com.pim.core.network.UploadSessionChangedException
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class MobileUsageHistoryTest {
    private val ownerA = "11111111-1111-4111-8111-111111111111"
    private val ownerB = "22222222-2222-4222-8222-222222222222"

    @Test
    fun dateRangeIsBoundedAndBuildsInclusiveDays() {
        val query = mobileUsageHistoryQuery("2026-11-01", "2026-11-03", "device-a")
        assertEquals(
            listOf(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-02"), LocalDate.parse("2026-11-03")),
            query.dates,
        )
        assertEquals("device-a", query.deviceId)
        assertTrue(runCatching {
            mobileUsageHistoryQuery("2026-11-01", "2026-11-08", null)
        }.exceptionOrNull()?.message.orEmpty().contains("最多覆盖 7 天"))
    }

    @Test
    fun loadDayUsesContractedSummaryAndTimelinePaginationWithStatusValidation() = runTest {
        val calls = mutableListOf<Pair<String, List<Any?>>>()
        val transport = FakeTransport(session(ownerA, 1), apiProxy { method, args ->
            calls += method.name to args.toList()
            when (method.name) {
                "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(0, summary("2026-11-01"), "ok", "now")
                "getMobileTimeline" -> MobileTimelineResponseApiResponse(0, timeline("2026-11-01", 1), "ok", "now")
                else -> error("Unexpected API call ${method.name}")
            }
        })
        val day = MobileUsageHistoryRepository(transport).loadDay(
            session(ownerA, 1), LocalDate.parse("2026-11-01"), "device-a",
        )
        val summaryArgs = calls.first { it.first == "getMobileSummary" }.second
        assertEquals("2026-11-01", summaryArgs[0])
        assertEquals("device-a", summaryArgs[1])
        val timelineArgs = calls.first { it.first == "getMobileTimeline" }.second
        assertEquals("2026-11-01", timelineArgs[0])
        assertEquals("device-a", timelineArgs[1])
        assertEquals(1, timelineArgs[2])
        assertEquals(MOBILE_USAGE_HISTORY_PAGE_SIZE, timelineArgs[3])
        assertEquals(listOf("synthetic-1", "synthetic-2"), day.timeline!!.items.map { it.id })
        assertTrue(day.timeline?.hasMore == true)

        val rejected = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), apiProxy { method, _ ->
            when (method.name) {
                "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(403, summary("2026-11-01"), "denied", "now")
                else -> error("Summary rejection should stop before timeline")
            }
        }))
        val rejectedError = runCatching {
            rejected.loadDay(session(ownerA, 1), LocalDate.parse("2026-11-01"), null)
        }.exceptionOrNull()
        assertTrue(rejectedError is IllegalStateException)
        assertTrue(rejectedError?.message.orEmpty().contains("403"))

        val wrongDate = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), apiProxy { method, _ ->
            when (method.name) {
                "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(0, summary("2026-11-02"), "ok", "now")
                else -> error("Date mismatch should stop before timeline")
            }
        }))
        assertTrue(runCatching {
            wrongDate.loadDay(session(ownerA, 1), LocalDate.parse("2026-11-01"), null)
        }.exceptionOrNull()?.message.orEmpty().contains("日期与请求不一致"))
    }

    @Test
    fun timelineRejectsNonzeroCodeMissingDataWrongDateAndWrongPage() = runTest {
        val date = LocalDate.parse("2026-11-01")
        val cases = listOf(
            MobileTimelineResponseApiResponse(403, timeline("2026-11-01", 1), "denied", "now") to "403",
            MobileTimelineResponseApiResponse(0, null, "ok", "now") to "未返回数据",
            MobileTimelineResponseApiResponse(0, timeline("2026-11-02", 1), "ok", "now") to "日期与请求不一致",
            MobileTimelineResponseApiResponse(0, timeline("2026-11-01", 2), "ok", "now") to "页码与请求不一致",
        )
        for ((response, message) in cases) {
            val repository = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), apiProxy { method, _ ->
                when (method.name) {
                    "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(0, summary("2026-11-01"), "ok", "now")
                    "getMobileTimeline" -> response
                    else -> error("Unexpected API call ${method.name}")
                }
            }))
            val error = runCatching { repository.loadDay(session(ownerA, 1), date, null) }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertTrue("$message: ${error?.message}", error?.message.orEmpty().contains(message))
        }
    }

    @Test
    fun pagesAreBoundedBeforeAnyNetworkCall() = runTest {
        var calls = 0
        val repository = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), apiProxy { _, _ ->
            calls++
            error("Invalid page must not call API")
        }))
        val error = runCatching {
            repository.loadDay(
                session(ownerA, 1), LocalDate.parse("2026-11-01"), null,
                page = MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY + 1,
            )
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals(0, calls)
    }

    @Test
    fun fallbackOnlyTimelineKeepsCumulativeAndExposesNoEventSession() {
        val day = summary("2026-11-01", totalSeconds = 180, fallbackSeconds = 180)
        val fallback = item("fallback-1", "fallback", durationSeconds = 180)
        val sections = mobileUsageDaySections(
            day,
            timeline("2026-11-01", 1, hasMore = false).copy(
                items = listOf(fallback),
                fallbackSummaries = listOf(fallback),
                sessions = emptyList(),
                totalCount = 1,
                sessionTotalCount = 0,
                fallbackTotalCount = 1,
            ),
        )

        assertTrue(sections.fallbackOnly)
        assertTrue(sections.hasFallback)
        assertTrue(sections.eventSessions.isEmpty())
        assertEquals(180L, sections.fallbackSeconds)
        assertEquals(listOf("Synthetic app"), sections.fallbackApps.map { it.displayName })
    }

    @Test
    fun eventTimelineExposesRealStartAndEndSeparatelyFromFallback() {
        val day = summary("2026-11-01", totalSeconds = 0, fallbackSeconds = 0)
        val session = item("session-1", "session", durationSeconds = 60)
        val fallback = item("fallback-1", "fallback", durationSeconds = 30)
        val sections = mobileUsageDaySections(
            day,
            timeline("2026-11-01", 1, hasMore = false).copy(
                items = listOf(session, fallback),
                fallbackSummaries = listOf(fallback),
                sessions = listOf(session),
                totalCount = 2,
                sessionTotalCount = 1,
                fallbackTotalCount = 1,
            ),
        )

        assertFalse(sections.fallbackOnly)
        assertEquals(listOf("2026-11-01T10:00:00Z"), sections.eventSessions.map { it.start })
        assertEquals(listOf("2026-11-01T10:01:00Z"), sections.eventSessions.map { it.end })
        assertEquals(30L, sections.fallbackSeconds)
    }

    @Test
    fun allDeviceLoadUsesPerDeviceSummaryAndNeverTheMixedTimeline() = runTest {
        val calls = mutableListOf<Pair<String, List<Any?>>>()
        val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
        val repository = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), apiProxy { method, args ->
            calls += method.name to args.toList()
            when (method.name) {
                "getMobileSummary" -> {
                    val deviceId = args[1] as String
                    val total = if (deviceId == "device-a") 0L else 180L
                    MobileUsageSummaryResponseApiResponse(
                        0,
                        summary("2026-11-01", totalSeconds = total, fallbackSeconds = total, deviceId = deviceId),
                        "ok",
                        "now",
                    )
                }
                "getMobileTimeline" -> {
                    val deviceId = args[1] as String
                    MobileTimelineResponseApiResponse(
                        0,
                        if (deviceId == "device-a") {
                            timeline(
                                "2026-11-01",
                                1,
                                hasMore = false,
                                deviceId = deviceId,
                                fallbackDurationSeconds = 0,
                            )
                        } else {
                            timeline(
                                "2026-11-01",
                                1,
                                hasMore = false,
                                deviceId = deviceId,
                                eventDurationSeconds = 0,
                                fallbackDurationSeconds = 180,
                                sessionOnFirstPage = false,
                            ).copy(sessionTotalCount = 0)
                        },
                        "ok",
                        "now",
                    )
                }
                else -> error("Unexpected API call ${method.name}")
            }
        }))

        val day = repository.loadAllDeviceDay(session(ownerA, 1), LocalDate.parse("2026-11-01"), devices)

        assertEquals(2, day.deviceTotals.size)
        assertNull(day.summary)
        assertNull(day.timeline)
        assertEquals(60L, day.deviceTotals.first { it.deviceId == "device-a" }.eventSeconds)
        assertEquals(0L, day.deviceTotals.first { it.deviceId == "device-a" }.fallbackSeconds)
        val deviceATotal = day.deviceTotals.first { it.deviceId == "device-a" }
        assertEquals(60L, deviceATotal.totalSeconds)
        assertTrue(deviceATotal.hasUsage)
        assertFalse(deviceATotal.hasReferencedSummary)
        assertEquals(180L, day.deviceTotals.first { it.deviceId == "device-b" }.fallbackSeconds)
        assertTrue(day.deviceTotals.first { it.deviceId == "device-b" }.fallbackOnly)
        val timelineDeviceFilters = calls
            .filter { it.first == "getMobileTimeline" }
            .map { it.second[1] }
        assertEquals(listOf("device-a", "device-b"), timelineDeviceFilters)
        assertTrue(timelineDeviceFilters.all { it != null })
    }

    @Test
    fun viewModelAllDevicesDefaultsToPerDeviceTotalsAndSuppressesPeriods() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val timelineFilters = mutableListOf<Any?>()
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            summary("2026-11-01", totalSeconds = 60, fallbackSeconds = 0, deviceId = deviceId),
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> {
                        timelineFilters += args[1]
                        MobileTimelineResponseApiResponse(
                            0,
                            timeline("2026-11-01", 1, hasMore = false, deviceId = args[1] as String),
                            "ok",
                            "now",
                        )
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate("2026-11-01")
            viewModel.setEndDate("2026-11-01")
            viewModel.refresh()
            runCurrent()

            val day = viewModel.state.value.days.single()
            assertTrue(day.isAllDevices)
            assertEquals(2, day.deviceTotals.size)
            assertEquals(listOf("device-a", "device-b"), timelineFilters)
            assertTrue(timelineFilters.all { it != null })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun refreshFailureKeepsPreviousContentAndShowsReasonInTheSameBlock() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            var failSummary = false
            var failDevices = false
            val api = apiProxy { method, _ ->
                when (method.name) {
                    "getManagedDevices" -> {
                        if (failDevices) throw IllegalStateException("devices timeout")
                        DeviceListDtoIReadOnlyListApiResponse(0, listOf(device("device-a", "Phone A")), "ok", "now")
                    }
                    "getMobileSummary" -> {
                        if (failSummary) throw IllegalStateException("summary timeout")
                        MobileUsageSummaryResponseApiResponse(0, summary("2026-11-01"), "ok", "now")
                    }
                    "getMobileTimeline" -> MobileTimelineResponseApiResponse(
                        0,
                        timeline("2026-11-01", 1, hasMore = false),
                        "ok",
                        "now",
                    )
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setDevice("device-a")
            viewModel.setStartDate("2026-11-01")
            viewModel.setEndDate("2026-11-01")
            viewModel.refresh()
            runCurrent()
            val previous = viewModel.state.value.days.single()

            failSummary = true
            viewModel.refresh()
            runCurrent()
            val failedDay = viewModel.state.value.days.single()
            assertTrue(failedDay.error.orEmpty().contains("summary timeout"))
            assertEquals(previous.summary, failedDay.summary)
            assertEquals(previous.timeline, failedDay.timeline)
            assertEquals(MobileUsageDayRetry.DAY, failedDay.retry)
            assertFalse(viewModel.state.value.loading)

            failSummary = false
            failDevices = true
            viewModel.refresh()
            runCurrent()
            assertEquals(previous.summary, viewModel.state.value.days.single().summary)
            assertTrue(viewModel.state.value.error.orEmpty().contains("devices timeout"))
            assertTrue(viewModel.state.value.error.orEmpty().contains("已保留上次成功内容"))
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun loadMoreFailureKeepsLoadedSessionsAndRetryRepeatsTheSamePage() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            var failPageTwo = true
            val requestedPages = mutableListOf<Int>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(
                        0,
                        listOf(device("device-a", "Phone A")),
                        "ok",
                        "now",
                    )
                    "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(
                        0,
                        summary("2026-11-01"),
                        "ok",
                        "now",
                    )
                    "getMobileTimeline" -> {
                        val page = args[2] as Int
                        requestedPages += page
                        if (page == 2 && failPageTwo) throw IllegalStateException("page timeout")
                        MobileTimelineResponseApiResponse(
                            0,
                            timeline("2026-11-01", page, hasMore = page == 1),
                            "ok",
                            "now",
                        )
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setDevice("device-a")
            viewModel.setStartDate("2026-11-01")
            viewModel.setEndDate("2026-11-01")
            viewModel.refresh()
            runCurrent()
            val firstPageIds = viewModel.state.value.days.single().timeline!!.items.map { it.id }

            viewModel.loadMore(LocalDate.parse("2026-11-01"))
            runCurrent()
            val failedDay = viewModel.state.value.days.single()
            assertEquals(firstPageIds, failedDay.timeline!!.items.map { it.id })
            assertTrue(failedDay.error.orEmpty().contains("page timeout"))
            assertEquals(MobileUsageDayRetry.MORE, failedDay.retry)
            assertFalse(failedDay.loadingMore)

            failPageTwo = false
            viewModel.loadMore(LocalDate.parse("2026-11-01"))
            runCurrent()
            val recoveredDay = viewModel.state.value.days.single()
            assertNull(recoveredDay.error)
            assertEquals(
                listOf("synthetic-1", "synthetic-2", "synthetic-3"),
                recoveredDay.timeline!!.items.map { it.id },
            )
            assertEquals(listOf(1, 2, 2), requestedPages)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun delayedTimelineResponseAfterSessionChangeDoesNotPopulateState() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            var pendingTimeline: Continuation<Any?>? = null
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                    "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(0, summary("2026-11-01"), "ok", "now")
                    "getMobileTimeline" -> {
                        pendingTimeline = args.last() as Continuation<Any?>
                        COROUTINE_SUSPENDED
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val transport = FakeTransport(session(ownerA, 1), api)
            val viewModel = MobileUsageHistoryViewModel(transport)
            viewModel.setDevice("device-a")
            viewModel.setStartDate("2026-11-01")
            viewModel.setEndDate("2026-11-01")
            viewModel.refresh()
            runCurrent()
            assertTrue(pendingTimeline != null)

            transport.current = session(ownerB, 2)
            pendingTimeline!!.resumeWith(Result.success(MobileTimelineResponseApiResponse(0, timeline("2026-11-01", 1), "ok", "now")))
            runCurrent()

            assertTrue(viewModel.state.value.days.isEmpty())
            assertTrue(viewModel.state.value.devices.isEmpty())
            assertFalse(viewModel.state.value.loading)
            assertTrue(viewModel.state.value.message.orEmpty().contains("旧手机使用数据已清除"))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun viewModelAppendsNextTimelinePageAndStopsWhenServerHasNoMore() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val requestedPages = mutableListOf<Int>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                    "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(0, summary("2026-11-01"), "ok", "now")
                    "getMobileTimeline" -> {
                        val page = args[2] as Int
                        requestedPages += page
                        MobileTimelineResponseApiResponse(0, timeline("2026-11-01", page), "ok", "now")
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setDevice("device-a")
            viewModel.setStartDate("2026-11-01")
            viewModel.setEndDate("2026-11-01")
            viewModel.refresh()
            runCurrent()

            assertEquals(listOf(1), requestedPages)
            viewModel.loadMore(LocalDate.parse("2026-11-01"))
            runCurrent()

            val loaded = viewModel.state.value.days.single().timeline!!
            assertEquals(listOf(1, 2), requestedPages)
            assertEquals(listOf("synthetic-1", "synthetic-2", "synthetic-3"), loaded.items.map { it.id })
            assertEquals(2, loaded.page)
            assertEquals(3, loaded.totalCount)
            assertEquals(false, loaded.hasMore)

            viewModel.loadMore(LocalDate.parse("2026-11-01"))
            runCurrent()
            assertEquals(listOf(1, 2), requestedPages)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun invalidOrOtherDayPaginationDoesNotCancelActivePage() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val firstDate = "2026-11-01"
            val secondDate = "2026-11-02"
            val finalDate = "2026-11-03"
            val requestedPages = mutableListOf<Pair<String, Int>>()
            var pendingFirstDatePage: Continuation<Any?>? = null
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                    "getMobileSummary" -> {
                        val date = args[0] as String
                        MobileUsageSummaryResponseApiResponse(0, summary(date), "ok", "now")
                    }
                    "getMobileTimeline" -> {
                        val date = args[0] as String
                        val page = args[2] as Int
                        requestedPages += date to page
                        if (date == firstDate && page == 2) {
                            pendingFirstDatePage = args.last() as Continuation<Any?>
                            COROUTINE_SUSPENDED
                        } else {
                            val hasMore = date != finalDate && page == 1
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(date, page, hasMore),
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setDevice("device-a")
            viewModel.setStartDate(firstDate)
            viewModel.setEndDate(finalDate)
            viewModel.refresh()
            runCurrent()

            assertEquals(listOf(firstDate to 1, secondDate to 1, finalDate to 1), requestedPages)
            val firstDay = LocalDate.parse(firstDate)
            viewModel.loadMore(firstDay)
            runCurrent()
            assertTrue(pendingFirstDatePage != null)
            assertTrue(viewModel.state.value.days.first { it.date == firstDay }.loadingMore)

            viewModel.loadMore(LocalDate.parse(secondDate))
            viewModel.loadMore(LocalDate.parse(finalDate))
            viewModel.loadMore(LocalDate.parse("2026-11-04"))
            runCurrent()

            assertEquals(
                listOf(firstDate to 1, secondDate to 1, finalDate to 1, firstDate to 2),
                requestedPages,
            )
            assertTrue(viewModel.state.value.days.first { it.date == firstDay }.loadingMore)
            assertFalse(viewModel.state.value.days.first { it.date == LocalDate.parse(secondDate) }.loadingMore)
            assertFalse(viewModel.state.value.days.first { it.date == LocalDate.parse(finalDate) }.loadingMore)

            pendingFirstDatePage!!.resumeWith(
                Result.success(
                    MobileTimelineResponseApiResponse(0, timeline(firstDate, 2, false), "ok", "now"),
                ),
            )
            runCurrent()

            val firstDayState = viewModel.state.value.days.first { it.date == firstDay }
            assertFalse(firstDayState.loadingMore)
            assertEquals(2, firstDayState.timeline!!.page)
            assertEquals(3, firstDayState.timeline!!.items.size)
            assertFalse(viewModel.state.value.days.any { it.loadingMore })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun allDeviceCumulativeUsesSummaryTotalInsteadOfThePagedTimelineCap() = runTest {
        val date = "2026-11-01"
        val api = apiProxy { method, args ->
            when (method.name) {
                "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(
                    0,
                    summary(date, totalSeconds = 501, fallbackSeconds = 0),
                    "ok",
                    "now",
                )
                "getMobileTimeline" -> {
                    val page = args[2] as Int
                    val items = (1..MOBILE_USAGE_HISTORY_PAGE_SIZE).map { index ->
                        item("page-$page-$index", "session", durationSeconds = 1)
                    }
                    MobileTimelineResponseApiResponse(
                        0,
                        MobileTimelineResponse(
                            date = date,
                            deviceId = "device-a",
                            fallbackSummaries = emptyList(),
                            fallbackTotalCount = 0,
                            generatedAt = "2026-11-02T00:00:00Z",
                            hasMore = true,
                            items = items,
                            page = page,
                            pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
                            sessionTotalCount = 501,
                            sessions = items,
                            totalCount = 501,
                            truncated = true,
                        ),
                        "ok",
                        "now",
                    )
                }
                else -> error("Unexpected API call ${method.name}")
            }
        }

        val day = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), api)).loadAllDeviceDay(
            session(ownerA, 1),
            LocalDate.parse(date),
            listOf(device("device-a", "Phone A")),
        )

        val total = day.deviceTotals.single()
        assertEquals(501L, total.totalSeconds)
        assertEquals(500L, total.eventSeconds)
        assertTrue(total.truncated)
        assertFalse(total.timelineComplete)
        assertNull(total.error)
    }

    @Test
    fun cappedTimelineDoesNotReplaceCompleteDeviceSnapshotOnRefresh() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var capTimeline = false
            var deviceBTotal = 90L
            val deviceAPages = mutableListOf<Int>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        if (deviceId == "device-a") {
                            MobileUsageSummaryResponseApiResponse(0, null, "ok", "now")
                        } else {
                            MobileUsageSummaryResponseApiResponse(
                                0,
                                summary(date, totalSeconds = deviceBTotal, fallbackSeconds = 0, deviceId = deviceId),
                                "ok",
                                "now",
                            )
                        }
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        if (deviceId != "device-a") {
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(
                                    date,
                                    1,
                                    hasMore = false,
                                    deviceId = deviceId,
                                    eventDurationSeconds = deviceBTotal,
                                    fallbackDurationSeconds = 0,
                                ),
                                "ok",
                                "now",
                            )
                        } else {
                            deviceAPages += page
                            MobileTimelineResponseApiResponse(
                                0,
                                if (capTimeline) {
                                    fallbackPage(
                                        date = date,
                                        page = page,
                                        itemCount = 50,
                                        itemDurationSeconds = 1,
                                        hasMore = true,
                                    )
                                } else {
                                    fallbackPage(
                                        date = date,
                                        page = page,
                                        itemCount = if (page == 1) 50 else 10,
                                        itemDurationSeconds = 5,
                                        hasMore = page == 1,
                                    )
                                },
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            val initial = viewModel.state.value.days.single().deviceTotals
                .first { it.deviceId == "device-a" }
            assertEquals(300L, initial.totalSeconds)
            assertEquals(300L, initial.fallbackSeconds)
            assertTrue(initial.timelineComplete)
            assertEquals(listOf(1, 2), deviceAPages)

            capTimeline = true
            deviceBTotal = 120L
            deviceAPages.clear()
            viewModel.refresh()
            runCurrent()

            val refreshed = viewModel.state.value.days.single()
            val deviceA = refreshed.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(300L, deviceA.totalSeconds)
            assertEquals(300L, deviceA.fallbackSeconds)
            assertEquals(0L, deviceA.eventSeconds)
            assertTrue(deviceA.truncated)
            assertTrue(deviceA.timelineComplete)
            assertNull(deviceA.detailError)
            assertEquals(120L, refreshed.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun summaryCumulativeSurvivesTimelineFirstPageFailure() = runTest {
        val date = "2026-11-01"
        val api = apiProxy { method, args ->
            when (method.name) {
                "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(
                    0,
                    summary(date, totalSeconds = 300, fallbackSeconds = 0),
                    "ok",
                    "now",
                )
                "getMobileTimeline" -> throw IllegalStateException("timeline first page timeout")
                else -> error("Unexpected API call ${method.name}")
            }
        }

        val day = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), api)).loadAllDeviceDay(
            session(ownerA, 1),
            LocalDate.parse(date),
            listOf(device("device-a", "Phone A")),
        )

        val total = day.deviceTotals.single()
        assertEquals(300L, total.totalSeconds)
        assertTrue(total.hasUsage)
        assertNull(total.error)
        assertTrue(total.detailError.orEmpty().contains("timeline first page timeout"))
    }

    @Test
    fun laterPageFailureKeepsKnownServerEventsOutOfFallbackOnly() = runTest {
        val date = "2026-11-01"
        val api = apiProxy { method, args ->
            when (method.name) {
                "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(
                    0,
                    summary(date, totalSeconds = 30, fallbackSeconds = 30),
                    "ok",
                    "now",
                )
                "getMobileTimeline" -> {
                    val page = args[2] as Int
                    if (page == 2) throw IllegalStateException("device a page two timeout")
                    MobileTimelineResponseApiResponse(
                        0,
                        timeline(
                            date,
                            page,
                            hasMore = true,
                            eventDurationSeconds = 0,
                            fallbackDurationSeconds = 30,
                            sessionOnFirstPage = false,
                        ).copy(sessionTotalCount = 1),
                        "ok",
                        "now",
                    )
                }
                else -> error("Unexpected API call ${method.name}")
            }
        }

        val day = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), api)).loadAllDeviceDay(
            session(ownerA, 1),
            LocalDate.parse(date),
            listOf(device("device-a", "Phone A")),
        )

        val total = day.deviceTotals.single()
        assertEquals(30L, total.totalSeconds)
        assertEquals(30L, total.fallbackSeconds)
        assertEquals(0, total.eventSessionCount)
        assertEquals(1, total.timelineSessionTotalCount)
        assertFalse(total.fallbackOnly)
        assertTrue(total.detailError.orEmpty().contains("device a page two timeout"))
    }

    @Test
    fun firstPageEventsSurviveLaterTimelinePageFailure() = runTest {
        val date = "2026-11-01"
        val api = apiProxy { method, args ->
            when (method.name) {
                "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(
                    0,
                    summary(date, totalSeconds = 60, fallbackSeconds = 0),
                    "ok",
                    "now",
                )
                "getMobileTimeline" -> {
                    val page = args[2] as Int
                    if (page == 2) throw IllegalStateException("device a page two timeout")
                    MobileTimelineResponseApiResponse(
                        0,
                        timeline(
                            date,
                            page,
                            hasMore = true,
                            eventDurationSeconds = 60,
                            fallbackDurationSeconds = 0,
                        ).copy(sessionTotalCount = 2),
                        "ok",
                        "now",
                    )
                }
                else -> error("Unexpected API call ${method.name}")
            }
        }

        val day = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), api)).loadAllDeviceDay(
            session(ownerA, 1),
            LocalDate.parse(date),
            listOf(device("device-a", "Phone A")),
        )

        val total = day.deviceTotals.single()
        assertEquals(60L, total.totalSeconds)
        assertEquals(60L, total.eventSeconds)
        assertEquals(1, total.eventSessionCount)
        assertEquals(2, total.timelineSessionTotalCount)
        assertFalse(total.fallbackOnly)
        assertTrue(total.detailError.orEmpty().contains("device a page two timeout"))
    }

    @Test
    fun mixedSourceSameAppKeepsNinetySecondEventRowOutOfFallbackSection() {
        val session = item("session-1", "session", durationSeconds = 60)
        val fallback = item("fallback-1", "fallback", durationSeconds = 30)
        val mixedSummary = summary("2026-11-01", totalSeconds = 90, fallbackSeconds = 30).copy(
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
        )

        val sections = mobileUsageDaySections(
            mixedSummary,
            timeline("2026-11-01", 1, hasMore = false).copy(
                items = listOf(session, fallback),
                fallbackSummaries = listOf(fallback),
                sessions = listOf(session),
                totalCount = 2,
                sessionTotalCount = 1,
                fallbackTotalCount = 1,
            ),
        )

        assertEquals("events", mixedSummary.appRanking.single().source)
        assertEquals(90L, mixedSummary.appRanking.single().foregroundSeconds)
        assertEquals(30L, sections.fallbackSeconds)
        assertEquals(listOf(30L), sections.fallbackApps.map { it.seconds })
        assertEquals(60L, sections.eventSessions.single().durationSeconds)
        assertFalse(sections.fallbackOnly)
    }

    @Test
    fun pureEventDayKeepsNoFallbackSection() {
        val session = item("session-1", "session", durationSeconds = 60)
        val sections = mobileUsageDaySections(
            summary("2026-11-01", totalSeconds = 60, fallbackSeconds = 0),
            timeline(
                "2026-11-01",
                1,
                hasMore = false,
                fallbackDurationSeconds = 0,
            ).copy(
                items = listOf(session),
                fallbackSummaries = emptyList(),
                sessions = listOf(session),
                totalCount = 1,
                sessionTotalCount = 1,
                fallbackTotalCount = 0,
            ),
        )

        assertFalse(sections.hasFallback)
        assertTrue(sections.fallbackApps.isEmpty())
        assertEquals(0L, sections.fallbackSeconds)
        assertEquals(1, sections.eventSessions.size)
        assertEquals("events", sections.eventSessions.single().source)
    }

    @Test
    fun laterPageEventsPreventFallbackOnlyNoticeOnFirstPage() {
        val fallback = item("fallback-1", "fallback", durationSeconds = 30)
        val sections = mobileUsageDaySections(
            summary("2026-11-01", totalSeconds = 30, fallbackSeconds = 30),
            timeline(
                "2026-11-01",
                1,
                hasMore = true,
                eventDurationSeconds = 0,
                fallbackDurationSeconds = 30,
                sessionOnFirstPage = false,
            ).copy(
                items = listOf(fallback),
                fallbackSummaries = listOf(fallback),
                sessions = emptyList(),
                totalCount = 31,
                sessionTotalCount = 1,
                fallbackTotalCount = 1,
            ),
        )

        assertFalse(sections.fallbackOnly)
        assertEquals(30L, sections.fallbackSeconds)
        assertEquals(listOf("synthetic.app"), sections.fallbackApps.map { it.packageName })
        assertEquals(30L, sections.fallbackApps.single().seconds)
    }

    @Test
    fun allDeviceFirstFailureShowsReasonOnThatDeviceAndStillLoadsOthers() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        if (deviceId == "device-a") throw IllegalStateException("device a summary failed")
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            summary(date, totalSeconds = 90, fallbackSeconds = 0, deviceId = deviceId),
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> MobileTimelineResponseApiResponse(
                        0,
                        timeline(
                            date,
                            1,
                            hasMore = false,
                            deviceId = args[1] as String,
                            eventDurationSeconds = 90,
                            fallbackDurationSeconds = 0,
                        ),
                        "ok",
                        "now",
                    )
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            val day = viewModel.state.value.days.single()
            val failed = day.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(0L, failed.totalSeconds)
            assertTrue(failed.error.orEmpty().contains("device a summary failed"))
            assertEquals(90L, day.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun allDeviceRefreshFailurePreservesThatDeviceAndUpdatesSuccessfulDevice() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var deviceATotal = 60L
            var deviceBTotal = 90L
            var failDeviceA = false
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        if (deviceId == "device-a" && failDeviceA) {
                            throw IllegalStateException("device a summary timeout")
                        }
                        val total = if (deviceId == "device-a") deviceATotal else deviceBTotal
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            summary(date, totalSeconds = total, fallbackSeconds = 0, deviceId = deviceId),
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val total = if (deviceId == "device-a") deviceATotal else deviceBTotal
                        MobileTimelineResponseApiResponse(
                            0,
                            timeline(
                                date,
                                1,
                                hasMore = false,
                                deviceId = deviceId,
                                eventDurationSeconds = total,
                                fallbackDurationSeconds = 0,
                            ),
                            "ok",
                            "now",
                        )
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            val initial = viewModel.state.value.days.single()
            assertEquals(60L, initial.deviceTotals.first { it.deviceId == "device-a" }.totalSeconds)
            assertEquals(90L, initial.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)

            failDeviceA = true
            deviceBTotal = 120L
            viewModel.refresh()
            runCurrent()

            val failed = viewModel.state.value.days.single()
            val deviceA = failed.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(60L, deviceA.totalSeconds)
            assertEquals(60L, deviceA.eventSeconds)
            assertTrue(deviceA.error.orEmpty().contains("device a summary timeout"))
            assertEquals(120L, failed.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun allDeviceLaterPageFailureKeepsPreviousDeviceCumulative() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var failSecondPage = false
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        val total = if (deviceId == "device-a") 60L else 90L
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            summary(date, totalSeconds = total, fallbackSeconds = 0, deviceId = deviceId),
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        if (deviceId == "device-b") {
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(
                                    date,
                                    1,
                                    hasMore = false,
                                    deviceId = deviceId,
                                    eventDurationSeconds = 90,
                                    fallbackDurationSeconds = 0,
                                ),
                                "ok",
                                "now",
                            )
                        } else {
                            val page = args[2] as Int
                            if (page == 2 && failSecondPage) throw IllegalStateException("device a page two timeout")
                            val count = if (page == 1) 50 else 10
                            val items = (1..count).map { index ->
                                item("device-a-$page-$index", "session", durationSeconds = 1)
                            }
                            MobileTimelineResponseApiResponse(
                                0,
                                MobileTimelineResponse(
                                    date = date,
                                    deviceId = "device-a",
                                    fallbackSummaries = emptyList(),
                                    fallbackTotalCount = 0,
                                    generatedAt = "2026-11-02T00:00:00Z",
                                    hasMore = page == 1,
                                    items = items,
                                    page = page,
                                    pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
                                    sessionTotalCount = 60,
                                    sessions = items,
                                    totalCount = 60,
                                    truncated = page == 1,
                                ),
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()
            assertEquals(60L, viewModel.state.value.days.single().deviceTotals
                .first { it.deviceId == "device-a" }.totalSeconds)

            failSecondPage = true
            viewModel.refresh()
            runCurrent()

            val failed = viewModel.state.value.days.single()
            val deviceA = failed.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(60L, deviceA.totalSeconds)
            assertNull(deviceA.error)
            assertTrue(deviceA.detailError.orEmpty().contains("device a page two timeout"))
            assertEquals(90L, failed.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun deviceCardRetryRequestsOnlyThatDeviceAndLeavesOtherDevicesUntouched() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var failDeviceA = false
            var deviceATotal = 60L
            var deviceBTotal = 90L
            val requests = mutableListOf<String>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        requests += "summary:$deviceId"
                        if (deviceId == "device-a" && failDeviceA) {
                            throw IllegalStateException("device a summary timeout")
                        }
                        val total = if (deviceId == "device-a") deviceATotal else deviceBTotal
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            summary(date, totalSeconds = total, fallbackSeconds = 0, deviceId = deviceId),
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        requests += "timeline:$deviceId"
                        val total = if (deviceId == "device-a") deviceATotal else deviceBTotal
                        MobileTimelineResponseApiResponse(
                            0,
                            timeline(
                                date,
                                1,
                                hasMore = false,
                                deviceId = deviceId,
                                eventDurationSeconds = total,
                                fallbackDurationSeconds = 0,
                            ),
                            "ok",
                            "now",
                        )
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            failDeviceA = true
            viewModel.refresh()
            runCurrent()
            assertEquals(60L, viewModel.state.value.days.single().deviceTotals
                .first { it.deviceId == "device-a" }.totalSeconds)

            failDeviceA = false
            deviceATotal = 75L
            deviceBTotal = 150L
            requests.clear()
            viewModel.retryDevice(LocalDate.parse(date), "device-a")
            runCurrent()

            val recovered = viewModel.state.value.days.single()
            val deviceA = recovered.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(listOf("summary:device-a", "timeline:device-a"), requests)
            assertNull(deviceA.error)
            assertEquals(75L, deviceA.totalSeconds)
            assertEquals(90L, recovered.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun emptySummaryAccumulatesEventAndFallbackDurationsAcrossEveryTimelinePage() = runTest {
        val date = "2026-11-01"
        val pages = mutableListOf<Int>()
        val api = apiProxy { method, args ->
            when (method.name) {
                "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(
                    0,
                    summary(date, totalSeconds = 0, fallbackSeconds = 0),
                    "ok",
                    "now",
                )
                "getMobileTimeline" -> {
                    val page = args[2] as Int
                    pages += page
                    val items = when (page) {
                        1 -> listOf(
                            item("page-1-session", "session", durationSeconds = 10),
                            item("page-1-fallback", "fallback", durationSeconds = 20),
                        )
                        else -> listOf(
                            item("page-2-session", "session", durationSeconds = 40),
                            item("page-2-fallback", "fallback", durationSeconds = 30),
                        )
                    }
                    val timeline = MobileTimelineResponse(
                        date = date,
                        deviceId = "device-a",
                        fallbackSummaries = items.filter { it.kind == "fallback" },
                        fallbackTotalCount = 2,
                        generatedAt = "2026-11-02T00:00:00Z",
                        hasMore = page == 1,
                        items = items,
                        page = page,
                        pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
                        sessionTotalCount = 2,
                        sessions = items.filter { it.kind == "session" },
                        totalCount = 4,
                        truncated = page == 1,
                    )
                    MobileTimelineResponseApiResponse(0, timeline, "ok", "now")
                }
                else -> error("Unexpected API call ${method.name}")
            }
        }

        val total = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), api)).loadAllDeviceDay(
            session(ownerA, 1),
            LocalDate.parse(date),
            listOf(device("device-a", "Phone A")),
        ).deviceTotals.single()

        assertEquals(listOf(1, 2), pages)
        assertEquals(50L, total.eventSeconds)
        assertEquals(50L, total.fallbackSeconds)
        assertEquals(100L, total.totalSeconds)
        assertEquals(2, total.eventSessionCount)
        assertEquals(2, total.timelineSessionTotalCount)
        assertFalse(total.hasReferencedSummary)
        assertFalse(total.fallbackOnly)
        assertNull(total.error)
        assertNull(total.detailError)
    }

    @Test
    fun missingSummaryDataStillReadsEveryTimelinePageAndKeepsSourceTotals() = runTest {
        val date = "2026-11-01"
        val pages = mutableListOf<Int>()
        val api = apiProxy { method, args ->
            when (method.name) {
                "getMobileSummary" -> MobileUsageSummaryResponseApiResponse(0, null, "ok", "now")
                "getMobileTimeline" -> {
                    val page = args[2] as Int
                    pages += page
                    val items = when (page) {
                        1 -> listOf(
                            item("page-1-session", "session", durationSeconds = 20),
                            item("page-1-fallback", "fallback", durationSeconds = 10),
                        )
                        else -> listOf(
                            item("page-2-session", "session", durationSeconds = 30),
                            item("page-2-fallback", "fallback", durationSeconds = 40),
                        )
                    }
                    val timeline = MobileTimelineResponse(
                        date = date,
                        deviceId = "device-a",
                        fallbackSummaries = items.filter { it.kind == "fallback" },
                        fallbackTotalCount = 2,
                        generatedAt = "2026-11-02T00:00:00Z",
                        hasMore = page == 1,
                        items = items,
                        page = page,
                        pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
                        sessionTotalCount = 2,
                        sessions = items.filter { it.kind == "session" },
                        totalCount = 4,
                        truncated = page == 1,
                    )
                    MobileTimelineResponseApiResponse(0, timeline, "ok", "now")
                }
                else -> error("Unexpected API call ${method.name}")
            }
        }

        val total = MobileUsageHistoryRepository(FakeTransport(session(ownerA, 1), api)).loadAllDeviceDay(
            session(ownerA, 1),
            LocalDate.parse(date),
            listOf(device("device-a", "Phone A")),
        ).deviceTotals.single()

        assertEquals(listOf(1, 2), pages)
        assertEquals(50L, total.eventSeconds)
        assertEquals(50L, total.fallbackSeconds)
        assertEquals(100L, total.totalSeconds)
        assertEquals(2, total.eventSessionCount)
        assertEquals(2, total.timelineSessionTotalCount)
        assertFalse(total.fallbackOnly)
        assertNull(total.error)
        assertNull(total.detailError)
    }

    @Test
    fun zeroSummaryTimelineFailurePreservesPreviouslyLoadedPositiveDeviceTotal() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var zeroSummary = false
            var failDeviceATimeline = false
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        val total = when {
                            deviceId == "device-b" -> 90L
                            zeroSummary -> 0L
                            else -> 300L
                        }
                        val fallback = when {
                            deviceId == "device-b" -> 0L
                            zeroSummary -> 0L
                            else -> 120L
                        }
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            summary(date, totalSeconds = total, fallbackSeconds = fallback, deviceId = deviceId),
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        if (deviceId == "device-a" && failDeviceATimeline) {
                            throw IllegalStateException("device a timeline first page timeout")
                        }
                        val items = when (deviceId) {
                            "device-a" -> listOf(
                                item("device-a-session", "session", durationSeconds = 180),
                                item("device-a-fallback", "fallback", durationSeconds = 120),
                            )
                            else -> listOf(
                                item("device-b-session", "session", durationSeconds = 90),
                            )
                        }
                        MobileTimelineResponseApiResponse(
                            0,
                            MobileTimelineResponse(
                                date = date,
                                deviceId = deviceId,
                                fallbackSummaries = items.filter { it.kind == "fallback" },
                                fallbackTotalCount = items.count { it.kind == "fallback" },
                                generatedAt = "2026-11-02T00:00:00Z",
                                hasMore = false,
                                items = items,
                                page = page,
                                pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
                                sessionTotalCount = items.count { it.kind == "session" },
                                sessions = items.filter { it.kind == "session" },
                                totalCount = items.size,
                                truncated = false,
                            ),
                            "ok",
                            "now",
                        )
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            val initial = viewModel.state.value.days.single().deviceTotals
                .first { it.deviceId == "device-a" }
            assertEquals(300L, initial.totalSeconds)
            assertEquals(180L, initial.eventSeconds)
            assertEquals(120L, initial.fallbackSeconds)
            assertTrue(initial.hasReferencedSummary)

            zeroSummary = true
            failDeviceATimeline = true
            viewModel.refresh()
            runCurrent()

            val failedDay = viewModel.state.value.days.single()
            val deviceA = failedDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(300L, deviceA.totalSeconds)
            assertEquals(180L, deviceA.eventSeconds)
            assertEquals(120L, deviceA.fallbackSeconds)
            assertTrue(deviceA.hasReferencedSummary)
            assertNull(deviceA.error)
            assertTrue(deviceA.detailError.orEmpty().contains("device a timeline first page timeout"))
            assertEquals(90L, failedDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun zeroSummaryDeviceRetryPreservesPositiveTotalAndOnlyRequestsThatDevice() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var zeroSummary = false
            var failDeviceATimeline = false
            val requests = mutableListOf<String>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        requests += "summary:$deviceId"
                        val total = when {
                            deviceId == "device-b" -> 90L
                            zeroSummary -> 0L
                            else -> 300L
                        }
                        val fallback = when {
                            deviceId == "device-b" -> 0L
                            zeroSummary -> 0L
                            else -> 120L
                        }
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            summary(date, totalSeconds = total, fallbackSeconds = fallback, deviceId = deviceId),
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        requests += "timeline:$deviceId:$page"
                        if (deviceId == "device-a" && failDeviceATimeline) {
                            throw IllegalStateException("device a timeline first page timeout")
                        }
                        val items = when (deviceId) {
                            "device-a" -> listOf(
                                item("device-a-session", "session", durationSeconds = 180),
                                item("device-a-fallback", "fallback", durationSeconds = 120),
                            )
                            else -> listOf(
                                item("device-b-session", "session", durationSeconds = 90),
                            )
                        }
                        MobileTimelineResponseApiResponse(
                            0,
                            MobileTimelineResponse(
                                date = date,
                                deviceId = deviceId,
                                fallbackSummaries = items.filter { it.kind == "fallback" },
                                fallbackTotalCount = items.count { it.kind == "fallback" },
                                generatedAt = "2026-11-02T00:00:00Z",
                                hasMore = false,
                                items = items,
                                page = page,
                                pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
                                sessionTotalCount = items.count { it.kind == "session" },
                                sessions = items.filter { it.kind == "session" },
                                totalCount = items.size,
                                truncated = false,
                            ),
                            "ok",
                            "now",
                        )
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()
            assertEquals(
                300L,
                viewModel.state.value.days.single().deviceTotals
                    .first { it.deviceId == "device-a" }.totalSeconds,
            )

            zeroSummary = true
            failDeviceATimeline = true
            requests.clear()
            viewModel.retryDevice(LocalDate.parse(date), "device-a")
            runCurrent()

            val retried = viewModel.state.value.days.single()
            val deviceA = retried.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(300L, deviceA.totalSeconds)
            assertEquals(120L, deviceA.fallbackSeconds)
            assertTrue(deviceA.hasReferencedSummary)
            assertTrue(deviceA.detailError.orEmpty().contains("device a timeline first page timeout"))
            assertEquals(90L, retried.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertEquals(listOf("summary:device-a", "timeline:device-a:1"), requests)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun partialSecondPageFailureKeepsCompleteFallbackDetailOnRefresh() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var summaryMissing = true
            var zeroSummary = false
            var failSecondPage = false
            val pages = mutableListOf<Int>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        when {
                            deviceId != "device-a" -> MobileUsageSummaryResponseApiResponse(
                                0,
                                summary(date, totalSeconds = 90, fallbackSeconds = 0, deviceId = deviceId),
                                "ok",
                                "now",
                            )
                            summaryMissing -> MobileUsageSummaryResponseApiResponse(0, null, "ok", "now")
                            zeroSummary -> MobileUsageSummaryResponseApiResponse(
                                0,
                                summary(date, totalSeconds = 0, fallbackSeconds = 0, deviceId = deviceId),
                                "ok",
                                "now",
                            )
                            else -> MobileUsageSummaryResponseApiResponse(
                                0,
                                summary(date, totalSeconds = 300, fallbackSeconds = 300, deviceId = deviceId),
                                "ok",
                                "now",
                            )
                        }
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        if (deviceId != "device-a") {
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(
                                    date,
                                    1,
                                    hasMore = false,
                                    deviceId = deviceId,
                                    eventDurationSeconds = 90,
                                    fallbackDurationSeconds = 0,
                                ),
                                "ok",
                                "now",
                            )
                        } else {
                            pages += page
                            if (page == 2 && failSecondPage) {
                                throw IllegalStateException("HTTP 503 page two timeout")
                            }
                            MobileTimelineResponseApiResponse(
                                0,
                                fallbackPage(
                                    date = date,
                                    page = page,
                                    itemCount = if (page == 1) 50 else 10,
                                    itemDurationSeconds = 5,
                                    hasMore = page == 1,
                                ),
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            val initialDay = viewModel.state.value.days.single()
            val initial = initialDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(300L, initial.totalSeconds)
            assertEquals(300L, initial.fallbackSeconds)
            assertEquals(0L, initial.eventSeconds)
            assertEquals(0, initial.eventSessionCount)
            assertFalse(initial.hasReferencedSummary)
            assertNull(initial.error)
            assertNull(initial.detailError)
            assertEquals(listOf(1, 2), pages)
            assertEquals(90L, initialDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)

            summaryMissing = false
            zeroSummary = true
            failSecondPage = true
            pages.clear()
            viewModel.refresh()
            runCurrent()

            val failedDay = viewModel.state.value.days.single()
            val retained = failedDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(300L, retained.totalSeconds)
            assertEquals(300L, retained.fallbackSeconds)
            assertEquals(0L, retained.eventSeconds)
            assertEquals(0, retained.eventSessionCount)
            assertFalse(retained.hasReferencedSummary)
            assertNull(retained.error)
            assertTrue(retained.detailError.orEmpty().contains("读取第 2 页时间线失败"))
            assertTrue(retained.detailError.orEmpty().contains("503"))
            assertEquals(listOf(1, 2), pages)
            assertEquals(90L, failedDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun partialSecondPageFailureKeepsCompleteFallbackDetailAfterPositiveSummaryRefresh() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var zeroSummary = false
            var failSecondPage = false
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            if (deviceId != "device-a") {
                                summary(date, totalSeconds = 90, fallbackSeconds = 0, deviceId = deviceId)
                            } else if (zeroSummary) {
                                summary(date, totalSeconds = 0, fallbackSeconds = 0, deviceId = deviceId)
                            } else {
                                summary(date, totalSeconds = 300, fallbackSeconds = 300, deviceId = deviceId)
                            },
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        if (deviceId != "device-a") {
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(
                                    date,
                                    1,
                                    hasMore = false,
                                    deviceId = deviceId,
                                    eventDurationSeconds = 90,
                                    fallbackDurationSeconds = 0,
                                ),
                                "ok",
                                "now",
                            )
                        } else {
                            if (page == 2 && failSecondPage) {
                                throw IllegalStateException("HTTP 503 page two timeout")
                            }
                            MobileTimelineResponseApiResponse(
                                0,
                                fallbackPage(
                                    date = date,
                                    page = page,
                                    itemCount = if (page == 1) 50 else 10,
                                    itemDurationSeconds = 5,
                                    hasMore = page == 1,
                                ),
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            val initial = viewModel.state.value.days.single().deviceTotals
                .first { it.deviceId == "device-a" }
            assertEquals(300L, initial.totalSeconds)
            assertEquals(300L, initial.fallbackSeconds)
            assertEquals(300L, initial.reportedTotalSeconds)
            assertTrue(initial.hasReferencedSummary)

            zeroSummary = true
            failSecondPage = true
            viewModel.refresh()
            runCurrent()

            val failedDay = viewModel.state.value.days.single()
            val retained = failedDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(300L, retained.totalSeconds)
            assertEquals(300L, retained.fallbackSeconds)
            assertEquals(300L, retained.reportedTotalSeconds)
            assertTrue(retained.hasReferencedSummary)
            assertNull(retained.error)
            assertTrue(retained.detailError.orEmpty().contains("读取第 2 页时间线失败"))
            assertTrue(retained.detailError.orEmpty().contains("503"))
            assertEquals(90L, failedDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun positiveSummarySecondPageFailureKeepsSummaryFallbackAtomicOnRefresh() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var summaryTotal = 300L
            var summaryFallback = 300L
            var failSecondPage = false
            val pages = mutableListOf<Int>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            if (deviceId == "device-a") {
                                summary(
                                    date,
                                    totalSeconds = summaryTotal,
                                    fallbackSeconds = summaryFallback,
                                    deviceId = deviceId,
                                )
                            } else {
                                summary(date, totalSeconds = 90, fallbackSeconds = 0, deviceId = deviceId)
                            },
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        if (deviceId != "device-a") {
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(
                                    date,
                                    1,
                                    hasMore = false,
                                    deviceId = deviceId,
                                    eventDurationSeconds = 90,
                                    fallbackDurationSeconds = 0,
                                ),
                                "ok",
                                "now",
                            )
                        } else {
                            pages += page
                            if (page == 2 && failSecondPage) {
                                throw IllegalStateException("HTTP 503 page two timeout")
                            }
                            MobileTimelineResponseApiResponse(
                                0,
                                fallbackPage(
                                    date = date,
                                    page = page,
                                    itemCount = if (page == 1) 50 else 10,
                                    itemDurationSeconds = 5,
                                    hasMore = page == 1,
                                ),
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            val initial = viewModel.state.value.days.single().deviceTotals
                .first { it.deviceId == "device-a" }
            assertEquals(300L, initial.totalSeconds)
            assertEquals(300L, initial.fallbackSeconds)
            assertEquals(300L, initial.reportedTotalSeconds)
            assertTrue(initial.timelineComplete)

            summaryTotal = 240L
            summaryFallback = 60L
            failSecondPage = true
            pages.clear()
            viewModel.refresh()
            runCurrent()

            val failedDay = viewModel.state.value.days.single()
            val deviceA = failedDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(240L, deviceA.totalSeconds)
            assertEquals(60L, deviceA.fallbackSeconds)
            assertEquals(240L, deviceA.reportedTotalSeconds)
            assertTrue(deviceA.hasReferencedSummary)
            assertEquals(0L, deviceA.eventSeconds)
            assertEquals(0, deviceA.eventSessionCount)
            assertFalse(deviceA.timelineComplete)
            assertTrue(deviceA.detailError.orEmpty().contains("读取第 2 页时间线失败"))
            assertTrue(deviceA.detailError.orEmpty().contains("503"))
            assertEquals(listOf(1, 2), pages)
            assertEquals(90L, failedDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun continuousPartialFailureKeepsPreviousPositiveSummaryAndFallbackPairedOnRefresh() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var summaryMode = "positive"
            var failureText = "HTTP 503 initial page two"
            val pages = mutableListOf<Int>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        val payload = when {
                            deviceId != "device-a" -> summary(
                                date,
                                totalSeconds = 90,
                                fallbackSeconds = 0,
                                deviceId = deviceId,
                            )
                            summaryMode == "missing" -> null
                            else -> summary(
                                date,
                                totalSeconds = 240,
                                fallbackSeconds = 60,
                                deviceId = deviceId,
                            )
                        }
                        MobileUsageSummaryResponseApiResponse(0, payload, "ok", "now")
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        if (deviceId != "device-a") {
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(
                                    date,
                                    1,
                                    hasMore = false,
                                    deviceId = deviceId,
                                    eventDurationSeconds = 90,
                                    fallbackDurationSeconds = 0,
                                ),
                                "ok",
                                "now",
                            )
                        } else {
                            pages += page
                            if (page == 2) {
                                throw IllegalStateException(failureText)
                            }
                            MobileTimelineResponseApiResponse(
                                0,
                                fallbackPage(
                                    date = date,
                                    page = page,
                                    itemCount = if (page == 1) 50 else 10,
                                    itemDurationSeconds = 5,
                                    hasMore = page == 1,
                                ),
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            val initial = viewModel.state.value.days.single().deviceTotals
                .first { it.deviceId == "device-a" }
            assertEquals(240L, initial.totalSeconds)
            assertEquals(60L, initial.fallbackSeconds)
            assertEquals(240L, initial.reportedTotalSeconds)
            assertFalse(initial.timelineComplete)
            assertTrue(initial.detailError.orEmpty().contains("initial page two"))
            assertEquals(listOf(1, 2), pages)
            assertEquals(
                90L,
                viewModel.state.value.days.single().deviceTotals
                    .first { it.deviceId == "device-b" }.totalSeconds,
            )

            summaryMode = "missing"
            failureText = "HTTP 503 continuous page two refresh"
            pages.clear()
            viewModel.refresh()
            runCurrent()

            val retainedDay = viewModel.state.value.days.single()
            val retained = retainedDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(240L, retained.totalSeconds)
            assertEquals(60L, retained.fallbackSeconds)
            assertEquals(240L, retained.reportedTotalSeconds)
            assertTrue(retained.hasReferencedSummary)
            assertFalse(retained.timelineComplete)
            assertTrue(retained.detailError.orEmpty().contains("读取第 2 页时间线失败"))
            assertTrue(retained.detailError.orEmpty().contains("continuous page two refresh"))
            assertEquals(listOf(1, 2), pages)
            assertEquals(90L, retainedDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun positiveSummarySecondPageFailureKeepsSummaryFallbackAtomicOnDeviceRetry() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var summaryTotal = 300L
            var summaryFallback = 300L
            var failSecondPage = false
            val requests = mutableListOf<String>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        requests += "summary:$deviceId"
                        MobileUsageSummaryResponseApiResponse(
                            0,
                            if (deviceId == "device-a") {
                                summary(
                                    date,
                                    totalSeconds = summaryTotal,
                                    fallbackSeconds = summaryFallback,
                                    deviceId = deviceId,
                                )
                            } else {
                                summary(date, totalSeconds = 90, fallbackSeconds = 0, deviceId = deviceId)
                            },
                            "ok",
                            "now",
                        )
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        requests += "timeline:$deviceId:$page"
                        if (deviceId != "device-a") {
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(
                                    date,
                                    1,
                                    hasMore = false,
                                    deviceId = deviceId,
                                    eventDurationSeconds = 90,
                                    fallbackDurationSeconds = 0,
                                ),
                                "ok",
                                "now",
                            )
                        } else {
                            if (page == 2 && failSecondPage) {
                                throw IllegalStateException("HTTP 503 page two timeout")
                            }
                            MobileTimelineResponseApiResponse(
                                0,
                                fallbackPage(
                                    date = date,
                                    page = page,
                                    itemCount = if (page == 1) 50 else 10,
                                    itemDurationSeconds = 5,
                                    hasMore = page == 1,
                                ),
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()
            assertEquals(
                300L,
                viewModel.state.value.days.single().deviceTotals
                    .first { it.deviceId == "device-a" }.totalSeconds,
            )

            summaryTotal = 240L
            summaryFallback = 60L
            failSecondPage = true
            requests.clear()
            viewModel.retryDevice(LocalDate.parse(date), "device-a")
            runCurrent()

            val retriedDay = viewModel.state.value.days.single()
            val deviceA = retriedDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(240L, deviceA.totalSeconds)
            assertEquals(60L, deviceA.fallbackSeconds)
            assertEquals(240L, deviceA.reportedTotalSeconds)
            assertTrue(deviceA.hasReferencedSummary)
            assertFalse(deviceA.timelineComplete)
            assertTrue(deviceA.detailError.orEmpty().contains("读取第 2 页时间线失败"))
            assertTrue(deviceA.detailError.orEmpty().contains("503"))
            assertEquals(90L, retriedDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertEquals(listOf("summary:device-a", "timeline:device-a:1", "timeline:device-a:2"), requests)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun continuousPartialFailureKeepsPreviousPositiveSummaryAndFallbackPairedOnDeviceRetry() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var summaryMode = "positive"
            var failureText = "HTTP 503 initial page two"
            val requests = mutableListOf<String>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        requests += "summary:$deviceId"
                        val payload = when {
                            deviceId != "device-a" -> summary(
                                date,
                                totalSeconds = 90,
                                fallbackSeconds = 0,
                                deviceId = deviceId,
                            )
                            summaryMode == "zero" -> summary(
                                date,
                                totalSeconds = 0,
                                fallbackSeconds = 0,
                                deviceId = deviceId,
                            )
                            else -> summary(
                                date,
                                totalSeconds = 240,
                                fallbackSeconds = 60,
                                deviceId = deviceId,
                            )
                        }
                        MobileUsageSummaryResponseApiResponse(0, payload, "ok", "now")
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        requests += "timeline:$deviceId:$page"
                        if (deviceId != "device-a") {
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(
                                    date,
                                    1,
                                    hasMore = false,
                                    deviceId = deviceId,
                                    eventDurationSeconds = 90,
                                    fallbackDurationSeconds = 0,
                                ),
                                "ok",
                                "now",
                            )
                        } else {
                            if (page == 2) {
                                throw IllegalStateException(failureText)
                            }
                            MobileTimelineResponseApiResponse(
                                0,
                                fallbackPage(
                                    date = date,
                                    page = page,
                                    itemCount = if (page == 1) 50 else 10,
                                    itemDurationSeconds = 5,
                                    hasMore = page == 1,
                                ),
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            val initial = viewModel.state.value.days.single().deviceTotals
                .first { it.deviceId == "device-a" }
            assertEquals(240L, initial.totalSeconds)
            assertEquals(60L, initial.fallbackSeconds)
            assertEquals(240L, initial.reportedTotalSeconds)
            assertFalse(initial.timelineComplete)
            assertTrue(initial.detailError.orEmpty().contains("initial page two"))
            assertEquals(90L, viewModel.state.value.days.single().deviceTotals
                .first { it.deviceId == "device-b" }.totalSeconds)

            summaryMode = "zero"
            failureText = "HTTP 503 continuous page two retry"
            requests.clear()
            viewModel.retryDevice(LocalDate.parse(date), "device-a")
            runCurrent()

            val retriedDay = viewModel.state.value.days.single()
            val retained = retriedDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(240L, retained.totalSeconds)
            assertEquals(60L, retained.fallbackSeconds)
            assertEquals(240L, retained.reportedTotalSeconds)
            assertTrue(retained.hasReferencedSummary)
            assertFalse(retained.timelineComplete)
            assertTrue(retained.detailError.orEmpty().contains("读取第 2 页时间线失败"))
            assertTrue(retained.detailError.orEmpty().contains("continuous page two retry"))
            assertEquals(90L, retriedDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertEquals(
                listOf("summary:device-a", "timeline:device-a:1", "timeline:device-a:2"),
                requests,
            )
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun partialSecondPageFailureKeepsCompleteFallbackDetailOnDeviceRetryAndCompleteRetryReplaces() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            val devices = listOf(device("device-a", "Phone A"), device("device-b", "Phone B"))
            var summaryMissing = true
            var zeroSummary = false
            var failSecondPage = false
            var pageOneItemSeconds = 5L
            val requests = mutableListOf<String>()
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, devices, "ok", "now")
                    "getMobileSummary" -> {
                        val deviceId = args[1] as String
                        requests += "summary:$deviceId"
                        when {
                            deviceId != "device-a" -> MobileUsageSummaryResponseApiResponse(
                                0,
                                summary(date, totalSeconds = 90, fallbackSeconds = 0, deviceId = deviceId),
                                "ok",
                                "now",
                            )
                            summaryMissing -> MobileUsageSummaryResponseApiResponse(0, null, "ok", "now")
                            zeroSummary -> MobileUsageSummaryResponseApiResponse(
                                0,
                                summary(date, totalSeconds = 0, fallbackSeconds = 0, deviceId = deviceId),
                                "ok",
                                "now",
                            )
                            else -> MobileUsageSummaryResponseApiResponse(
                                0,
                                summary(date, totalSeconds = 300, fallbackSeconds = 300, deviceId = deviceId),
                                "ok",
                                "now",
                            )
                        }
                    }
                    "getMobileTimeline" -> {
                        val deviceId = args[1] as String
                        val page = args[2] as Int
                        requests += "timeline:$deviceId:$page"
                        if (deviceId != "device-a") {
                            MobileTimelineResponseApiResponse(
                                0,
                                timeline(
                                    date,
                                    1,
                                    hasMore = false,
                                    deviceId = deviceId,
                                    eventDurationSeconds = 90,
                                    fallbackDurationSeconds = 0,
                                ),
                                "ok",
                                "now",
                            )
                        } else {
                            if (page == 2 && failSecondPage) {
                                throw IllegalStateException("HTTP 503 page two timeout")
                            }
                            MobileTimelineResponseApiResponse(
                                0,
                                fallbackPage(
                                    date = date,
                                    page = page,
                                    itemCount = if (page == 1) 50 else 10,
                                    itemDurationSeconds = if (page == 1) pageOneItemSeconds else 5,
                                    hasMore = page == 1,
                                ),
                                "ok",
                                "now",
                            )
                        }
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()
            assertEquals(
                300L,
                viewModel.state.value.days.single().deviceTotals
                    .first { it.deviceId == "device-a" }.totalSeconds,
            )

            summaryMissing = false
            zeroSummary = true
            failSecondPage = true
            requests.clear()
            viewModel.retryDevice(LocalDate.parse(date), "device-a")
            runCurrent()

            var retriedDay = viewModel.state.value.days.single()
            var deviceA = retriedDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(300L, deviceA.totalSeconds)
            assertEquals(300L, deviceA.fallbackSeconds)
            assertEquals(0L, deviceA.eventSeconds)
            assertEquals(0, deviceA.eventSessionCount)
            assertFalse(deviceA.hasReferencedSummary)
            assertNull(deviceA.error)
            assertTrue(deviceA.detailError.orEmpty().contains("读取第 2 页时间线失败"))
            assertTrue(deviceA.detailError.orEmpty().contains("503"))
            assertEquals(90L, retriedDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertEquals(
                listOf("summary:device-a", "timeline:device-a:1", "timeline:device-a:2"),
                requests,
            )

            failSecondPage = false
            pageOneItemSeconds = 4L
            requests.clear()
            viewModel.retryDevice(LocalDate.parse(date), "device-a")
            runCurrent()

            retriedDay = viewModel.state.value.days.single()
            deviceA = retriedDay.deviceTotals.first { it.deviceId == "device-a" }
            assertEquals(250L, deviceA.totalSeconds)
            assertEquals(250L, deviceA.fallbackSeconds)
            assertEquals(0L, deviceA.eventSeconds)
            assertEquals(0, deviceA.eventSessionCount)
            assertFalse(deviceA.hasReferencedSummary)
            assertNull(deviceA.error)
            assertNull(deviceA.detailError)
            assertEquals(90L, retriedDay.deviceTotals.first { it.deviceId == "device-b" }.totalSeconds)
            assertEquals(
                listOf("summary:device-a", "timeline:device-a:1", "timeline:device-a:2"),
                requests,
            )
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun loadMoreDuringRefreshCancelsRefreshAndEndsPageLoadingOnSuccess() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            var summaryMode = "ok"
            var pendingRefreshSummary: Continuation<Any?>? = null
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(
                        0,
                        listOf(device("device-a", "Phone A")),
                        "ok",
                        "now",
                    )
                    "getMobileSummary" -> {
                        if (summaryMode == "suspend") {
                            summaryMode = "ok"
                            pendingRefreshSummary = args.last() as Continuation<Any?>
                            COROUTINE_SUSPENDED
                        } else {
                            MobileUsageSummaryResponseApiResponse(0, summary(date), "ok", "now")
                        }
                    }
                    "getMobileTimeline" -> {
                        val page = args[2] as Int
                        MobileTimelineResponseApiResponse(0, timeline(date, page), "ok", "now")
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setDevice("device-a")
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()
            assertEquals(1, viewModel.state.value.days.single().timeline!!.page)

            summaryMode = "suspend"
            viewModel.refresh()
            runCurrent()
            assertTrue(pendingRefreshSummary != null)
            assertTrue(viewModel.state.value.loading)

            viewModel.loadMore(LocalDate.parse(date))
            runCurrent()

            val loaded = viewModel.state.value.days.single().timeline!!
            assertEquals(2, loaded.page)
            assertEquals(3, loaded.items.size)
            assertFalse(viewModel.state.value.loading)
            assertFalse(viewModel.state.value.days.single().loadingMore)
            assertNull(viewModel.state.value.days.single().error)
            pendingRefreshSummary?.resumeWith(Result.failure(CancellationException("superseded")))
            runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun loadMoreDuringRefreshCancelsRefreshAndKeepsContentWhenPageFails() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            var summaryMode = "ok"
            var pendingRefreshSummary: Continuation<Any?>? = null
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(
                        0,
                        listOf(device("device-a", "Phone A")),
                        "ok",
                        "now",
                    )
                    "getMobileSummary" -> {
                        if (summaryMode == "suspend") {
                            summaryMode = "ok"
                            pendingRefreshSummary = args.last() as Continuation<Any?>
                            COROUTINE_SUSPENDED
                        } else {
                            MobileUsageSummaryResponseApiResponse(0, summary(date), "ok", "now")
                        }
                    }
                    "getMobileTimeline" -> {
                        val page = args[2] as Int
                        if (page == 2) throw IllegalStateException("page two timeout")
                        MobileTimelineResponseApiResponse(0, timeline(date, page), "ok", "now")
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setDevice("device-a")
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()

            summaryMode = "suspend"
            viewModel.refresh()
            runCurrent()
            assertTrue(pendingRefreshSummary != null)

            viewModel.loadMore(LocalDate.parse(date))
            runCurrent()

            val day = viewModel.state.value.days.single()
            assertEquals(listOf("synthetic-1", "synthetic-2"), day.timeline!!.items.map { it.id })
            assertTrue(day.error.orEmpty().contains("page two timeout"))
            assertEquals(MobileUsageDayRetry.MORE, day.retry)
            assertFalse(viewModel.state.value.loading)
            assertFalse(day.loadingMore)
            pendingRefreshSummary?.resumeWith(Result.failure(CancellationException("superseded")))
            runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun dayRetryDuringRefreshCancelsRefreshAndEndsLoadingOnSuccess() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            var summaryMode = "fail"
            var pendingRefreshSummary: Continuation<Any?>? = null
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(
                        0,
                        listOf(device("device-a", "Phone A")),
                        "ok",
                        "now",
                    )
                    "getMobileSummary" -> {
                        when (summaryMode) {
                            "fail" -> throw IllegalStateException("first summary timeout")
                            "suspend" -> {
                                summaryMode = "ok"
                                pendingRefreshSummary = args.last() as Continuation<Any?>
                                COROUTINE_SUSPENDED
                            }
                            else -> MobileUsageSummaryResponseApiResponse(0, summary(date), "ok", "now")
                        }
                    }
                    "getMobileTimeline" -> MobileTimelineResponseApiResponse(
                        0,
                        timeline(date, 1, hasMore = false),
                        "ok",
                        "now",
                    )
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setDevice("device-a")
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()
            assertEquals(MobileUsageDayRetry.DAY, viewModel.state.value.days.single().retry)

            summaryMode = "suspend"
            viewModel.refresh()
            runCurrent()
            assertTrue(pendingRefreshSummary != null)

            viewModel.loadMore(LocalDate.parse(date))
            runCurrent()

            val day = viewModel.state.value.days.single()
            assertNull(day.error)
            assertNull(day.retry)
            assertEquals("2026-11-01", day.summary!!.date)
            assertFalse(viewModel.state.value.loading)
            assertFalse(day.loadingMore)
            pendingRefreshSummary?.resumeWith(Result.failure(CancellationException("superseded")))
            runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun dayRetryDuringRefreshCancelsRefreshAndEndsLoadingWhenRetryFails() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val date = "2026-11-01"
            var summaryMode = "fail"
            var pendingRefreshSummary: Continuation<Any?>? = null
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(
                        0,
                        listOf(device("device-a", "Phone A")),
                        "ok",
                        "now",
                    )
                    "getMobileSummary" -> {
                        when (summaryMode) {
                            "fail" -> throw IllegalStateException("first summary timeout")
                            "suspend" -> {
                                summaryMode = "retry-fail"
                                pendingRefreshSummary = args.last() as Continuation<Any?>
                                COROUTINE_SUSPENDED
                            }
                            "retry-fail" -> throw IllegalStateException("retry summary timeout")
                            else -> MobileUsageSummaryResponseApiResponse(0, summary(date), "ok", "now")
                        }
                    }
                    "getMobileTimeline" -> MobileTimelineResponseApiResponse(
                        0,
                        timeline(date, 1, hasMore = false),
                        "ok",
                        "now",
                    )
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = MobileUsageHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.setDevice("device-a")
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            runCurrent()
            assertEquals(MobileUsageDayRetry.DAY, viewModel.state.value.days.single().retry)

            summaryMode = "suspend"
            viewModel.refresh()
            runCurrent()
            assertTrue(pendingRefreshSummary != null)

            viewModel.loadMore(LocalDate.parse(date))
            runCurrent()

            val day = viewModel.state.value.days.single()
            assertTrue(day.error.orEmpty().contains("retry summary timeout"))
            assertEquals(MobileUsageDayRetry.DAY, day.retry)
            assertFalse(viewModel.state.value.loading)
            assertFalse(day.loadingMore)
            pendingRefreshSummary?.resumeWith(Result.failure(CancellationException("superseded")))
            runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun apiProxy(block: (java.lang.reflect.Method, Array<out Any?>) -> Any?): ApiService =
        Proxy.newProxyInstance(ApiService::class.java.classLoader, arrayOf(ApiService::class.java)) { _, method, args ->
            block(method, args ?: emptyArray())
        } as ApiService

    private fun session(owner: String, generation: Long) = NativeWorkbenchSession(
        BoundUploadSession("https://pim.example", owner), generation,
    )

    private class FakeTransport(
        var current: NativeWorkbenchSession?,
        private val api: ApiService,
    ) : NativeWorkbenchTransport {
        override fun currentSession(): NativeWorkbenchSession? = current
        override fun isCurrent(session: NativeWorkbenchSession): Boolean = current == session
        override fun apiFor(session: NativeWorkbenchSession): ApiService {
            check(isCurrent(session))
            return api
        }
    }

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

    private fun summary(
        date: String,
        totalSeconds: Long = 60,
        fallbackSeconds: Long = 0,
        deviceId: String = "device-a",
    ) = MobileUsageSummaryResponse(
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
        date = date,
        deviceId = deviceId,
        fallbackForegroundSeconds = fallbackSeconds,
        generatedAt = "2026-11-02T00:00:00Z",
        qualityIssueCount = 0,
        syncBatches = emptyList(),
        totalForegroundSeconds = totalSeconds,
    )

    private fun timeline(
        date: String,
        page: Int,
        hasMore: Boolean = page == 1,
        deviceId: String = "device-a",
        eventDurationSeconds: Long = 60,
        fallbackDurationSeconds: Long = 60,
        sessionOnFirstPage: Boolean = true,
    ) = MobileTimelineResponse(
        date = date,
        deviceId = deviceId,
        fallbackSummaries = if (page == 1 && fallbackDurationSeconds > 0) {
            listOf(item("synthetic-2", "fallback", deviceId, fallbackDurationSeconds))
        } else {
            emptyList()
        },
        fallbackTotalCount = if (fallbackDurationSeconds > 0) 1 else 0,
        generatedAt = "2026-11-02T00:00:00Z",
        hasMore = hasMore,
        items = when (page) {
            1 -> buildList {
                if (sessionOnFirstPage) add(item("synthetic-1", "session", deviceId, eventDurationSeconds))
                if (fallbackDurationSeconds > 0) add(item("synthetic-2", "fallback", deviceId, fallbackDurationSeconds))
            }
            2 -> listOf(item("synthetic-3", "session", deviceId, eventDurationSeconds))
            else -> emptyList()
        },
        page = page,
        pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
        sessionTotalCount = if (page == 1) 1 else 2,
        sessions = when (page) {
            1 -> if (sessionOnFirstPage) listOf(item("synthetic-1", "session", deviceId, eventDurationSeconds)) else emptyList()
            2 -> listOf(item("synthetic-3", "session", deviceId, eventDurationSeconds))
            else -> emptyList()
        },
        totalCount = 2 + if (fallbackDurationSeconds > 0) 1 else 0,
        truncated = hasMore,
    )

    private fun fallbackPage(
        date: String,
        page: Int,
        itemCount: Int,
        itemDurationSeconds: Long,
        hasMore: Boolean,
        deviceId: String = "device-a",
    ): MobileTimelineResponse {
        val items = (1..itemCount).map { index ->
            item("fallback-$page-$index", "fallback", deviceId, itemDurationSeconds)
        }
        return MobileTimelineResponse(
            date = date,
            deviceId = deviceId,
            fallbackSummaries = items,
            fallbackTotalCount = 60,
            generatedAt = "2026-11-02T00:00:00Z",
            hasMore = hasMore,
            items = items,
            page = page,
            pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
            sessionTotalCount = 0,
            sessions = emptyList(),
            totalCount = 60,
            truncated = hasMore,
        )
    }

    private fun item(
        id: String,
        kind: String,
        deviceId: String = "device-a",
        durationSeconds: Long = 60,
    ) = MobileTimelineItemDto(
        confidence = 1.0,
        deviceId = deviceId,
        displayName = "Synthetic app",
        durationSeconds = durationSeconds,
        end = "2026-11-01T10:01:00Z",
        id = id,
        kind = kind,
        packageName = "synthetic.app",
        reason = "synthetic",
        source = if (kind == "fallback") "fallback" else "events",
        start = "2026-11-01T10:00:00Z",
    )
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class MobileUsageHistoryProductionTransportTest {
    private lateinit var server: MockWebServer
    private lateinit var transport: BoundNativeWorkbenchTransport
    private lateinit var binding: BoundUploadSession
    private lateinit var authInterceptor: AuthInterceptor

    private val ownerId = "11111111-1111-4111-8111-111111111111"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()
        val preferences: SharedPreferences = context.getSharedPreferences(
            "p02-mobile-timeline-transport-" + System.nanoTime(),
            Context.MODE_PRIVATE,
        )
        val tokenManager = TokenManager(TestPreferencesFactory(preferences))
        val settingsStore = ServerSettingsStore(context, tokenManager)
        settingsStore.setBaseUrl(server.url("/api/v1/").toString())
        val serverIdentity = PimServerEndpoints.from(settingsStore.getBaseUrl()).trustedOrigin
        assertTrue(
            tokenManager.saveOwned(
                accessToken = "bound-access-token",
                refreshToken = "bound-refresh-token",
                expiresAtUtcMillis = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1),
                serverIdentity = serverIdentity,
                ownerId = ownerId,
                ownerName = "P02 owner",
            ),
        )
        binding = BoundUploadSession(serverIdentity, ownerId)
        authInterceptor = AuthInterceptor(
            tokenManager,
            AuthRefreshCoordinator(
                tokenManager,
                AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected },
            ),
            settingsStore,
        )
        transport = BoundNativeWorkbenchTransport(
            tokenManager,
            ApiClientProvider(
                okHttpClient = OkHttpClient.Builder().addInterceptor(authInterceptor).build(),
                json = Json { ignoreUnknownKeys = true },
                settingsStore = settingsStore,
            ),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun nativeWorkbenchTransportSendsTimelineGetWithBoundTokenAndRejectsOtherShapes() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "code": 0,
                      "message": "ok",
                      "timestamp": "2026-11-01T00:00:00Z",
                      "data": {
                        "date": "2026-11-01",
                        "deviceId": "device-a",
                        "fallbackSummaries": [],
                        "fallbackTotalCount": 0,
                        "generatedAt": "2026-11-01T00:00:00Z",
                        "hasMore": false,
                        "items": [],
                        "page": 1,
                        "pageSize": 50,
                        "sessionTotalCount": 0,
                        "sessions": [],
                        "totalCount": 0,
                        "truncated": false
                      }
                    }
                    """.trimIndent(),
                ),
        )
        val api = transport.apiFor(checkNotNull(transport.currentSession()))

        val response = api.getMobileTimeline(
            date = "2026-11-01",
            deviceId = "device-a",
            page = 1,
            pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
        )

        assertEquals(0, response.code)
        assertEquals("2026-11-01", response.data?.date)
        val recorded = server.takeRequest(15, TimeUnit.SECONDS)
        assertNotNull(recorded)
        assertEquals("GET", recorded!!.method)
        assertEquals("/api/v1/mobile/timeline", recorded.requestUrl!!.encodedPath)
        assertEquals("2026-11-01", recorded.requestUrl!!.queryParameter("date"))
        assertEquals("device-a", recorded.requestUrl!!.queryParameter("deviceId"))
        assertEquals("1", recorded.requestUrl!!.queryParameter("page"))
        assertEquals("50", recorded.requestUrl!!.queryParameter("pageSize"))
        assertEquals("Bearer bound-access-token", recorded.getHeader("Authorization"))
        assertEquals(1, server.requestCount)

        val guardedClient = OkHttpClient.Builder()
            .addInterceptor(nativeWorkbenchTagInterceptor())
            .addInterceptor(authInterceptor)
            .build()
        val rejectedRequests = listOf(
            Request.Builder()
                .url(server.url("/api/v1/mobile/timeline?date=2026-11-01"))
                .post("{}".toRequestBody())
                .build(),
            Request.Builder().url(server.url("/api/v1/mobile/timeline/")).build(),
            Request.Builder().url(server.url("/api/v1/mobile/timeline/extra")).build(),
        )
        rejectedRequests.forEach { request ->
            try {
                guardedClient.newCall(request).execute().close()
                fail("${request.method} ${request.url.encodedPath} must be rejected before network")
            } catch (_: UploadSessionChangedException) {
            }
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun boundLocationHistoryReadsEffectiveCoordinatesAndOverviewWithTheSameFilters() = runBlocking {
        val query = locationHistoryQuery("2026-11-01", "2026-11-01", "device-a", java.time.ZoneOffset.UTC)
        val session = checkNotNull(transport.currentSession())
        val repository = LocationHistoryRepository(transport)
        fun enqueue(data: String) {
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
                """{"code":0,"message":"ok","timestamp":"2026-11-02T00:00:00Z","data":$data}""",
            ))
        }
        enqueue(
            """{
                "deviceId":"device-a", "maxAccuracyMeters":50, "points":[{
                    "id":"point-1", "deviceId":"device-a", "latitude":30.1234567, "longitude":120.7654321,
                    "recordedAtUtc":"2026-11-01T09:00:00Z", "submittedAtUtc":"2026-11-01T09:00:01Z",
                    "horizontalAccuracyMeters":5, "isAutoSubmitted":true, "quality":"usable",
                    "sourceKind":"auto", "provider":"fused", "rawJson":"{}"
                }]
            }""",
        )
        enqueue(
            """{
                "range":{"localStartDate":"2026-11-01", "localEndDate":"2026-11-01", "timezone":"UTC",
                         "rangeStartUtc":"2026-11-01T00:00:00Z", "rangeEndUtc":"2026-11-02T00:00:00Z"},
                "generatedAt":"2026-11-02T00:00:00Z", "pointCount":1234, "usablePointCount":1230,
                "rejectedPointCount":4, "activeSpanSeconds":600, "distanceMeters":4200.5, "stayCount":3,
                "longestStaySeconds":45, "averageAccuracyMeters":5, "qualityIssueCount":4, "qualityFlags":[]
            }""",
        )

        val point = repository.points(session, query).single()
        val overview = repository.overview(session, query)
        assertEquals(30.1234567, point.latitude, 0.0)
        assertEquals(120.7654321, point.longitude, 0.0)
        assertEquals(1234, overview.pointCount)
        assertEquals(4200.5, overview.distanceMeters, 0.0)
        for (path in listOf("history", "analytics/overview")) {
            val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            val url = checkNotNull(request.requestUrl)
            assertEquals("GET", request.method)
            assertEquals("/api/v1/mobile/location/$path", url.encodedPath)
            assertEquals(query.startUtc, url.queryParameter("rangeStartUtc"))
            assertEquals(query.endUtc, url.queryParameter("rangeEndUtc"))
            assertEquals("device-a", url.queryParameter("deviceId"))
            assertEquals("50.0", url.queryParameter("maxAccuracyMeters"))
            assertEquals("Bearer bound-access-token", request.getHeader("Authorization"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun nativeWorkbenchBlocksLocationChangesBeforeSendingARequest() {
        val guardedClient = OkHttpClient.Builder()
            .addInterceptor(nativeWorkbenchTagInterceptor())
            .addInterceptor(authInterceptor)
            .build()
        val point = "points/11111111-1111-4111-8111-111111111111"
        val mutations = listOf(
            "POST" to "history",
            "POST" to "analytics/overview",
            "PATCH" to point,
            "DELETE" to point,
            "POST" to "$point/restore",
            "POST" to "points/exclusions",
            "POST" to "points/fill",
            "POST" to "segments/merge",
            "POST" to "places",
        )
        server.enqueue(MockResponse().setResponseCode(405))
        for ((method, path) in mutations) {
            val request = Request.Builder()
                .url(server.url("/api/v1/mobile/location/$path"))
                .method(method, "{}".toRequestBody())
                .build()
            try {
                guardedClient.newCall(request).execute().close()
                fail("Unexpectedly sent $method $path")
            } catch (_: UploadSessionChangedException) {
                assertEquals(0, server.requestCount)
            }
        }
    }

    @Test
    fun boundTransportDeviceRetryRequestsOnlyTheFailedDevice() = runBlocking {
        val date = "2026-11-01"
        var failDeviceASummary = true
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                val deviceId = url.queryParameter("deviceId")
                val body = when (url.encodedPath) {
                    "/api/v1/mobile/devices/manage" -> json.encodeToString(
                        DeviceListDtoIReadOnlyListApiResponse(
                            0,
                            listOf(device("device-a", "Phone A"), device("device-b", "Phone B")),
                            "ok",
                            "now",
                        ),
                    )
                    "/api/v1/mobile/summary" -> {
                        if (deviceId == "device-a" && failDeviceASummary) {
                            return MockResponse().setResponseCode(500)
                        }
                        json.encodeToString(
                            MobileUsageSummaryResponseApiResponse(
                                0,
                                summaryResponse(date, checkNotNull(deviceId)),
                                "ok",
                                "now",
                            ),
                        )
                    }
                    "/api/v1/mobile/timeline" -> json.encodeToString(
                        MobileTimelineResponseApiResponse(
                            0,
                            timelineResponse(date, checkNotNull(deviceId)),
                            "ok",
                            "now",
                        ),
                    )
                    else -> return MockResponse().setResponseCode(404)
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(body)
            }
        }

        Dispatchers.setMain(Dispatchers.Default)
        try {
            val viewModel = MobileUsageHistoryViewModel(transport)
            viewModel.setStartDate(date)
            viewModel.setEndDate(date)
            viewModel.refresh()
            val initial = withTimeout(20_000) {
                viewModel.state.first { state ->
                    !state.loading && state.days.singleOrNull()?.deviceTotals?.size == 2
                }
            }
            val failed = initial.days.single().deviceTotals.first { it.deviceId == "device-a" }
            assertTrue(failed.error.orEmpty().contains("HTTP 500"))
            assertEquals(
                90L,
                initial.days.single().deviceTotals.first { it.deviceId == "device-b" }.totalSeconds,
            )

            failDeviceASummary = false
            requests.clear()
            viewModel.retryDevice(LocalDate.parse(date), "device-a")
            val recovered = withTimeout(20_000) {
                viewModel.state.first { state ->
                    val day = state.days.singleOrNull()
                    val deviceA = day?.deviceTotals?.firstOrNull { it.deviceId == "device-a" }
                    !state.loading && day?.loadingMore == false && deviceA != null &&
                        deviceA.error == null && deviceA.detailError == null &&
                        deviceA.totalSeconds == 60L
                }
            }

            assertEquals(
                listOf("/api/v1/mobile/summary", "/api/v1/mobile/timeline"),
                requests.map { it.requestUrl!!.encodedPath },
            )
            assertTrue(requests.all { it.requestUrl!!.queryParameter("deviceId") == "device-a" })
            assertEquals(
                90L,
                recovered.days.single().deviceTotals.first { it.deviceId == "device-b" }.totalSeconds,
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun nativeWorkbenchTagInterceptor(): Interceptor {
        val routeClass = Class.forName("com.pim.core.network.BoundUploadRoute")
        val nativeWorkbench = routeClass.enumConstants
            .first { (it as Enum<*>).name == "NativeWorkbench" }
        val interceptorClass = Class.forName("com.pim.core.network.BoundUploadTagInterceptor")
        val constructor = interceptorClass.getDeclaredConstructor(BoundUploadSession::class.java, routeClass)
        constructor.isAccessible = true
        return constructor.newInstance(binding, nativeWorkbench) as Interceptor
    }

    private fun summaryResponse(date: String, deviceId: String): MobileUsageSummaryResponse {
        val totalSeconds = if (deviceId == "device-a") 60L else 90L
        return MobileUsageSummaryResponse(
            appRanking = listOf(
                MobileAppUsageSummaryDto(
                    categoryName = null,
                    displayName = "Synthetic app",
                    foregroundSeconds = totalSeconds,
                    lastUsedAt = null,
                    launchCount = 1,
                    packageName = "synthetic.app",
                    sessionCount = 1,
                    share = 1.0,
                    source = "events",
                ),
            ),
            appSwitchCount = 0,
            appsUsed = 1,
            completeness = 1.0,
            date = date,
            deviceId = deviceId,
            fallbackForegroundSeconds = 0,
            generatedAt = "2026-11-02T00:00:00Z",
            qualityIssueCount = 0,
            syncBatches = emptyList(),
            totalForegroundSeconds = totalSeconds,
        )
    }

    private fun timelineResponse(date: String, deviceId: String): MobileTimelineResponse {
        val totalSeconds = if (deviceId == "device-a") 60L else 90L
        val session = MobileTimelineItemDto(
            confidence = 1.0,
            deviceId = deviceId,
            displayName = "Synthetic app",
            durationSeconds = totalSeconds,
            end = "2026-11-01T10:01:00Z",
            id = "session-$deviceId",
            kind = "session",
            packageName = "synthetic.app",
            reason = "synthetic",
            source = "events",
            start = "2026-11-01T10:00:00Z",
        )
        return MobileTimelineResponse(
            date = date,
            deviceId = deviceId,
            fallbackSummaries = emptyList(),
            fallbackTotalCount = 0,
            generatedAt = "2026-11-02T00:00:00Z",
            hasMore = false,
            items = listOf(session),
            page = 1,
            pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
            sessionTotalCount = 1,
            sessions = listOf(session),
            totalCount = 1,
            truncated = false,
        )
    }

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
}

private class TestPreferencesFactory(
    private val preferences: SharedPreferences,
) : SecurePreferencesFactory {
    override fun open(): SharedPreferences = preferences
}
