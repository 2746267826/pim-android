package com.pim.app.status

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.recording.RecordingNotifications
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class StatusPermissionNavigatorTest {
    @Test
    fun batteryIssueNavigatesToRequestIgnoreBatteryOptimizations() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val batteryIssue = StatusIssue(
            code = "battery-optimization-missing",
            severity = StatusSeverity.Warning,
            title = "电池优化未豁免",
            message = "电池优化会影响持续采集。",
            actionLabel = "去授权",
            target = StatusActionTarget.Permissions
        )
        val intent = StatusPermissionNavigator.intentFor(context, batteryIssue)

        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, intent.action)
        assertEquals(Uri.parse("package:${context.packageName}"), intent.data)
    }

    @Test
    fun grantedBatteryOptimizationOpensTheReadOnlySettingsList() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val intent = StatusPermissionNavigator.intentFor(
            context = context,
            issueCode = "battery-optimization-missing",
            access = CollectionPermissionAccess.GRANTED,
        )

        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, intent.action)
    }

    @Test
    fun batteryRequestFailureFallsBackToOptimizationSettings() {
        val context = SecurityRecordingContext(
            ApplicationProvider.getApplicationContext(),
            failuresBeforeSuccess = 1,
        )

        val opened = StatusPermissionNavigator.open(
            context = context,
            issueCode = "battery-optimization-missing",
            access = CollectionPermissionAccess.RESTRICTED,
        )

        assertTrue(opened)
        assertEquals(
            listOf(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            ),
            context.actions,
        )
    }

    @Test
    fun batteryRequestFailureEventuallyFallsBackToAppDetails() {
        val context = SecurityRecordingContext(
            ApplicationProvider.getApplicationContext(),
            failuresBeforeSuccess = 2,
        )

        val opened = StatusPermissionNavigator.open(
            context = context,
            issueCode = "battery-optimization-missing",
            access = CollectionPermissionAccess.MISSING,
        )

        assertTrue(opened)
        assertEquals(
            listOf(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            ),
            context.actions,
        )
    }

    @Test
    fun failedBatteryOptimizationFallbacksReportFalseWithoutCrashing() {
        val context = SecurityRecordingContext(
            ApplicationProvider.getApplicationContext(),
            failuresBeforeSuccess = Int.MAX_VALUE,
        )

        val opened = StatusPermissionNavigator.open(
            context = context,
            issueCode = "battery-optimization-missing",
            access = CollectionPermissionAccess.CHECK_FAILED,
        )

        assertFalse(opened)
        assertEquals(
            listOf(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            ),
            context.actions,
        )
    }

    @Test
    fun foregroundLocationIssueNavigatesToAppDetails() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val issue = StatusIssue.foregroundLocationMissing()
        val intent = StatusPermissionNavigator.intentFor(context, issue)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals(Uri.parse("package:${context.packageName}"), intent.data)
    }

    @Test
    fun backgroundLocationIssueNavigatesToAppDetails() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val issue = StatusIssue.backgroundLocationMissing()
        val intent = StatusPermissionNavigator.intentFor(context, issue)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals(Uri.parse("package:${context.packageName}"), intent.data)
    }

    @Test
    fun activityRecognitionIssueNavigatesToAppDetails() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val issue = StatusIssue.activityRecognitionMissing()
        val intent = StatusPermissionNavigator.intentFor(context, issue)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals(Uri.parse("package:${context.packageName}"), intent.data)
    }

    @Test
    fun unknownIssueFallsBackToAppDetails() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val unknownIssue = StatusIssue(
            code = "unknown-issue-code",
            severity = StatusSeverity.Info,
            title = "未知",
            message = "测试回退",
            actionLabel = "去设置",
            target = StatusActionTarget.Permissions
        )
        val intent = StatusPermissionNavigator.intentFor(context, unknownIssue)

        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals(Uri.parse("package:${context.packageName}"), intent.data)
    }

    @Test
    fun securityRestrictedPermissionIntentFallsBackToAppDetails() {
        val context = SecurityRecordingContext(
            ApplicationProvider.getApplicationContext(),
            failuresBeforeSuccess = 1
        )

        StatusPermissionNavigator.open(context, StatusIssue.usageAccessMissing())

        assertEquals(
            listOf(Settings.ACTION_USAGE_ACCESS_SETTINGS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS),
            context.actions
        )
    }

    @Test
    fun securityRestrictedFallbackDoesNotCrash() {
        val context = SecurityRecordingContext(
            ApplicationProvider.getApplicationContext(),
            failuresBeforeSuccess = Int.MAX_VALUE
        )

        val opened = StatusPermissionNavigator.open(context, StatusIssue.usageAccessMissing())

        assertFalse("all settings destinations failed", opened)
        assertEquals(2, context.actions.size)
    }

    @Test
    fun successfulSettingsLaunchReportsTrue() {
        val context = SecurityRecordingContext(
            ApplicationProvider.getApplicationContext<Application>(),
            failuresBeforeSuccess = 0,
        )

        assertTrue(StatusPermissionNavigator.open(context, "notification-permission-missing"))
        assertEquals(listOf(Settings.ACTION_APP_NOTIFICATION_SETTINGS), context.actions)
    }

    @Test
    fun recordingPermissionRowsOpenTheMatchingApplicationOrNotificationSettings() {
        val context = ApplicationProvider.getApplicationContext<Application>()

        val microphone = StatusPermissionNavigator.intentFor(context, "recording-microphone-missing")
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, microphone.action)
        assertEquals(Uri.parse("package:${context.packageName}"), microphone.data)

        val runtimeNotification = StatusPermissionNavigator.intentFor(context, "recording-notification-permission-missing")
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, runtimeNotification.action)
        assertEquals(context.packageName, runtimeNotification.getStringExtra(Settings.EXTRA_APP_PACKAGE))

        val globalNotification = StatusPermissionNavigator.intentFor(context, "recording-notifications-disabled")
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, globalNotification.action)
        assertEquals(context.packageName, globalNotification.getStringExtra(Settings.EXTRA_APP_PACKAGE))

        val channel = StatusPermissionNavigator.intentFor(context, "recording-channel-disabled")
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, channel.action)
        assertEquals(context.packageName, channel.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertEquals(RecordingNotifications.CHANNEL, channel.getStringExtra(Settings.EXTRA_CHANNEL_ID))
    }

    @Test
    fun everyCollectionPermissionHasAnExecutableSettingsIntent() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val codes = listOf(
            "notification-permission-missing",
            "foreground-location-missing",
            "background-location-missing",
            "usage-access-missing",
            "activity-recognition-missing",
            "battery-optimization-missing",
            "recording-microphone-missing",
            "recording-notification-permission-missing",
            "recording-notifications-disabled",
            "recording-channel-disabled",
        )

        codes.forEach { code ->
            val intent = StatusPermissionNavigator.intentFor(context, code)
            assertTrue("$code must have an action", !intent.action.isNullOrBlank())
        }
    }

    private class SecurityRecordingContext(
        base: Context,
        private val failuresBeforeSuccess: Int
    ) : ContextWrapper(base) {
        val actions = mutableListOf<String?>()

        override fun startActivity(intent: Intent) {
            actions += intent.action
            if (actions.size <= failuresBeforeSuccess) {
                throw SecurityException("settings destination restricted")
            }
        }
    }
}
