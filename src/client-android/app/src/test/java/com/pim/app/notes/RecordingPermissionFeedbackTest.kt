package com.pim.app.notes

import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingPermissionFeedbackTest {
    @Test
    fun bothDeniedDoesNotStartRecordingAndExplainsBothPermissions() {
        val message = recordingPermissionReturnMessage(audioGranted = false, notificationsGranted = false)
        assertTrue(message.contains("录音未开始"))
        assertTrue(message.contains("录音和通知"))
        assertTrue(message.contains("再次点击录音"))
    }

    @Test
    fun audioOnlyStillBlocksUntilNotificationsAreGranted() {
        val message = recordingPermissionReturnMessage(audioGranted = true, notificationsGranted = false)
        assertTrue(message.contains("通知权限未开启"))
        assertTrue(message.contains("录音未开始"))
    }

    @Test
    fun completeGrantsStillRequireAnExplicitSecondTap() {
        val message = recordingPermissionReturnMessage(audioGranted = true, notificationsGranted = true)
        assertTrue(message.contains("再次点击录音开始"))
    }
}
