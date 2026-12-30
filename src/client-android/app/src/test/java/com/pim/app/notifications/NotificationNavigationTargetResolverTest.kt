package com.pim.app.notifications

import com.pim.core.contract.NotificationDto
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationNavigationTargetResolverTest {
    @Test
    fun summaryNotificationOpensItsAssociatedNote() {
        val target = NotificationNavigationTargetResolver.resolve(
            notification(
                categoryKey = "notes.summary_ready",
                sourceNoteId = "00000000-0000-0000-0000-000000000001"
            )
        )

        assertEquals(
            NotificationNavigationTarget.Note(noteId = "00000000-0000-0000-0000-000000000001"),
            target
        )
    }

    @Test
    fun transcriptionNotificationOpensTheAssociatedAsrTask() {
        assertEquals(
            NotificationNavigationTarget.Note(
                noteId = "00000000-0000-0000-0000-000000000001",
                initialAsr = true,
                initialAsrTaskId = "run-1"
            ),
            NotificationNavigationTargetResolver.resolve(
                notification(
                    categoryKey = "notes.transcription_attention",
                    sourceNoteId = "00000000-0000-0000-0000-000000000001",
                    sourceRunId = "run-1"
                )
            )
        )
    }

    @Test
    fun uploadAndCalendarNotificationsOpenTheirConfirmedScreens() {
        assertEquals(
            NotificationNavigationTarget.UploadHistory,
            NotificationNavigationTargetResolver.resolve(notification("uploads.attention_digest"))
        )
        assertEquals(
            NotificationNavigationTarget.Schedule,
            NotificationNavigationTargetResolver.resolve(notification("calendar.reminder_due"))
        )
    }

    @Test
    fun noteNavigationFallsBackToInboxForInvalidServerSourceIds() {
        assertEquals(
            NotificationNavigationTarget.NotificationCenter,
            NotificationNavigationTargetResolver.resolve(
                notification("notes.summary_ready", sourceNoteId = "/external/path")
            )
        )
    }

    private fun notification(
        categoryKey: String,
        sourceNoteId: String? = null,
        sourceRunId: String? = null
    ) = NotificationDto(
        id = "notification-1",
        cursor = 1,
        type = categoryKey,
        title = "通知标题",
        body = "私密通知正文",
        detailUrl = null,
        isRead = false,
        isDismissed = false,
        isInvalidated = false,
        isDeviceSuppressed = false,
        createdAt = Instant.parse("2026-12-29T00:00:00Z").toString(),
        categoryKey = categoryKey,
        sourceNoteId = sourceNoteId,
        sourceRunId = sourceRunId
    )
}
