package com.pim.app.ui.tracks

import com.pim.app.nativework.NativeWorkbenchSession
import com.pim.app.nativework.NativeWorkbenchTransport
import com.pim.core.contract.DeviceListDtoIReadOnlyListApiResponse
import com.pim.core.contract.MobileAnalyticsRangeDto
import com.pim.core.contract.MobileLocationAnalyticsOverviewResponse
import com.pim.core.contract.MobileLocationAnalyticsOverviewResponseApiResponse
import com.pim.core.contract.MobileLocationHistoryResponse
import com.pim.core.contract.MobileLocationHistoryResponseApiResponse
import com.pim.core.contract.MobileLocationPathPointDto
import com.pim.core.contract.MobileLocationPointDto
import com.pim.core.contract.MobileLocationSegmentDto
import com.pim.core.contract.MobileLocationSegmentPointPageDto
import com.pim.core.contract.MobileLocationSegmentPointPageDtoApiResponse
import com.pim.core.contract.MobileLocationTrackDto
import com.pim.core.contract.MobileLocationTrackDtoIReadOnlyListApiResponse
import com.pim.core.network.ApiService
import com.pim.core.network.BoundUploadSession
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationHistoryViewModelTest {
    private val ownerA = "11111111-1111-4111-8111-111111111111"
    private val ownerB = "22222222-2222-4222-8222-222222222222"

    @Test
    fun queryUsesLocalDateBoundaryAndRejectsRangeLongerThanSevenDays() {
        val query = locationHistoryQuery(
            startDate = "2026-11-01",
            endDate = "2026-11-07",
            deviceId = "device-a",
            zoneId = ZoneId.of("America/Los_Angeles"),
        )

        assertEquals("2026-11-01T07:00:00Z", query.startUtc)
        assertEquals("2026-11-08T08:00:00Z", query.endUtc)
        assertEquals("America/Los_Angeles", query.timeZone)
        assertEquals("device-a", query.deviceId)
        assertTrue(runCatching {
            locationHistoryQuery("2026-11-01", "2026-11-08", null, ZoneId.of("UTC"))
        }.exceptionOrNull()?.message.orEmpty().contains("最多覆盖 7 天"))
        assertTrue(runCatching {
            locationHistoryQuery("2026-11-01", "+999999999-12-31", null, ZoneId.of("UTC"))
        }.exceptionOrNull()?.message.orEmpty().contains("结束日期"))
    }

    @Test
    fun delayedTracksResponseAfterOwnerChangeClearsOldFilterAndData() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            var pendingTracks: Continuation<Any?>? = null
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                    "getMobileLocationHistory" -> history(listOf(point("old-location")))
                    "getMobileLocationOverview" -> overview()
                    "getMobileLocationTracks" -> {
                        pendingTracks = args.last() as Continuation<Any?>
                        COROUTINE_SUSPENDED
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val transport = FakeTransport(session(ownerA, 1), api)
            val viewModel = LocationHistoryViewModel(transport)
            viewModel.setDevice("device-a")
            viewModel.refresh()
            runCurrent()

            assertTrue(pendingTracks != null)
            transport.current = session(ownerB, 2)
            pendingTracks!!.resumeWith(Result.success(
                MobileLocationTrackDtoIReadOnlyListApiResponse(0, listOf(track("owner-a-track")), "ok", "now")
            ))
            runCurrent()

            assertTrue(viewModel.state.value.tracks.isEmpty())
            assertTrue(viewModel.state.value.points.isEmpty())
            assertNull(viewModel.state.value.overview)
            assertEquals(0, viewModel.state.value.totalTrackCount)
            assertNull(viewModel.state.value.selectedDeviceId)
            assertTrue(viewModel.state.value.devices.isEmpty())
            assertFalse(viewModel.state.value.loading)
            assertTrue(viewModel.state.value.message.orEmpty().contains("旧位置数据已清除"))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun repositoryRejectsErrorCodeAndMissingDataInsteadOfReturningEmptyTracks() = runTest {
        val query = locationHistoryQuery(
            "2026-11-01",
            "2026-11-01",
            null,
            ZoneId.of("UTC"),
        )

        val rejected = LocationHistoryRepository(
            FakeTransport(
                session(ownerA, 1),
                apiProxy { method, _ ->
                    when (method.name) {
                        "getMobileLocationTracks" -> MobileLocationTrackDtoIReadOnlyListApiResponse(
                            403,
                            emptyList(),
                            "forbidden",
                            "now",
                        )
                        else -> error("Unexpected API call ${method.name}")
                    }
                },
            ),
        )
        val codeError = runCatching { rejected.tracks(session(ownerA, 1), query) }.exceptionOrNull()
        assertTrue(codeError is IllegalStateException)
        assertTrue(codeError?.message.orEmpty().contains("forbidden"))

        val missing = LocationHistoryRepository(
            FakeTransport(
                session(ownerA, 1),
                apiProxy { method, _ ->
                    when (method.name) {
                        "getMobileLocationTracks" -> MobileLocationTrackDtoIReadOnlyListApiResponse(
                            0,
                            null,
                            "ok",
                            "now",
                        )
                        else -> error("Unexpected API call ${method.name}")
                    }
                },
            ),
        )
        val missingError = runCatching { missing.tracks(session(ownerA, 1), query) }.exceptionOrNull()
        assertTrue(missingError is IllegalStateException)
        assertTrue(missingError?.message.orEmpty().contains("未返回数据"))
    }

    @Test
    fun trackDisplayIsCappedAndPointPagesUseCursorAndBoundedPageSize() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val pointCalls = mutableListOf<Pair<String?, Int?>>()
            val tracks = (1..55).map { track("track-$it") }
            val api = apiProxy { method, args ->
                when (method.name) {
                    "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                    "getMobileLocationHistory" -> history(emptyList())
                    "getMobileLocationOverview" -> overview()
                    "getMobileLocationTracks" -> MobileLocationTrackDtoIReadOnlyListApiResponse(0, tracks, "ok", "now")
                    "getMobileLocationSegmentPoints" -> {
                        pointCalls += (args[7] as String?) to (args[8] as Int?)
                        val index = pointCalls.size
                        MobileLocationSegmentPointPageDtoApiResponse(
                            0,
                            MobileLocationSegmentPointPageDto(
                                hasMore = index == 1,
                                items = listOf(point("point-$index")),
                                nextCursor = if (index == 1) "cursor-2" else null,
                            ),
                            "ok",
                            "now",
                        )
                    }
                    else -> error("Unexpected API call ${method.name}")
                }
            }
            val viewModel = LocationHistoryViewModel(FakeTransport(session(ownerA, 1), api))
            viewModel.refresh()
            runCurrent()

            assertEquals(55, viewModel.state.value.totalTrackCount)
            assertEquals(LOCATION_HISTORY_MAX_RENDERED_TRACKS, viewModel.state.value.tracks.size)
            val selectedTrack = viewModel.state.value.tracks.first()
            viewModel.openSegment(selectedTrack, selectedTrack.segments.first())
            runCurrent()
            assertEquals(LOCATION_HISTORY_POINTS_PAGE_SIZE, pointCalls[0].second)
            assertEquals("point-1", viewModel.state.value.detailPoints.single().id)
            assertTrue(viewModel.state.value.detailHasMore)

            viewModel.loadNextPointsPage()
            runCurrent()
            assertEquals("cursor-2", pointCalls[1].first)
            assertEquals(LOCATION_HISTORY_POINTS_PAGE_SIZE, pointCalls[1].second)
            assertEquals(listOf("point-1", "point-2"), viewModel.state.value.detailPoints.map { it.id })
            assertFalse(viewModel.state.value.detailHasMore)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun refreshReplacesCoordinatesAndFullRangeStatsEvenWithoutTracks() = withMainDispatcher {
        var latest = point("one").copy(rawJson = """{"latitude":12.0,"longitude":13.0}""")
        var distance = 4700.0
        val reads = mutableMapOf<String, List<Any?>>()
        val api = apiProxy { method, args ->
            reads[method.name] = args.dropLast(1)
            when (method.name) {
                "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                "getMobileLocationHistory" -> history(listOf(latest))
                "getMobileLocationOverview" -> overview(distance)
                "getMobileLocationTracks" -> tracks(emptyList())
                else -> error("Unexpected API call ${method.name}")
            }
        }
        val viewModel = LocationHistoryViewModel(FakeTransport(session(ownerA, 1), api))
        val date = LocalDate.of(2026, 11, 1)
        viewModel.setStartDate(date.toString())
        viewModel.setEndDate(date.toString())
        viewModel.setDevice("device-a")
        viewModel.refresh()
        runCurrent()

        val expected = listOf(
            date.atStartOfDay(ZoneId.systemDefault()).toInstant().toString(),
            date.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toString(),
            "device-a", 50.0,
        )
        assertEquals(expected, reads["getMobileLocationHistory"])
        assertEquals(expected, reads["getMobileLocationOverview"])
        assertEquals(expected, reads["getMobileLocationTracks"])
        assertEquals(latest, viewModel.state.value.points.single())
        assertEquals(4700.0, checkNotNull(viewModel.state.value.overview).distanceMeters, 0.0)
        assertNull(viewModel.state.value.message)

        latest = latest.copy(latitude = 30.1234567, longitude = 120.7654321)
        distance = 3500.0
        viewModel.refresh()
        runCurrent()
        assertEquals(latest, viewModel.state.value.points.single())
        assertEquals(3500.0, checkNotNull(viewModel.state.value.overview).distanceMeters, 0.0)
        viewModel.setEndDate("2026-11-09")
        assertTrue(viewModel.state.value.points.isEmpty())
        assertNull(viewModel.state.value.overview)
        viewModel.refresh()
        assertTrue(viewModel.state.value.error.orEmpty().contains("最多覆盖 7 天"))
        assertNull(viewModel.state.value.query)
    }

    @Test
    fun failedReadsKeepSuccessfulSectionsAndRetryCanReturnAnEmptyResult() = withMainDispatcher {
        var fail = true
        val api = apiProxy { method, _ ->
            when (method.name) {
                "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                "getMobileLocationHistory" -> if (fail) {
                    history(listOf(point("must-not-appear"))).copy(code = 403, message = "private server text")
                } else history(emptyList())
                "getMobileLocationOverview" -> if (fail) overview().copy(data = null) else overview(0.0)
                "getMobileLocationTracks" -> if (fail) tracks(listOf(track("still-readable"))) else tracks(emptyList())
                else -> error("Unexpected API call ${method.name}")
            }
        }
        val viewModel = LocationHistoryViewModel(FakeTransport(session(ownerA, 1), api))
        viewModel.refresh()
        runCurrent()
        val failed = viewModel.state.value
        assertTrue(failed.points.isEmpty())
        assertNull(failed.overview)
        assertEquals("still-readable", failed.tracks.single().id)
        assertTrue(failed.error.orEmpty().contains("定位点"))
        assertTrue(failed.error.orEmpty().contains("统计"))
        assertFalse(failed.error.orEmpty().contains("private server text"))
        assertNull(failed.message)

        fail = false
        viewModel.refresh()
        runCurrent()
        val empty = viewModel.state.value
        assertNull(empty.error)
        assertTrue(empty.message.orEmpty().contains("暂无"))
        assertEquals(0, empty.totalTrackCount)
        assertFalse(empty.loading)
        assertEquals(0.0, checkNotNull(empty.overview).distanceMeters, 0.0)
    }

    @Test
    fun delayedPointReadCannotReplaceNewerDeviceResults() = withMainDispatcher {
        var late: Continuation<Any?>? = null
        val api = apiProxy { method, args ->
            when (method.name) {
                "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                "getMobileLocationHistory" -> if (args[2] == "device-a") {
                    late = args.last() as Continuation<Any?>
                    COROUTINE_SUSPENDED
                } else history(listOf(point("new").copy(deviceId = "device-b")))
                "getMobileLocationOverview" -> overview(if (args[2] == "device-a") 900.0 else 80.0)
                "getMobileLocationTracks" -> tracks(emptyList())
                else -> error("Unexpected API call ${method.name}")
            }
        }
        val viewModel = LocationHistoryViewModel(FakeTransport(session(ownerA, 1), api))
        viewModel.setDevice("device-a")
        viewModel.refresh()
        runCurrent()
        viewModel.setDevice("device-b")
        viewModel.refresh()
        runCurrent()
        assertEquals("new", viewModel.state.value.points.single().id)

        checkNotNull(late).resumeWith(Result.success(history(listOf(point("old")))))
        runCurrent()
        val fresh = viewModel.state.value
        assertEquals("device-b", fresh.selectedDeviceId)
        assertEquals("new", fresh.points.single().id)
        assertEquals(80.0, checkNotNull(fresh.overview).distanceMeters, 0.0)
        assertFalse(fresh.loading)
        assertNull(fresh.error)
    }

    @Test
    fun inconsistentDeviceResultsAreRejectedAndRetryKeepsTheFirstPage() = withMainDispatcher {
        val cursors = mutableListOf<String?>()
        val wrongDevice = point("unrelated").copy(deviceId = "device-b")
        val api = apiProxy { method, args ->
            when (method.name) {
                "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                "getMobileLocationHistory" -> history(listOf(wrongDevice))
                "getMobileLocationOverview" -> overview()
                "getMobileLocationTracks" -> tracks(listOf(track("a")))
                "getMobileLocationSegmentPoints" -> {
                    cursors += args[7] as String?
                    val page = when (cursors.size) {
                        1 -> MobileLocationSegmentPointPageDto(true, listOf(point("first")), "next")
                        2 -> MobileLocationSegmentPointPageDto(false, listOf(wrongDevice))
                        else -> MobileLocationSegmentPointPageDto(false, listOf(point("second")))
                    }
                    MobileLocationSegmentPointPageDtoApiResponse(0, page, "ok", "now")
                }
                else -> error("Unexpected API call ${method.name}")
            }
        }
        val viewModel = LocationHistoryViewModel(FakeTransport(session(ownerA, 1), api))
        viewModel.setDevice("device-a")
        viewModel.refresh()
        runCurrent()
        assertTrue(viewModel.state.value.points.isEmpty())
        assertTrue(viewModel.state.value.error.orEmpty().contains("定位点"))
        val track = viewModel.state.value.tracks.single()
        viewModel.openSegment(track, track.segments.single())
        runCurrent()
        viewModel.loadNextPointsPage()
        runCurrent()
        val failure = viewModel.state.value
        assertEquals("first", failure.detailPoints.single().id)
        assertTrue(failure.detailHasMore)
        assertTrue(failure.detailError.orEmpty().contains("重试"))

        viewModel.loadNextPointsPage()
        runCurrent()
        val recovered = viewModel.state.value
        assertEquals(listOf(null, "next", "next"), cursors)
        assertEquals(listOf("first", "second"), recovered.detailPoints.map { it.id })
        assertFalse(recovered.detailHasMore)
        assertNull(recovered.detailError)
    }

    @Test
    fun serverChangeClearsVisibleHistoryAndRejectsLateDetailBeforeAnotherRefresh() = withMainDispatcher {
        var pending: Continuation<Any?>? = null
        val api = apiProxy { method, args ->
            when (method.name) {
                "getManagedDevices" -> DeviceListDtoIReadOnlyListApiResponse(0, emptyList(), "ok", "now")
                "getMobileLocationHistory" -> history(listOf(point("old")))
                "getMobileLocationOverview" -> overview()
                "getMobileLocationTracks" -> tracks(listOf(track("a")))
                "getMobileLocationSegmentPoints" -> {
                    pending = args.last() as Continuation<Any?>
                    COROUTINE_SUSPENDED
                }
                else -> error("Unexpected API call ${method.name}")
            }
        }
        val transport = FakeTransport(session(ownerA, 1), api)
        val viewModel = LocationHistoryViewModel(transport)
        viewModel.setDevice("device-a")
        viewModel.refresh()
        runCurrent()
        val track = viewModel.state.value.tracks.single()
        viewModel.openSegment(track, track.segments.single())
        runCurrent()
        assertTrue(viewModel.state.value.detailLoading)
        assertEquals("old", viewModel.state.value.points.single().id)

        transport.current = NativeWorkbenchSession(BoundUploadSession("https://new.example", ownerA), 2)
        transport.sessionIdentityChanges.value = 2L
        runCurrent()
        val cleared = viewModel.state.value
        assertTrue(cleared.points.isEmpty())
        assertTrue(cleared.tracks.isEmpty())
        assertNull(cleared.selectedDeviceId)
        assertNull(cleared.overview)
        assertNull(cleared.selectedSegment)
        assertFalse(cleared.detailLoading)
        assertTrue(cleared.message.orEmpty().contains("旧位置数据已清除"))
        checkNotNull(pending).resumeWith(Result.success(
            MobileLocationSegmentPointPageDtoApiResponse(
                0, MobileLocationSegmentPointPageDto(false, listOf(point("late"))), "ok", "now",
            ),
        ))
        runCurrent()
        assertEquals(cleared, viewModel.state.value)

        transport.current = null
        viewModel.refresh()
        assertTrue(viewModel.state.value.message.orEmpty().contains("请先登录"))
        assertNull(viewModel.state.value.query)
    }

    private fun withMainDispatcher(block: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun history(points: List<MobileLocationPointDto>) = MobileLocationHistoryResponseApiResponse(
        0, MobileLocationHistoryResponse(maxAccuracyMeters = 50.0, points = points), "ok", "now",
    )

    private fun tracks(data: List<MobileLocationTrackDto>) =
        MobileLocationTrackDtoIReadOnlyListApiResponse(0, data, "ok", "now")

    private fun overview(distance: Double = 1200.0) = MobileLocationAnalyticsOverviewResponseApiResponse(
        0,
        MobileLocationAnalyticsOverviewResponse(
            activeSpanSeconds = 600,
            averageAccuracyMeters = 5.0,
            distanceMeters = distance,
            generatedAt = "2026-11-02T00:00:00Z",
            longestStaySeconds = 0,
            pointCount = if (distance == 0.0) 0 else 12,
            qualityFlags = emptyList(),
            qualityIssueCount = 0,
            range = MobileAnalyticsRangeDto(
                "2026-11-01", "2026-11-01", "2026-11-02T00:00:00Z", "2026-11-01T00:00:00Z", "UTC",
            ),
            rejectedPointCount = 0,
            stayCount = 0,
            usablePointCount = if (distance == 0.0) 0 else 12,
        ),
        "ok", "now",
    )

    private fun apiProxy(block: (java.lang.reflect.Method, Array<out Any?>) -> Any?): ApiService =
        Proxy.newProxyInstance(ApiService::class.java.classLoader, arrayOf(ApiService::class.java)) { _, method, args ->
            block(method, args ?: emptyArray())
        } as ApiService

    private fun session(owner: String, generation: Long) = NativeWorkbenchSession(
        BoundUploadSession("https://pim.example", owner),
        generation,
    )

    private class FakeTransport(
        var current: NativeWorkbenchSession?,
        private val api: ApiService,
    ) : NativeWorkbenchTransport {
        override val sessionIdentityChanges = MutableStateFlow(current?.identityGeneration ?: 0L)
        override fun currentSession(): NativeWorkbenchSession? = current
        override fun isCurrent(session: NativeWorkbenchSession): Boolean = current == session
        override fun apiFor(session: NativeWorkbenchSession): ApiService {
            check(isCurrent(session))
            return api
        }
    }

    private fun track(id: String) = MobileLocationTrackDto(
        deviceId = "device-a",
        distanceMeters = 1200.0,
        durationSeconds = 600,
        endUtc = "2026-11-01T11:00:00Z",
        id = id,
        pointCount = 2,
        qualityFlags = emptyList(),
        segmentCount = 1,
        segments = listOf(segment(id)),
        startUtc = "2026-11-01T10:00:00Z",
    )

    private fun segment(trackId: String) = MobileLocationSegmentDto(
        averageAccuracyMeters = 5.0,
        averageSpeedMetersPerSecond = 2.0,
        deviceId = "device-a",
        distanceMeters = 1200.0,
        durationSeconds = 600,
        endUtc = "2026-11-01T11:00:00Z",
        id = "segment-$trackId",
        kind = "walking",
        localEnd = "2026-11-01 11:00",
        localStart = "2026-11-01 10:00",
        maxAccuracyMeters = 8.0,
        path = listOf(
            MobileLocationPathPointDto(5.0, "path-a", 37.0, -122.0, "good", emptyList(), "2026-11-01T10:00:00Z"),
            MobileLocationPathPointDto(5.0, "path-b", 37.1, -122.1, "good", emptyList(), "2026-11-01T11:00:00Z"),
        ),
        pointCount = 2,
        quality = "good",
        qualityFlags = emptyList(),
        startUtc = "2026-11-01T10:00:00Z",
        trackId = trackId,
    )

    private fun point(id: String) = MobileLocationPointDto(
        deviceId = "device-a",
        horizontalAccuracyMeters = 5.0,
        id = id,
        isAutoSubmitted = true,
        latitude = 37.0,
        longitude = -122.0,
        provider = "fused",
        quality = "good",
        rawJson = "{}",
        recordedAtUtc = "2026-11-01T10:30:00Z",
        sourceKind = "foreground",
        submittedAtUtc = "2026-11-01T10:30:01Z",
    )
}
