package com.pim.app.ui.permissions

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.recording.RecordingPermissions
import com.pim.app.status.PermissionStatusSnapshot
import com.pim.app.ui.theme.PimTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PermissionCenterScreenTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun notificationStatusRefreshesAfterReturningFromSettings() {
        var snapshot = allGranted(notificationGranted = false)
        val provider = { snapshot }

        composeTestRule.setContent {
            PimTheme { PermissionCenterScreen(snapshotProvider = provider) }
        }

        composeTestRule.onNodeWithTag(
            "permission-center-status-notification-permission-missing",
            useUnmergedTree = true,
        )
            .assertTextContains("未授权")

        snapshot = allGranted(notificationGranted = true)
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag(
            "permission-center-status-notification-permission-missing",
            useUnmergedTree = true,
        )
            .assertTextContains("已授权")
    }

    @Test
    fun recordingPermissionCenterListsEachIndependentHardGate() {
        composeTestRule.setContent {
            PimTheme {
                PermissionCenterScreen(
                    snapshotProvider = {
                        allGranted(notificationGranted = true).copy(
                            recordingPermissions = RecordingPermissions(
                                microphoneGranted = false,
                                notificationPermissionGranted = false,
                                notificationsEnabled = false,
                                channelEnabled = false,
                            )
                        )
                    }
                )
            }
        }

        composeTestRule.onNodeWithTag("permission-center-section-录音权限", useUnmergedTree = true).assertTextContains("录音权限")
        listOf(
            "recording-microphone-missing",
            "recording-notification-permission-missing",
            "recording-notifications-disabled",
            "recording-channel-disabled",
        ).forEach { code ->
            composeTestRule.onNodeWithTag("permission-center-status-$code", useUnmergedTree = true)
                .assertTextContains("未授权")
        }
        composeTestRule.onNodeWithText("麦克风权限", substring = true, useUnmergedTree = true).assertExists()
        composeTestRule.onNodeWithText("通知运行时权限", substring = true, useUnmergedTree = true).assertExists()
        composeTestRule.onNodeWithText("应用通知总开关", substring = true, useUnmergedTree = true).assertExists()
        composeTestRule.onNodeWithText("录音状态通知渠道", substring = true, useUnmergedTree = true).assertExists()
    }

    private fun allGranted(notificationGranted: Boolean) = PermissionStatusSnapshot(
        notificationGranted = notificationGranted,
        preciseLocationGranted = true,
        backgroundLocationGranted = true,
        usageAccessGranted = true,
        activityRecognitionGranted = true,
        batteryOptimizationGranted = true,
        doNotDisturbAccessGranted = true,
    )
}
