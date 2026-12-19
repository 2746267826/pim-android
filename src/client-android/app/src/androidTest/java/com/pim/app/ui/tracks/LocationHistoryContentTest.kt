package com.pim.app.ui.tracks

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.MobileAnalyticsRangeDto
import com.pim.core.contract.MobileLocationAnalyticsOverviewResponse
import com.pim.core.contract.MobileLocationPointDto
import com.pim.core.contract.MobileLocationTrackDto
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Rule
import org.junit.Test

class LocationHistoryContentTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun currentCoordinatesFollowTheLatestReadAndTrackSwitchKeepsTheRangeTotals() {
        val localTime = LocalDateTime.parse("2026-11-01T10:30:00").atZone(ZoneId.systemDefault())
        val point = MobileLocationPointDto(
            id = "point-1",
            deviceId = "device-a",
            recordedAtUtc = localTime.toInstant().toString(),
            submittedAtUtc = localTime.plusHours(1).toInstant().toString(),
            latitude = 30.1234567,
            longitude = 120.7654321,
            horizontalAccuracyMeters = 5.0,
            isAutoSubmitted = true,
            provider = "fused",
            sourceKind = "auto",
            quality = "usable",
            rawJson = """{"latitude":12.3456789,"longitude":23.4567890}""",
        )
        val overview = MobileLocationAnalyticsOverviewResponse(
            activeSpanSeconds = 600,
            averageAccuracyMeters = 5.0,
            distanceMeters = 4200.0,
            generatedAt = point.submittedAtUtc,
            longestStaySeconds = 100,
            pointCount = 1234,
            qualityFlags = emptyList(),
            qualityIssueCount = 4,
            range = MobileAnalyticsRangeDto(
                "2026-11-01", "2026-11-01", "2026-11-02T00:00:00Z", "2026-11-01T00:00:00Z", "UTC",
            ),
            rejectedPointCount = 4,
            stayCount = 3,
            usablePointCount = 1230,
        )
        val track = MobileLocationTrackDto(
            id = "track-a",
            deviceId = point.deviceId,
            distanceMeters = 800.0,
            durationSeconds = 600,
            startUtc = point.recordedAtUtc,
            endUtc = localTime.plusMinutes(10).toInstant().toString(),
            pointCount = 12,
            qualityFlags = emptyList(),
            segmentCount = 0,
            segments = emptyList(),
        )
        var state by mutableStateOf(LocationHistoryUiState(
            startDate = "2026-11-01",
            endDate = "2026-11-01",
            points = listOf(point),
            overview = overview,
            tracks = listOf(track),
            totalTrackCount = 1,
        ))
        compose.setContent {
            PimTheme {
                LocationHistoryContent(
                    state = state,
                    onStartDateChange = {},
                    onEndDateChange = {},
                    onDeviceChange = { state = state.copy(selectedDeviceId = it) },
                    onSearch = {
                        state = state.copy(
                            points = listOf(point.copy(latitude = 30.0000001, longitude = 120.0000002)),
                            overview = overview.copy(distanceMeters = 3500.0),
                        )
                    },
                    onOpenSegment = { _, _ -> },
                    onLoadMore = {},
                    onOpenLegacy = {},
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        val list = compose.onNodeWithTag("location-history")
        fun show(text: String) {
            list.performScrollToNode(hasText(text))
            compose.onNodeWithText(text).assertIsDisplayed()
        }
        show("里程 4.20 公里 · 停留 3 次")
        show("2026-11-01 10:30:00 · device-a")
        show("当前采用坐标：30.1234567, 120.7654321")
        compose.onNodeWithText("12.3456789", substring = true).assertDoesNotExist()

        list.performScrollToIndex(0)
        compose.onNodeWithTag("location-history-device-filter").performClick()
        compose.onNodeWithText("device-a").performClick()
        compose.onNodeWithText("设备：device-a").assertIsDisplayed()
        compose.onNodeWithTag("location-history-search").performClick()
        show("当前采用坐标：30.0000001, 120.0000002")
        compose.onNodeWithText("30.1234567", substring = true).assertDoesNotExist()
        show("轨迹（1）")
        val tracksTab = compose.onNodeWithTag("location-history-tracks")
        tracksTab.performClick()
        tracksTab.assertIsSelected()
        show("距离 800 米 · 10 分钟 · 12 点")
        val coordinateNodes = compose.onAllNodesWithText("当前采用坐标", substring = true)
        val coordinateNodeCount =
            coordinateNodes.fetchSemanticsNodes(atLeastOneRootRequired = false).size
        repeat(coordinateNodeCount) { index ->
            coordinateNodes[index].assertIsNotDisplayed()
        }
        show("里程 3.50 公里 · 停留 3 次")
        show("定位点")
        compose.onNodeWithText("定位点").performClick()
        show("当前采用坐标：30.0000001, 120.0000002")
    }
}
