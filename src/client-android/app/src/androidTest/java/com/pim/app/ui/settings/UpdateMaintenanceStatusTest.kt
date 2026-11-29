package com.pim.app.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.pim.app.update.UpdateCheckOutcome
import com.pim.app.update.UpdateUiState
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.PimAppTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class UpdateMaintenanceStatusTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun latestAndNoReleaseStatesAreDistinct() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Column {
                    UpdateMaintenanceStatus(
                        state = SettingsUiState(
                            update = UpdateUiState(
                                outcome = UpdateCheckOutcome.UpToDate,
                                currentVersion = "26.11.1200",
                                latestVersion = "26.11.1200",
                            )
                        ),
                        onOpenReleasePage = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("已是最新版本（26.11.1200）").assertIsDisplayed()
        composeRule.onNodeWithText("发现新版本", substring = true).assertDoesNotExist()
    }

    @Test
    fun noApplicableReleaseDoesNotClaimTheAppIsUpToDate() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Column {
                    UpdateMaintenanceStatus(
                        state = SettingsUiState(
                            update = UpdateUiState(
                                outcome = UpdateCheckOutcome.NoApplicableRelease,
                                currentVersion = "26.11.1200",
                                error = "暂未获取到适用版本",
                            )
                        ),
                        onOpenReleasePage = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("暂未获取到适用版本").assertIsDisplayed()
        composeRule.onNodeWithText("已是最新版本", substring = true).assertDoesNotExist()
    }

    @Test
    fun failedCheckKeepsTheLastTrustedResultVisible() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Column {
                    UpdateMaintenanceStatus(
                        state = SettingsUiState(
                            update = UpdateUiState(
                                outcome = UpdateCheckOutcome.Failed,
                                currentVersion = "26.11.1200",
                                latestVersion = "26.11.1201",
                                downloadUrl = "https://github.com/2746267826/pim-android/releases/download/android-v26.11.1201/pim.apk",
                                lastTrustedOutcome = UpdateCheckOutcome.UpdateAvailable,
                                lastTrustedLatestVersion = "26.11.1201",
                                error = "网络不可用",
                            )
                        ),
                        onOpenReleasePage = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("检查更新失败：网络不可用").assertIsDisplayed()
        composeRule.onNodeWithText("仍保留上次可信结果：26.11.1201").assertIsDisplayed()
        composeRule.onNodeWithText("发现新版本 v26.11.1201").assertIsDisplayed()
    }

    @Test
    fun failedCheckWithTrustedUpToDateDoesNotShowARelease() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Column {
                    UpdateMaintenanceStatus(
                        state = SettingsUiState(
                            update = UpdateUiState(
                                outcome = UpdateCheckOutcome.Failed,
                                currentVersion = "26.11.1200",
                                latestVersion = "26.11.1200",
                                lastTrustedOutcome = UpdateCheckOutcome.UpToDate,
                                lastTrustedLatestVersion = "26.11.1200",
                                error = "网络不可用",
                            )
                        ),
                        onOpenReleasePage = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("检查更新失败：网络不可用").assertIsDisplayed()
        composeRule.onNodeWithText("上次成功核对：已是最新版本（26.11.1200）").assertIsDisplayed()
        composeRule.onNodeWithText("发现新版本", substring = true).assertDoesNotExist()
        composeRule.onNodeWithTag("settings-update-open").assertDoesNotExist()
    }

    @Test
    fun availableReleaseOffersTheRealReleasePageOnlyThroughAnExplicitAction() {
        var opened = false
        val available = UpdateUiState(
            outcome = UpdateCheckOutcome.UpdateAvailable,
            currentVersion = "26.11.1200",
            latestVersion = "26.11.1201",
            downloadUrl = "https://github.com/2746267826/pim-android/releases/download/android-v26.11.1201/pim.apk",
        )
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Column {
                    UpdateMaintenanceStatus(
                        state = SettingsUiState(update = available),
                        onOpenReleasePage = { opened = true },
                    )
                }
            }
        }
        composeRule.onNodeWithText("发现新版本 v26.11.1201").assertIsDisplayed()
        composeRule.onNodeWithTag("settings-update-open").assertIsDisplayed().performClick()
        assertTrue(opened)
        composeRule.onNodeWithTag("settings-update-install").assertDoesNotExist()
    }
}
