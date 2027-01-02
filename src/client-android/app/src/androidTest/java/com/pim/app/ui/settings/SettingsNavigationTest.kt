package com.pim.app.ui.settings

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.pim.app.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** L08 acceptance for the native settings list, detail titles and return-to-list path. */
class SettingsNavigationTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun recycleBinIsReachableFromSettingsAndReturnsToSettings() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("settings-entry-recycle-bin").performScrollTo().performClick()
        compose.onNodeWithTag("recycle-bin-screen").assertIsDisplayed()
        compose.onNodeWithTag("recycle-bin-back").performClick()
        compose.onNodeWithTag("settings-root").assertIsDisplayed()
    }

    @Test
    fun formalMainActivitySettingsEntryUsesNativeSurfaceWithoutWebView() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("settings-root").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(
                "L08 原生设置入口不应承载 WebView",
                findWebView(compose.activity.window.decorView) == null,
            )
        }
    }

    @Test
    fun everySettingsEntryOpensItsOwnDetailAndReturnsToTheList() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("settings-root").assertIsDisplayed()
        compose.onNodeWithTag("settings-api-address-field").assertDoesNotExist()
        compose.onNodeWithTag("settings-keepalive").assertDoesNotExist()
        compose.onNodeWithTag("settings-event-mute").assertDoesNotExist()
        compose.onNodeWithTag("settings-policy-history").assertDoesNotExist()
        compose.onNodeWithText("用户名").assertDoesNotExist()

        val entries = listOf(
            Entry(
                title = "运行状态",
                rowTag = "settings-entry-runtime-status",
                detailTag = "settings-detail-runtime-status",
                backTag = "settings-runtime-back",
                contentTag = "status-sync-phase",
            ),
            Entry(
                title = "位置采集",
                rowTag = "settings-entry-location-collection",
                detailTag = "settings-detail-location-collection",
                contentText = "持续采集",
            ),
            Entry(
                title = "同步与网络",
                rowTag = "settings-entry-sync-network",
                detailTag = "settings-detail-sync-network",
                contentTag = "settings-collection-sync",
            ),
            Entry(
                title = "后台运行",
                rowTag = "settings-entry-background-running",
                detailTag = "settings-detail-background-running",
                contentTag = "settings-keepalive",
            ),
            Entry(
                title = "日程静音",
                rowTag = "settings-entry-event-mute",
                detailTag = "settings-detail-event-mute",
                contentTag = "settings-event-mute",
            ),
            Entry(
                title = "通知",
                rowTag = "settings-entry-notifications",
                detailTag = "settings-detail-notifications",
            ),
            Entry(
                title = "权限",
                rowTag = "settings-entry-permissions",
                detailTag = "settings-detail-permissions",
            ),
            Entry(
                title = "日志与诊断",
                rowTag = "settings-entry-logs-diagnostics",
                detailTag = "settings-detail-logs-diagnostics",
                contentTag = "settings-policy-history",
            ),
            Entry(
                title = "账号与服务器",
                rowTag = "settings-entry-account-server",
                detailTag = "settings-detail-account-server",
                contentTag = "settings-api-address-field",
                contentText = "账号",
            ),
            Entry(
                title = "AI 与 ASR",
                rowTag = "settings-entry-ai-asr",
                detailTag = "settings-detail-ai-asr",
                contentText = "普通用户的结束后自动处理偏好和 ASR 路由尚无 Android API 契约",
            ),
            Entry(
                title = "数据来源",
                rowTag = "settings-entry-data-sources",
                detailTag = "settings-detail-data-sources",
                contentTag = "data-sources-platforms",
            ),
            Entry(
                title = "本机模型与处理",
                rowTag = "settings-entry-local-models",
                detailTag = "settings-detail-local-models",
                contentTag = "settings-local-processing-unavailable",
            ),
            Entry(
                title = "外观",
                rowTag = "settings-appearance",
                detailTag = "appearance-root",
                backTag = "appearance-back",
                contentTag = "appearance-system",
            ),
            Entry(
                title = "存储与缓存",
                rowTag = "settings-entry-storage-cache",
                detailTag = "settings-detail-storage-cache",
                backTag = "storage-cache-back",
                contentTag = "storage-auto-cleanup",
            ),
            Entry(
                title = "回收站",
                rowTag = "settings-entry-recycle-bin",
                detailTag = "recycle-bin-screen",
                backTag = "recycle-bin-back",
                contentText = "回收站",
                titleTag = null,
            ),
            Entry(
                title = "应用维护",
                rowTag = "settings-app-maintenance",
                detailTag = "maintenance-root",
                backTag = "maintenance-back",
                contentTag = "maintenance-check-update",
            ),
            Entry(
                title = "存储与缓存",
                rowTag = "settings-entry-storage-cache",
                detailTag = "settings-detail-storage-cache",
                backTag = "storage-cache-back",
                contentTag = "storage-auto-cleanup",
                contentText = "只有服务器返回 Uploaded 或 Conflict 后才会删除本机材料",
            ),
        )

        entries.forEach { entry ->
            compose.onNodeWithTag(entry.rowTag).performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithTag(entry.detailTag).assertIsDisplayed()
            entry.titleTag?.let { compose.onNodeWithTag(it).assertTextEquals(entry.title) }
            entry.contentTag?.let { compose.onNodeWithTag(it).assertExists() }
            entry.contentText?.let { text ->
                assertTrue(
                    "详情应显示“$text”",
                    compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty(),
                )
            }
            if (entry.title == "AI 与 ASR") {
                compose.onAllNodesWithText("API Key", substring = true).assertCountEquals(0)
                compose.onAllNodesWithText("API 密钥", substring = true).assertCountEquals(0)
                compose.onAllNodesWithText("Provider", substring = true).assertCountEquals(0)
                compose.onAllNodesWithText("密钥", substring = true).assertCountEquals(0)
                compose.onAllNodesWithText("调用统计", substring = true).assertCountEquals(0)
            }
            if (entry.title == "应用维护") {
                compose.onNodeWithTag("maintenance-reset-defaults").performScrollTo().performClick()
                compose.onNodeWithText("确定恢复采集、网络和日志的默认设置吗？服务器地址和登录状态将保留。")
                    .assertIsDisplayed()
                compose.onNodeWithText("取消").performClick()
                compose.onNodeWithTag("maintenance-back").performScrollTo()
            }
            val backTag = entry.backTag ?: "settings-detail-back"
            compose.onNodeWithTag(backTag).assertIsDisplayed().performClick()
            compose.onNodeWithTag("settings-root").assertIsDisplayed()
        }
    }

    @Test
    fun dataSourcesNavigatesPlatformDetailBackToPlatformsAndSettings() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("settings-entry-data-sources").performScrollTo().performClick()
        compose.onNodeWithTag("data-sources-platform-microsoft").performScrollTo().performClick()
        compose.onNodeWithTag("data-sources-platform-detail").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("data-sources-platform-google").assertIsDisplayed()
        compose.onNodeWithTag("data-sources-platform-google").performScrollTo().performClick()
        compose.onNodeWithTag("data-sources-platform-back").performClick()
        compose.onNodeWithTag("data-sources-platforms").assertIsDisplayed()
        compose.onNodeWithTag("settings-detail-back").performScrollTo().performClick()
        compose.onNodeWithTag("settings-root").assertIsDisplayed()
    }

    @Test
    fun syncDetailSeparatesCollectionNetworkPreferenceFromNotesFilesAndRecordings() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("settings-entry-sync-network").performScrollTo().performClick()

        compose.onNodeWithTag("settings-collection-sync").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("settings-collection-unmetered-only").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("settings-note-file-sync").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("settings-recording-sync").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("此处只设置位置和使用情况采集的网络限制，不显示或控制笔记、文件同步状态。")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("笔记完整材料默认保存在本机；持续上传需在笔记处理页单独开启授权。")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("录音材料默认保存在本机。开启笔记页持续授权后，结束记录时会按固定目标自动上传；也可在笔记页单次确认上传。")
            .performScrollTo()
            .assertIsDisplayed()
    }

    private data class Entry(
        val title: String,
        val rowTag: String,
        val detailTag: String,
        val backTag: String? = null,
        val contentTag: String? = null,
        val contentText: String? = null,
        val titleTag: String? = "settings-detail-title",
    )

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view !is ViewGroup) return null

        for (index in 0 until view.childCount) {
            val childWebView = findWebView(view.getChildAt(index))
            if (childWebView != null) return childWebView
        }
        return null
    }
}
