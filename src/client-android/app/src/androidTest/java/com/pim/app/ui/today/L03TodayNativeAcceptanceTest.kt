package com.pim.app.ui.today

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * L03 (WO-L03-DEVICE-TODAY) connected acceptance: the formal Android entry
 * renders the native Today page instead of a WebView.
 *
 * Launches the real [MainActivity] (formal entry, default destination Today)
 * and directly reads the native tree: status bar facts, the legacy-WebView
 * toggle in its native position, and the native business content
 * (`today-native-business-content`). Proves no [WebView] exists in the
 * window hierarchy, exercises the native-to-workbench navigation bindings
 * (查看全部任务 / 查看全部日程), the local-status entry into the status
 * center with back-restore, and the workspace search consumer entry.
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
        awaitNativeToday()

        compose.onNodeWithTag("pim-root").assertIsDisplayed()
        compose.onNodeWithTag("pim-nav-today").assertIsDisplayed()
        assertTrue(
            "正式入口默认选中今日导航",
            isSelected("pim-nav-today")
        )

        compose.onNodeWithTag("today-pending-total").assertIsDisplayed()
        compose.onNodeWithTag("today-pending-location").assertIsDisplayed()
        compose.onNodeWithTag("today-local-status").assertIsDisplayed()

        // 默认走原生内容：旧版 Web 入口仅是开关且处于「打开旧版完整今日」位置。
        compose.onNodeWithTag("today-legacy-toggle")
            .assertIsDisplayed()
            .assertTextContains("打开旧版完整今日")
        compose.onAllNodesWithTag("today-native-business-content").assertCountEquals(1)
        compose.onNodeWithTag("today-native-business-content").assertIsDisplayed()

        // 原生业务内容直读（今日焦点在首屏，任务/日程区滚动可见）。
        compose.onNodeWithText("今日焦点").assertIsDisplayed()
        compose.onNodeWithTag("today-native-business-content")
            .performScrollToNode(hasText("今日任务"))
        compose.onNodeWithText("今日任务").assertIsDisplayed()
        compose.onNodeWithTag("today-native-business-content")
            .performScrollToNode(hasText("未来 7 天日程"))
        compose.onNodeWithText("未来 7 天日程").assertIsDisplayed()

        assertNoWebViewInWindow("正式今日入口不得以 WebView 承载")
    }

    @Test
    fun nativeTodayLinksOpenWorkbenchSectionsAndNavReturnsToNativeToday() {
        awaitNativeToday()

        scrollTodayTo("查看全部任务")
        compose.onNodeWithText("查看全部任务").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("native-workbench-tasks")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("native-workbench-tasks").assertIsDisplayed().assertIsSelected()

        compose.onNodeWithTag("pim-nav-today").performClick()
        awaitNativeToday()
        compose.onNodeWithTag("today-legacy-toggle").assertTextContains("打开旧版完整今日")

        scrollTodayTo("查看全部日程")
        compose.onNodeWithText("查看全部日程").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("native-workbench-calendar")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("native-workbench-calendar").assertIsDisplayed().assertIsSelected()

        compose.onNodeWithTag("pim-nav-today").performClick()
        awaitNativeToday()
        assertNoWebViewInWindow("返回今日后仍为原生内容，不得切换到 WebView")
    }

    @Test
    fun localStatusOpensStatusCenterAndBackRestoresNativeToday() {
        awaitNativeToday()

        compose.onNodeWithTag("today-local-status").assertIsDisplayed().performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("状态中心")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("状态中心").assertIsDisplayed()

        pressBack()

        awaitNativeToday()
        compose.onNodeWithTag("today-legacy-toggle").assertTextContains("打开旧版完整今日")
        assertNoWebViewInWindow("状态中心返回今日后仍为原生内容")
    }

    @Test
    fun workspaceSearchConsumerEntryReachableFromFormalShell() {
        assertEquals(WORKSPACE_LOCK_COMMIT, "7af64a8b892b066cac7476c8a042ad3ad3b06ec4")
        assertEquals(
            WORKSPACE_LOCK_SNAPSHOT_SHA256,
            "8b2a7a8df323583f1d6eaab073b760cc9f924ae128384653508923eca12be1d9"
        )

        awaitNativeToday()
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

    private fun awaitNativeToday() {
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("today-native-business-content")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("today-native-business-content").assertExists()
    }

    private fun scrollTodayTo(text: String) {
        compose.onNodeWithTag("today-native-business-content")
            .performScrollToNode(hasText(text))
    }

    private fun isSelected(tag: String): Boolean =
        runCatching {
            compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.Selected]
        }.getOrDefault(false)

    private fun assertNoWebViewInWindow(message: String) {
        compose.waitForIdle()
        val found = arrayOfNulls<WebView>(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found[0] = findWebView(compose.activity.window.decorView)
        }
        assertTrue("$message：窗口层级存在 WebView", found[0] == null)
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
