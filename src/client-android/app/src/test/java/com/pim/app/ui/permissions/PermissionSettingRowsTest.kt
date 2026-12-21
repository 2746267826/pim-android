package com.pim.app.ui.permissions

import com.pim.app.status.PermissionStatusSnapshot
import com.pim.app.recording.RecordingPermissions
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionSettingRowsTest {
    @Test
    fun recordingPermissionsAreListedAsSeparateHardGatesWithStableOrder() {
        val snapshot = allGrantedSnapshot().copy(
            recordingPermissions = RecordingPermissions(
                microphoneGranted = false,
                notificationPermissionGranted = false,
                notificationsEnabled = false,
                channelEnabled = false,
            )
        )

        val rows = permissionSettingRows(snapshot)
        val recordingRows = rows.drop(7)

        assertEquals(4, recordingRows.size)
        assertEquals(
            listOf(
                "recording-microphone-missing",
                "recording-notification-permission-missing",
                "recording-notifications-disabled",
                "recording-channel-disabled",
            ),
            recordingRows.map { it.issueCode },
        )
        assertEquals(listOf("麦克风权限", "通知运行时权限", "应用通知总开关", "录音状态通知渠道"), recordingRows.map { it.title })
        assertTrue(recordingRows.all { it.isHardBlock && it.requirementLabel == "录音必需" })
        assertTrue(recordingRows.all { it.sectionTitle == "录音权限" && !it.granted })
    }

    @Test
    fun preAndroid13RecordingRowsDoNotPretendThereIsARuntimeNotificationPermission() {
        val rows = recordingPermissionRows(
            RecordingPermissions(notificationPermissionRequired = false, notificationPermissionGranted = true)
        )

        assertEquals(3, rows.size)
        assertTrue(rows.none { it.issueCode == "recording-notification-permission-missing" })
        assertNotNull(rows.single { it.issueCode == "recording-channel-disabled" })
    }

    @Test
    fun permissionSettingRowsHasExactlySevenItems() {
        val snapshot = PermissionStatusSnapshot(
            notificationGranted = true,
            preciseLocationGranted = false,
            backgroundLocationGranted = false,
            usageAccessGranted = true,
            activityRecognitionGranted = false,
            batteryOptimizationGranted = false
        )
        val rows = permissionSettingRows(snapshot)

        assertEquals(7, rows.size)
    }

    @Test
    fun permissionSettingRowsHaveStableOrderAndIssueCodes() {
        val snapshot = PermissionStatusSnapshot(
            notificationGranted = false,
            preciseLocationGranted = false,
            backgroundLocationGranted = false,
            usageAccessGranted = false,
            activityRecognitionGranted = false,
            batteryOptimizationGranted = false
        )
        val rows = permissionSettingRows(snapshot)

        assertEquals("notification-permission-missing", rows[0].issueCode)
        assertEquals("foreground-location-missing", rows[1].issueCode)
        assertEquals("background-location-missing", rows[2].issueCode)
        assertEquals("usage-access-missing", rows[3].issueCode)
        assertEquals("activity-recognition-missing", rows[4].issueCode)
        // 工单 04：日程静音的勿扰访问权限插在「推荐项」里，排在电池优化之前
        assertEquals("dnd-access-missing", rows[5].issueCode)
        assertEquals("battery-optimization-missing", rows[6].issueCode)
    }

    @Test
    fun hardBlockPermissionsAreNotificationPreciseAndBackgroundOnly() {
        val snapshot = PermissionStatusSnapshot(
            notificationGranted = false,
            preciseLocationGranted = false,
            backgroundLocationGranted = false,
            usageAccessGranted = false,
            activityRecognitionGranted = false,
            batteryOptimizationGranted = false
        )
        val rows = permissionSettingRows(snapshot)

        assertTrue("通知 must be hard block", rows[0].isHardBlock)
        assertTrue("精确定位 must be hard block", rows[1].isHardBlock)
        assertTrue("后台定位 must be hard block", rows[2].isHardBlock)
        assertFalse("使用情况 must be recommendation", rows[3].isHardBlock)
        assertFalse("活动识别 must be recommendation", rows[4].isHardBlock)
        assertFalse("勿扰访问 must be recommendation（不授权只影响日程静音，不阻塞采集）", rows[5].isHardBlock)
        assertFalse("电池优化 must be recommendation", rows[6].isHardBlock)
    }

    @Test
    fun permissionSettingRowsShowChineseTitles() {
        val snapshot = PermissionStatusSnapshot(
            notificationGranted = true,
            preciseLocationGranted = true,
            backgroundLocationGranted = true,
            usageAccessGranted = true,
            activityRecognitionGranted = true,
            batteryOptimizationGranted = true
        )
        val rows = permissionSettingRows(snapshot)

        assertTrue(rows[0].title.contains("通知"))
        assertTrue(rows[1].title.contains("定位"))
        assertTrue(rows[2].title.contains("后台"))
        assertTrue(rows[3].title.contains("使用情况"))
        assertEquals("运动识别权限", rows[4].title)
        assertEquals("勿扰访问权限", rows[5].title)
        assertTrue(rows[6].title.contains("电池"))
    }

    @Test
    fun permissionSettingRowsReflectGrantedStatus() {
        val allGranted = PermissionStatusSnapshot(
            notificationGranted = true,
            preciseLocationGranted = true,
            backgroundLocationGranted = true,
            usageAccessGranted = true,
            activityRecognitionGranted = true,
            batteryOptimizationGranted = true,
            doNotDisturbAccessGranted = true
        )
        val rows = permissionSettingRows(allGranted)

        rows.forEach { row ->
            assertTrue("${row.title} should show granted", row.granted)
        }
    }

    /** 工单 04（E3.3 / AC-5）：未授权勿扰访问时，权限清单里必须显示「未授权」而不是静默隐藏。 */
    @Test
    fun doNotDisturbAccessIsListedAsUngrantedWhenMissing() {
        val snapshot = PermissionStatusSnapshot(
            notificationGranted = true,
            preciseLocationGranted = true,
            backgroundLocationGranted = true,
            usageAccessGranted = true,
            activityRecognitionGranted = true,
            batteryOptimizationGranted = true,
            doNotDisturbAccessGranted = false
        )

        val row = permissionSettingRows(snapshot).single { it.issueCode == DND_ACCESS_ISSUE_CODE }

        assertFalse(row.granted)
        assertEquals("勿扰访问权限", row.title)
    }

    private fun allGrantedSnapshot() = PermissionStatusSnapshot(
        notificationGranted = true,
        preciseLocationGranted = true,
        backgroundLocationGranted = true,
        usageAccessGranted = true,
        activityRecognitionGranted = true,
        batteryOptimizationGranted = true,
        doNotDisturbAccessGranted = true,
    )
}
