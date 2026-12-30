package com.pim.app.notifications

import com.pim.core.contract.NotificationDto
import com.pim.core.contract.NotificationPreferenceDto
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPushPresentationPolicyTest {
    @Test
    fun systemNotificationUsesFixedPrivacySafeTitleAndBody() {
        val notification = notification(
            categoryKey = "notes.summary_ready",
            title = "私密笔记标题",
            body = "私密完整总结文本"
        )

        val presentation = NotificationPushPresentationPolicy.from(notification)

        assertEquals("PIM 通知", presentation?.title)
        assertEquals("有一条新通知，请打开 PIM 查看。", presentation?.body)
        assertFalse(presentation?.title?.contains(notification.title) == true)
        assertFalse(presentation?.body?.contains(notification.body) == true)
    }

    @Test
    fun onlyConfirmedQ06CategoriesAreDisplayed() {
        val allowed = setOf(
            "notes.summary_ready",
            "notes.transcription_attention",
            "notes.organizing_review",
            "uploads.attention_digest",
            "calendar.reminder_due"
        )

        allowed.forEach { category ->
            assertEquals(category, category(notification(category, "title", "body")))
        }
        assertNull(NotificationPushPresentationPolicy.from(notification("future.private.event", "title", "body")))
        assertNull(NotificationPushPresentationPolicy.from(notification("calendar.task_completed", "title", "body")))
    }

    @Test
    fun everySupportedCategoryUsesTheSameFixedPresentation() {
        val presentation = NotificationPushPresentationPolicy.from(
            notification("calendar.reminder_due", "Private event title", "Private event details")
        )

        assertEquals(NotificationPushPresentation("PIM 通知", "有一条新通知，请打开 PIM 查看。"), presentation)
    }

    @Test
    fun frameworkPostAcceptanceDoesNotClaimRenderingVisibilityOrServerReceipt() {
        val evidence = NotificationSystemPostOutcome.ACCEPTED_BY_ANDROID_FRAMEWORK.evidence()

        assertEquals(true, evidence.androidFrameworkAccepted)
        assertFalse(evidence.inAppNoteUpdateQueued)
        assertNull(evidence.osRendered)
        assertNull(evidence.userVisible)
        assertFalse(evidence.serverDeviceReceiptRecorded)
    }

    @Test
    fun localPostReceiptIsQueuedOnlyAfterFrameworkAcceptsThePost() {
        assertTrue(
            NotificationSystemPostOutcome.ACCEPTED_BY_ANDROID_FRAMEWORK
                .shouldEnqueueLocalPostAcceptedReceipt()
        )
        assertFalse(
            NotificationSystemPostOutcome.IN_APP_NOTE_UPDATE_QUEUED
                .shouldEnqueueLocalPostAcceptedReceipt()
        )
        assertFalse(
            NotificationSystemPostOutcome.DEVICE_POLICY_BLOCKED
                .shouldEnqueueLocalPostAcceptedReceipt()
        )
    }

    @Test
    fun notificationResponseMustMatchTheRequestedPushIdentity() {
        val requestedId = "00000000-0000-0000-0000-000000000001"
        val matchingNotification = notification("notes.summary_ready", "title", "body")
        val mismatchedNotification = matchingNotification.copy(
            id = "00000000-0000-0000-0000-000000000002"
        )

        assertTrue(notificationMatchesRequestedId(requestedId, matchingNotification))
        assertFalse(notificationMatchesRequestedId(requestedId, mismatchedNotification))
    }

    @Test
    fun foregroundNoteRefreshDoesNotClaimSystemDisplayOrAccountRead() {
        val evidence = NotificationSystemPostOutcome.IN_APP_NOTE_UPDATE_QUEUED.evidence()

        assertFalse(evidence.androidFrameworkAccepted)
        assertTrue(evidence.inAppNoteUpdateQueued)
        assertNull(evidence.osRendered)
        assertNull(evidence.userVisible)
        assertFalse(evidence.serverDeviceReceiptRecorded)
    }

    @Test
    fun missingFirebaseConfigurationRevokesSubscriptionWithoutChangingUserPreference() {
        assertEquals(
            NotificationSubscriptionSyncAction.REVOKE_UNCONFIGURED_CLIENT_PRESERVING_PREFERENCE,
            notificationSubscriptionSyncAction(
                pushEnabled = true,
                systemPermissionGranted = true,
                firebaseClientConfigured = false
            )
        )
        assertEquals(
            NotificationSubscriptionSyncAction.REVOKE_AND_FINISH,
            notificationSubscriptionSyncAction(
                pushEnabled = false,
                systemPermissionGranted = true,
                firebaseClientConfigured = false
            )
        )
        assertEquals(
            NotificationSubscriptionSyncAction.REGISTER_FCM,
            notificationSubscriptionSyncAction(
                pushEnabled = true,
                systemPermissionGranted = true,
                firebaseClientConfigured = true
            )
        )
    }

    @Test
    fun knownCategoryPreferencesUseServerValuesAndUnknownCategoriesStayClosed() {
        val preferences = preferences(
            categories = mapOf(
                "notes.summary_ready" to false,
                "notes.organizing_review" to true,
                "notes.transcription_attention" to true,
                "uploads.attention_digest" to true,
                "calendar.reminder_due" to true,
            ),
            noteDerivedCompleted = true,
            noteTranscriptionCompleted = true,
            calendarReminder = true
        )

        assertFalse(NotificationPreferencePolicy.categoryEnabled(preferences, "notes.summary_ready"))
        assertTrue(NotificationPreferencePolicy.categoryEnabled(preferences, "notes.organizing_review"))
        assertTrue(NotificationPreferencePolicy.categoryEnabled(preferences, "notes.transcription_attention"))
        assertTrue(NotificationPreferencePolicy.categoryEnabled(preferences, "uploads.attention_digest"))
        assertTrue(NotificationPreferencePolicy.categoryEnabled(preferences, "calendar.reminder_due"))
        assertFalse(NotificationPreferencePolicy.categoryEnabled(preferences, "future.private.event"))
    }

    @Test
    fun missingCategoryInServerMapDefaultsClosedEvenWhenLegacySwitchIsEnabled() {
        val preferences = preferences(
            categories = emptyMap(),
            noteDerivedCompleted = true,
            noteTranscriptionCompleted = true,
            calendarReminder = true
        )

        assertFalse(NotificationPreferencePolicy.categoryEnabled(preferences, "notes.summary_ready"))
        assertFalse(NotificationPreferencePolicy.categoryEnabled(preferences, "uploads.attention_digest"))
    }

    private fun category(notification: NotificationDto) = notification.categoryKey

    private fun notification(categoryKey: String, title: String, body: String) = NotificationDto(
        id = "00000000-0000-0000-0000-000000000001",
        cursor = 1,
        type = categoryKey,
        title = title,
        body = body,
        detailUrl = "/notes",
        isRead = false,
        createdAt = Instant.parse("2026-12-28T00:00:00Z").toString(),
        categoryKey = categoryKey
    )

    private fun preferences(
        categories: Map<String, Boolean>,
        noteDerivedCompleted: Boolean,
        noteTranscriptionCompleted: Boolean,
        calendarReminder: Boolean
    ) = NotificationPreferenceDto(
        calendarReminder = calendarReminder,
        categories = categories,
        deviceId = "device",
        dndSchedule = emptyList(),
        inAppEnabled = true,
        noteDerivedCompleted = noteDerivedCompleted,
        noteTranscriptionCompleted = noteTranscriptionCompleted,
        pushEnabled = true,
        systemPermissionGranted = true,
        taskCompleted = false,
        timeZoneId = null,
        updatedAt = "2026-12-29T00:00:00Z"
    )
}
