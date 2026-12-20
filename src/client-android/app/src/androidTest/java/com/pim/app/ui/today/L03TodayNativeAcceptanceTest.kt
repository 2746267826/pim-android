package com.pim.app.ui.today

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.espresso.Espresso.pressBack
import com.pim.app.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/**
 * L03 (WO-L03-DEVICE-TODAY) connected acceptance: the formal Android entry
 * renders the native Today page instead of a WebView.
 *
 * Launches the real [MainActivity] (formal entry, default destination Today)
 * and checks the native content, navigation selection and absence of the
 * legacy entry and [WebView] on launch, return from the workbench or status
 * center, and rotation. Also exercises the workspace search consumer entry.
 *
 * Workspace consumption lock pinned by this acceptance surface:
 * contract/locks/workspace.json @ [WORKSPACE_LOCK_COMMIT]
 * (snapshotSha256 [WORKSPACE_LOCK_SNAPSHOT_SHA256], GET /api/v1/search
 * consumed by GlobalSearch). Bumping that lock requires updating the pins.
 *
 * NOT-VERIFIED（真机未测）: real isolated same-version server readback,
 * real-device cold start, and OEM differences — no evidence in CI.
 */
class L03TodayNativeAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun formalEntryDirectlyShowsNativeTodayWithoutWebView() {
        assertNativeToday()

        compose.onNodeWithTag("today-pending-total").assertIsDisplayed()
        compose.onNodeWithTag("today-pending-location").assertIsDisplayed()

        // 原生业务内容直读（今日焦点在首屏，任务/日程区滚动可见）。
        compose.onNodeWithText("今日焦点").assertIsDisplayed()
        scrollTodayTo("今日任务")
        compose.onNodeWithText("今日任务").assertIsDisplayed()
        scrollTodayTo("未来 7 天日程")
        compose.onNodeWithText("未来 7 天日程").assertIsDisplayed()
    }

    @Test
    fun nativeTodayLinksOpenWorkbenchSectionsAndNavReturnsToNativeToday() {
        assertNativeToday()

        scrollTodayTo("查看全部任务")
        compose.onNodeWithText("查看全部任务").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("native-workbench-tasks")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("native-workbench-tasks").assertIsDisplayed().assertIsSelected()

        compose.onNodeWithTag("pim-nav-today").performClick()
        assertNativeToday()

        scrollTodayTo("查看全部日程")
        compose.onNodeWithText("查看全部日程").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("native-workbench-calendar")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("native-workbench-calendar").assertIsDisplayed().assertIsSelected()

        compose.onNodeWithTag("pim-nav-today").performClick()
        assertNativeToday()
    }

    @Test
    fun localStatusOpensStatusCenterAndBackRestoresNativeToday() {
        assertNativeToday()
        scrollTodayTo("查看全部日程")
        compose.onNodeWithText("查看全部日程").assertIsDisplayed()

        compose.onNodeWithTag("today-local-status").assertIsDisplayed().performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("状态中心")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("状态中心").assertIsDisplayed()

        pressBack()

        assertNativeToday()
        compose.onNodeWithText("查看全部日程").assertIsDisplayed()
    }

    @Test
    fun rotatingMainActivityKeepsTodayNativeAndScrollable() {
        assertNativeToday()
        val before = compose.activity
        val originalRequest = before.requestedOrientation
        val wasLandscape = before.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val (request, expected) = if (wasLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to Configuration.ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to Configuration.ORIENTATION_LANDSCAPE
        }

        try {
            compose.activityRule.scenario.onActivity { it.requestedOrientation = request }
            compose.waitUntil(20_000) {
                runCatching {
                    val current = compose.activity
                    current !== before && current.resources.configuration.orientation == expected
                }.getOrDefault(false)
            }
            assertNativeToday()
            scrollTodayTo("今日任务")
            compose.onNodeWithText("今日任务").assertIsDisplayed()
        } finally {
            compose.activityRule.scenario.onActivity { it.requestedOrientation = originalRequest }
        }
    }

    @Test
    fun workspaceSearchConsumerEntryReachableFromFormalShell() {
        assertEquals(WORKSPACE_LOCK_COMMIT, "7af64a8b892b066cac7476c8a042ad3ad3b06ec4")
        assertEquals(
            WORKSPACE_LOCK_SNAPSHOT_SHA256,
            "8b2a7a8df323583f1d6eaab073b760cc9f924ae128384653508923eca12be1d9"
        )

        assertNativeToday()
        compose.onNodeWithTag("pim-nav-more").performClick()
        compose.onNodeWithTag("pim-more-search").performScrollTo().performClick()

        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("global-search-screen")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("global-search-screen").assertIsDisplayed()
        compose.onNodeWithTag("global-search-query").assertIsDisplayed()
        compose.onNodeWithTag("global-search-submit").assertIsDisplayed()
    }

    private fun assertNativeToday() {
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("today-native-business-content")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("pim-root").assertIsDisplayed()
        compose.onNodeWithTag("pim-nav-today").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithTag("today-local-status").assertIsDisplayed()
        compose.onNodeWithTag("today-native-business-content").assertIsDisplayed()
        compose.onNodeWithTag("today-legacy-toggle", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("打开旧版完整今日", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("返回原生今日", useUnmergedTree = true).assertDoesNotExist()
        compose.activityRule.scenario.onActivity {
            assertNull("正式今日窗口中不应有 WebView", findWebView(it.window.decorView))
        }
    }

    private fun scrollTodayTo(text: String) {
        compose.onNodeWithTag("today-native-business-content")
            .performScrollToNode(hasText(text))
    }

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findWebView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    companion object {
        /** contract/locks/workspace.json 的不可变 API commit 与快照摘要（消费锁）。 */
        const val WORKSPACE_LOCK_COMMIT = "7af64a8b892b066cac7476c8a042ad3ad3b06ec4"
        const val WORKSPACE_LOCK_SNAPSHOT_SHA256 =
            "8b2a7a8df323583f1d6eaab073b760cc9f924ae128384653508923eca12be1d9"
    }
}
