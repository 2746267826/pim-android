package com.pim.app.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.pim.app.update.UpdateCheckOutcome
import com.pim.app.update.UpdateDownloadState
import com.pim.app.update.UpdateTask
import com.pim.app.update.UpdateUiState
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.PimAppTheme
import org.junit.Assert.assertFalse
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
                        onDownload = {},
                        onCancelDownload = {},
                        onInstall = {},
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
                        onDownload = {},
                        onCancelDownload = {},
                        onInstall = {},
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
                        onDownload = {},
                        onCancelDownload = {},
                        onInstall = {},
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
                        onDownload = {},
                        onCancelDownload = {},
                        onInstall = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("检查更新失败：网络不可用").assertIsDisplayed()
        composeRule.onNodeWithText("上次成功核对：已是最新版本（26.11.1200）").assertIsDisplayed()
        composeRule.onNodeWithText("发现新版本", substring = true).assertDoesNotExist()
        composeRule.onNodeWithTag("settings-update-download").assertDoesNotExist()
    }

    @Test
    fun availableReleaseOffersDownloadAndInstallOnlyAfterExplicitAction() {
        var downloaded = false
        var installed = false
        val ready = UpdateUiState(
            outcome = UpdateCheckOutcome.UpdateAvailable,
            currentVersion = "26.11.1200",
            latestVersion = "26.11.1201",
            downloadUrl = "https://github.com/2746267826/pim-android/releases/download/android-v26.11.1201/pim.apk",
            task = UpdateTask(
                targetVersion = "26.11.1201",
                state = UpdateDownloadState.ReadyToInstall,
                sha256 = "abc123",
            ),
        )
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Column {
                    UpdateMaintenanceStatus(
                        state = SettingsUiState(update = ready),
                        onDownload = { downloaded = true },
                        onCancelDownload = {},
                        onInstall = { installed = true },
                    )
                }
            }
        }
        composeRule.onNodeWithText("发现新版本 v26.11.1201").assertIsDisplayed()
        composeRule.onNodeWithTag("settings-update-install").performClick()
        assertTrue(installed)
        assertFalse(downloaded)
    }

    @Test
    fun newReleaseOffersDownloadButNeverInstallsWithoutTheDownload() {
        var downloaded = false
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
                        onDownload = { downloaded = true },
                        onCancelDownload = {},
                        onInstall = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("settings-update-download").assertIsDisplayed().performClick()
        assertTrue(downloaded)
        composeRule.onNodeWithTag("settings-update-install").assertDoesNotExist()
    }

    @Test
    fun installIsBlockedWhileRecording() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Column {
                    UpdateMaintenanceStatus(
                        state = SettingsUiState(
                            recordingInProgress = true,
                            update = UpdateUiState(
                                outcome = UpdateCheckOutcome.UpdateAvailable,
                                currentVersion = "26.11.1200",
                                latestVersion = "26.11.1201",
                                downloadUrl = "https://github.com/2746267826/pim-android/releases/download/v1/pim.apk",
                                task = UpdateTask(
                                    targetVersion = "26.11.1201",
                                    state = UpdateDownloadState.ReadyToInstall,
                                    sha256 = "abc123",
                                ),
                            ),
                        ),
                        onDownload = {},
                        onCancelDownload = {},
                        onInstall = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("settings-update-install").assertIsNotEnabled()
        composeRule.onNodeWithText("录音结束后可安装").assertIsDisplayed()
    }

    @Test
    fun aCheckedOlderDownloadRemainsInstallableWhenANewerReleaseAppears() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Column {
                    UpdateMaintenanceStatus(
                        state = SettingsUiState(
                            update = UpdateUiState(
                                outcome = UpdateCheckOutcome.UpdateAvailable,
                                currentVersion = "26.11.1200",
                                latestVersion = "26.11.1202",
                                downloadUrl = "https://github.com/2746267826/pim-android/releases/download/v1202/pim.apk",
                                task = UpdateTask(
                                    targetVersion = "26.11.1201",
                                    sourceUrl = "https://github.com/2746267826/pim-android/releases/download/v1201/pim.apk",
                                    serverIdentity = "https://pim.example.test",
                                    state = UpdateDownloadState.ReadyToInstall,
                                    sha256 = "abc123",
                                ),
                            ),
                        ),
                        onDownload = {},
                        onCancelDownload = {},
                        onInstall = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("当前安装包仍固定为 v26.11.1201；服务器已提供 v26.11.1202。")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("settings-update-install").assertIsDisplayed()
        composeRule.onNodeWithText("下载 v26.11.1202").assertIsDisplayed()
    }
}
