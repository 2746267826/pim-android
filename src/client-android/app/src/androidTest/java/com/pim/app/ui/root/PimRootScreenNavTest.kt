package com.pim.app.ui.root

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.pressBack
import com.pim.app.MainActivity
import com.pim.app.ui.theme.PimTheme
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PimRootScreenNavTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    private val allTags = listOf(
        "pim-nav-today", "pim-nav-notes", "pim-nav-more", "pim-nav-settings"
    )

    @Test
    fun navigationHasFourPrimaryItemsWithCorrectTags() {
        for (tag in allTags) {
            composeTestRule.onNodeWithTag(tag).assertIsDisplayed()
        }
    }

    @Test
    fun navigationLabelsAreChinese() {
        for (label in listOf("今日", "笔记", "更多", "设置")) {
            composeTestRule.onNodeWithText(label).assertIsDisplayed()
        }
    }

    @Test
    fun clickingLocationNavShowsLocationPage() {
        composeTestRule.onNodeWithTag("pim-nav-more").performClick()
        for (tag in listOf("location", "tracks", "schedule", "status")) composeTestRule.onNodeWithTag("pim-more-$tag").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("pim-more-location").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("location-status-section").assertIsDisplayed()
    }

    @Test
    fun moreOpensNativeLocationHistoryAndPreservesThePhoneUsageSwitch() {
        composeTestRule.onNodeWithTag("pim-nav-more").performClick()
        composeTestRule.onNodeWithText("历史位置与轨迹").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("location-history").assertIsDisplayed()
        composeTestRule.onNodeWithTag("location-history-start-date").assertIsDisplayed()
        composeTestRule.onNodeWithTag("mobile-history-mode-toggle").performClick()
        composeTestRule.onNodeWithTag("mobile-usage-start-date").assertIsDisplayed()
        composeTestRule.onNodeWithTag("mobile-history-mode-toggle").performClick()
        composeTestRule.onNodeWithTag("location-history-device-filter").assertIsDisplayed()
        pressBack()
        composeTestRule.onNodeWithTag("pim-more-tracks").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun todayCollectionHealthEntryOpensStatusCenterAndBackReturnsToToday() {
        val content = composeTestRule.onNodeWithTag("today-native-business-content")
        fun position() = content.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        content.performScrollToNode(hasText("查看全部日程"))
        val readingPosition = position()
        assertTrue("The fixture must move away from the top before opening Status Center", readingPosition > 0f)
        composeTestRule.onNodeWithText("查看全部日程").assertIsDisplayed()
        composeTestRule.onNodeWithTag("today-local-status").assertIsDisplayed().performClick()

        composeTestRule.onNodeWithText("状态中心").assertIsDisplayed()
        composeTestRule.onNodeWithText("采集健康").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("status-permission-notification")
            .performScrollTo()
            .assertIsDisplayed()

        pressBack()

        composeTestRule.onNodeWithTag("today-local-status").assertIsDisplayed()
        composeTestRule.onNodeWithTag("today-pending-total").assertIsDisplayed()
        composeTestRule.onNodeWithText("查看全部日程").assertIsDisplayed()
        val restoredPosition = position()
        android.util.Log.i("P04Acceptance", "Today list position before=$readingPosition restored=$restoredPosition")
        assertEquals("Today must restore its list position", readingPosition, restoredPosition, 0.0001f)
    }

    @Test
    fun statusOpenedFromMoreReturnsToMore() {
        composeTestRule.onNodeWithTag("pim-nav-more").performClick()
        composeTestRule.onNodeWithTag("pim-more-status").performScrollTo().performClick()
        composeTestRule.onNodeWithText("状态中心").assertIsDisplayed()

        pressBack()

        composeTestRule.onNodeWithText("全局搜索、原生工作台、文件、回收站、日程、定位、轨迹和设备状态")
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("pim-more-status").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun filesPageIsReachableFromMoreAndBackReturnsToMore() {
        composeTestRule.onNodeWithTag("pim-nav-more").performClick()
        composeTestRule.onNodeWithTag("pim-more-files").performScrollTo().performClick()

        composeTestRule.onNodeWithTag("files-screen").assertIsDisplayed()
        composeTestRule.onNodeWithText("文件").assertIsDisplayed()
        composeTestRule.onNodeWithTag("files-open-recycle-bin").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("recycle-bin-screen").assertIsDisplayed()
    }

    @Test
    fun recycleBinIsReachableFromMoreAndBackReturnsToMore() {
        composeTestRule.onNodeWithTag("pim-nav-more").performClick()
        composeTestRule.onNodeWithTag("pim-more-recyclebin").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("recycle-bin-screen").assertIsDisplayed()

        pressBack()

        composeTestRule.onNodeWithText("全局搜索、原生工作台、文件、回收站、日程、定位、轨迹和设备状态")
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("pim-more-files").performScrollTo().assertIsDisplayed()
    }
}

class PimBottomNavigationLayoutTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val allTags = listOf(
        "pim-nav-today", "pim-nav-notes", "pim-nav-more", "pim-nav-settings"
    )

    @Test
    fun navItemsFitWithoutOverlapOnNarrowScreens() {
        var widthDp by mutableStateOf(320)
        var selected = PimDestination.Today
        composeTestRule.setContent {
            PimTheme {
                Box(modifier = Modifier.width(widthDp.dp).testTag("pim-nav-host")) {
                    PimBottomNavigation(
                        selected = selected,
                        onSelected = { selected = it }
                    )
                }
            }
        }

        for (widthDpValue in listOf(320, 360)) {
            widthDp = widthDpValue
            composeTestRule.waitForIdle()

            val hostBounds = composeTestRule.onNodeWithTag("pim-nav-host")
                .getUnclippedBoundsInRoot()

            for (tag in allTags) {
                composeTestRule.onAllNodesWithTag(tag).assertCountEquals(1)
                val nodeBounds = composeTestRule.onNodeWithTag(tag)
                    .getUnclippedBoundsInRoot()
                assertTrue(
                    "$widthDpValue $tag left ${nodeBounds.left.value} >= host left ${hostBounds.left.value}",
                    nodeBounds.left >= hostBounds.left
                )
                assertTrue(
                    "$widthDpValue $tag right ${nodeBounds.right.value} <= host right ${hostBounds.right.value}",
                    nodeBounds.right <= hostBounds.right
                )
            }

            val items = allTags.map { tag ->
                tag to composeTestRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            }.sortedBy { (_, bounds) -> bounds.left }

            for (i in 0 until items.size - 1) {
                val (prevTag, prevBounds) = items[i]
                val (nextTag, nextBounds) = items[i + 1]
                assertTrue(
                    "$widthDpValue $prevTag.right ${prevBounds.right.value} > $nextTag.left ${nextBounds.left.value}",
                    prevBounds.right <= nextBounds.left + 0.5.dp
                )
            }

            composeTestRule.onNodeWithTag("pim-nav-notes").performClick()
            assertTrue(
                "clicking Notes at ${widthDpValue}dp",
                selected == PimDestination.Notes
            )
        }
    }
}
