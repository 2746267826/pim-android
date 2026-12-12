package com.pim.app.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.PimAppTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * WO-L12-DEVICE-UPDATE 正式页面入口验收：设置页「应用维护」进入维护页，
 * 手动检查的终态在正式页面上互斥可见。
 *
 * 纯 UI 呈现用例（假状态拼装），不经网络、不经产品默认服务器；真实 HTTP 响应
 * 断言见单元测试侧同版本隔离服务用例（MockWebServer + 锁定接口）。
 * 本类不是 @RequiresDevice：不依赖麦克风/相机/IME，stable 通道必须全绿。
 */
class AppMaintenanceScreenTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun maintenanceEntryShowsCurrentVersionAndCheckButton() {
        var backClicked = false
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.FollowSystem) {
                AppMaintenanceContent(
                    state = UpdateUiState(),
                    appVersion = "2026.12.1200",
                    onCheckUpdate = {},
                    onBack = { backClicked = true },
                )
            }
        }
        composeRule.onNodeWithTag("maintenance-root").assertIsDisplayed()
        composeRule.onNodeWithText("应用维护").assertIsDisplayed()
        composeRule.onNodeWithTag("maintenance-current-version").assertIsDisplayed()
        composeRule.onNodeWithText("当前版本：2026.12.1200").assertIsDisplayed()
        composeRule.onNodeWithTag("maintenance-check-update").assertIsDisplayed()
        composeRule.onNodeWithTag("maintenance-back").performClick()
        assertEquals(true, backClicked)
    }

    @Test
    fun checkingDisablesButtonAndKeepsTrustedResultVisible() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.FollowSystem) {
                AppMaintenanceContent(
                    state = UpdateUiState(
                        status = UpdateStatus.Checking,
                        checking = true,
                        latestVersion = "2026.12.1201",
                        updateUrl = "https://example.invalid/pim.apk",
                        lastTrustedCheckedAt = "2026-12-12T00:00:00Z",
                        hasUpdate = true,
                    ),
                    appVersion = "2026.12.1200",
                    onCheckUpdate = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithTag("maintenance-check-update").assertIsNotEnabled()
        composeRule.onNodeWithTag("maintenance-checking").assertIsDisplayed()
        composeRule.onNodeWithText("最新版本：2026.12.1201").assertIsDisplayed()
        composeRule.onNodeWithText("上次可信检查时间：2026-12-12T00:00:00Z").assertIsDisplayed()
    }

    @Test
    fun upToDateIsShownAsLatestVersion() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.FollowSystem) {
                AppMaintenanceContent(
                    state = UpdateUiState(
                        status = UpdateStatus.UpToDate,
                        latestVersion = "2026.12.1200",
                        lastTrustedCheckedAt = "2026-12-12T00:00:00Z",
                    ),
                    appVersion = "2026.12.1200",
                    onCheckUpdate = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithTag("maintenance-status-up-to-date").assertIsDisplayed()
        composeRule.onNodeWithText("已是最新版本").assertIsDisplayed()
    }

    @Test
    fun noApplicableReleaseShowsRetryHintInsteadOfUpToDate() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.FollowSystem) {
                AppMaintenanceContent(
                    state = UpdateUiState(
                        status = UpdateStatus.NoApplicableRelease,
                        lastTrustedCheckedAt = "2026-12-12T00:00:00Z",
                    ),
                    appVersion = "2026.12.1200",
                    onCheckUpdate = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithTag("maintenance-status-no-applicable").assertIsDisplayed()
        composeRule.onNodeWithText("暂未获取到适用版本，请稍后重试。").assertIsDisplayed()
    }

    @Test
    fun failureKeepsTrustedResultAndShowsReason() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.FollowSystem) {
                AppMaintenanceContent(
                    state = UpdateUiState(
                        status = UpdateStatus.Failed,
                        latestVersion = "2026.12.1201",
                        updateUrl = "https://example.invalid/pim.apk",
                        lastTrustedCheckedAt = "2026-12-12T00:00:00Z",
                        error = "网络不可用",
                        hasUpdate = true,
                    ),
                    appVersion = "2026.12.1200",
                    onCheckUpdate = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithTag("maintenance-status-failed").assertIsDisplayed()
        composeRule.onNodeWithText("本次检查失败：网络不可用", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("maintenance-latest-version").assertIsDisplayed()
    }
}
