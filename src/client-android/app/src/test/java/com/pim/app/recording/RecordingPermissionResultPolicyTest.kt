package com.pim.app.recording

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingPermissionResultPolicyTest {
    private val pending = true
    private val ready = RecordingPermissions()

    @Test
    fun everyPermissionMustBeGrantedBeforeThePendingRequestMovesForward() {
        assertEquals(
            RecordingPermissionResultDecision.ContinueToDocument,
            RecordingPermissionResultPolicy.decide(
                result = mapOf(
                    Manifest.permission.RECORD_AUDIO to true,
                    Manifest.permission.POST_NOTIFICATIONS to true,
                ),
                hasPendingRequest = pending,
                permissions = ready,
            ),
        )
        assertEquals(
            RecordingPermissionResultDecision.Reject,
            RecordingPermissionResultPolicy.decide(
                result = mapOf(
                    Manifest.permission.RECORD_AUDIO to true,
                    Manifest.permission.POST_NOTIFICATIONS to false,
                ),
                hasPendingRequest = pending,
                permissions = ready,
            ),
        )
    }

    @Test
    fun emptyOrLateCallbacksCannotStartOrReopenARequest() {
        assertEquals(
            RecordingPermissionResultDecision.Reject,
            RecordingPermissionResultPolicy.decide(emptyMap(), pending, ready),
        )
        assertEquals(
            RecordingPermissionResultDecision.Ignore,
            RecordingPermissionResultPolicy.decide(
                mapOf(Manifest.permission.RECORD_AUDIO to true),
                hasPendingRequest = false,
                permissions = ready,
            ),
        )
    }

    @Test
    fun runtimeGrantStillRejectsWhenNotificationSurfaceIsUnavailable() {
        assertEquals(
            RecordingPermissionResultDecision.Reject,
            RecordingPermissionResultPolicy.decide(
                result = mapOf(Manifest.permission.RECORD_AUDIO to true),
                hasPendingRequest = pending,
                permissions = RecordingPermissions(notificationsEnabled = false),
            ),
        )
        assertEquals(
            RecordingPermissionResultDecision.Reject,
            RecordingPermissionResultPolicy.decide(
                result = mapOf(Manifest.permission.RECORD_AUDIO to true),
                hasPendingRequest = pending,
                permissions = RecordingPermissions(channelEnabled = false),
            ),
        )
    }
}
