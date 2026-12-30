package com.pim.app.notifications

import com.pim.core.contract.NotificationDto
import com.pim.core.contract.NotificationPreferenceDto
import java.time.Instant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationForegroundRouterTest {
    @Test
    fun matchingUnreadAndEnabledNoteEventUsesInAppUpdate() {
        val notification = notification(
            categoryKey = "notes.summary_ready",
            sourceNoteId = NOTE_ID
        )

        assertTrue(shouldRouteNotificationToActiveNote(notification, NOTE_ID.uppercase(), preferences()))
    }

    @Test
    fun readOrDeviceSuppressedNoteEventDoesNotUpdateTheActiveNote() {
        assertFalse(
            shouldRouteNotificationToActiveNote(
                notification("notes.summary_ready", NOTE_ID, isRead = true),
                NOTE_ID,
                preferences()
            )
        )
        assertFalse(
            shouldRouteNotificationToActiveNote(
                notification("notes.summary_ready", NOTE_ID, isDeviceSuppressed = true),
                NOTE_ID,
                preferences()
            )
        )
    }

    @Test
    fun disabledInAppOrCategoryPreferenceDoesNotUpdateTheActiveNote() {
        assertFalse(
            shouldRouteNotificationToActiveNote(
                notification("notes.summary_ready", NOTE_ID),
                NOTE_ID,
                preferences(inAppEnabled = false)
            )
        )
        assertFalse(
            shouldRouteNotificationToActiveNote(
                notification("notes.summary_ready", NOTE_ID),
                NOTE_ID,
                preferences(categories = mapOf("notes.summary_ready" to false))
            )
        )
    }

    @Test
    fun eventForAnotherNoteDoesNotReplaceTheActiveNoteViewWithAnInAppUpdate() {
        val notification = notification(
            categoryKey = "notes.transcription_attention",
            sourceNoteId = OTHER_NOTE_ID
        )

        assertFalse(shouldRouteNotificationToActiveNote(notification, NOTE_ID, preferences()))
    }

    @Test
    fun accountEventWithoutSourceNoteAndUnknownCategoryStayOutOfNoteView() {
        assertFalse(
            shouldRouteNotificationToActiveNote(
                notification("calendar.reminder_due", sourceNoteId = null),
                NOTE_ID,
                preferences()
            )
        )
        assertFalse(
            shouldRouteNotificationToActiveNote(
                notification("future.private.event", sourceNoteId = NOTE_ID),
                NOTE_ID,
                preferences()
            )
        )
        assertFalse(
            shouldRouteNotificationToActiveNote(
                notification("notes.summary_ready", sourceNoteId = NOTE_ID),
                null,
                preferences()
            )
        )
    }

    private fun notification(
        categoryKey: String,
        sourceNoteId: String?,
        isRead: Boolean = false,
        isDeviceSuppressed: Boolean = false
    ) = NotificationDto(
        id = "00000000-0000-0000-0000-000000000001",
        cursor = 1,
        type = categoryKey,
        title = "Private server title is not rendered here",
        body = "Private server body is not rendered here",
        detailUrl = null,
        isRead = isRead,
        createdAt = Instant.parse("2026-12-28T00:00:00Z").toString(),
        categoryKey = categoryKey,
        sourceNoteId = sourceNoteId,
        isDeviceSuppressed = isDeviceSuppressed
    )

    private fun preferences(
        inAppEnabled: Boolean = true,
        categories: Map<String, Boolean> = mapOf(
            "notes.summary_ready" to true,
            "notes.transcription_attention" to true
        )
    ) = NotificationPreferenceDto(
        calendarReminder = true,
        categories = categories,
        deviceId = "device",
        dndSchedule = emptyList(),
        inAppEnabled = inAppEnabled,
        noteDerivedCompleted = true,
        noteTranscriptionCompleted = true,
        pushEnabled = true,
        systemPermissionGranted = true,
        taskCompleted = false,
        timeZoneId = null,
        updatedAt = "2026-12-29T00:00:00Z"
    )

    private companion object {
        const val NOTE_ID = "00000000-0000-0000-0000-000000000101"
        const val OTHER_NOTE_ID = "00000000-0000-0000-0000-000000000102"
    }
}
