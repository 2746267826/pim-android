package com.pim.app.ui.root

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.pim.app.MainActivity
import com.pim.app.ui.theme.PimTheme
import android.content.Context
import dagger.hilt.android.EntryPointAccessors
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

class PimRootScreenNavTest {
    private val composeTestRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain
        .outerRule(object : ExternalResource() {
            override fun before() {
                val context = ApplicationProvider.getApplicationContext<Context>()
                context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .commit()
                val entryPoint = EntryPointAccessors.fromApplication(
                    context,
                    RootSessionTestEntryPoint::class.java
                )
                val tokens = entryPoint.tokenManager()
                tokens.clear()
                entryPoint.serverSettingsStore().setBaseUrl(NAV_SERVER_URL)
                check(tokens.save("nav-access", "nav-refresh", Long.MAX_VALUE, NAV_SERVER_IDENTITY))
            }
        })
        .around(composeTestRule)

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

    private companion object {
        const val NAV_SERVER_URL = "https://nav.example/api/v1/"
        const val NAV_SERVER_IDENTITY = "https://nav.example"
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
