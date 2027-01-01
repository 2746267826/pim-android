package com.pim.app.ui.settings

import androidx.compose.ui.test.assertIsDisplayed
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
                contentText = "自动同步仅限非流量网络",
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
            ),
            Entry(
                title = "AI 与 ASR",
                rowTag = "settings-entry-ai-asr",
                detailTag = "settings-detail-ai-asr",
                contentText = "尚未接入服务器共享模型",
            ),
            Entry(
                title = "数据来源",
                rowTag = "settings-entry-data-sources",
                detailTag = "settings-detail-data-sources",
                contentText = "去 Web 完成授权",
            ),
            Entry(
                title = "本机模型与处理",
                rowTag = "settings-entry-local-models",
                detailTag = "settings-detail-local-models",
                contentText = "尚未接入本机模型",
            ),
            Entry(
                title = "外观",
                rowTag = "settings-appearance",
                detailTag = "appearance-root",
                backTag = "appearance-back",
                contentTag = "appearance-system",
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
            compose.onNodeWithTag("settings-detail-title").assertTextEquals(entry.title)
            entry.contentTag?.let { compose.onNodeWithTag(it).assertExists() }
            entry.contentText?.let { text ->
                assertTrue(
                    "详情应显示“$text”",
                    compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty(),
                )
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

    private data class Entry(
        val title: String,
        val rowTag: String,
        val detailTag: String,
        val backTag: String? = null,
        val contentTag: String? = null,
        val contentText: String? = null,
    )
}
