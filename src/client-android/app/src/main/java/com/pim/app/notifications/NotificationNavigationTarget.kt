package com.pim.app.notifications

import com.pim.core.contract.NotificationDto
import java.util.UUID

internal sealed interface NotificationNavigationTarget {
    data class Note(
        val noteId: String,
        val initialAsr: Boolean = false,
        val initialAsrTaskId: String? = null
    ) : NotificationNavigationTarget

    data object UploadHistory : NotificationNavigationTarget
    data object Schedule : NotificationNavigationTarget
    data object NotificationCenter : NotificationNavigationTarget
}

internal object NotificationNavigationTargetResolver {
    fun resolve(notification: NotificationDto): NotificationNavigationTarget {
        val categoryKey = notification.categoryKey ?: notification.type
        return when (categoryKey) {
            "calendar.reminder_due" -> NotificationNavigationTarget.Schedule
            "uploads.attention_digest" -> NotificationNavigationTarget.UploadHistory
            "notes.transcription_attention" -> notification.sourceNoteId
                ?.takeIf(::isCanonicalGuid)
                ?.let { noteId ->
                NotificationNavigationTarget.Note(
                    noteId = noteId,
                    initialAsr = true,
                    initialAsrTaskId = notification.sourceRunId
                )
            } ?: NotificationNavigationTarget.NotificationCenter
            "notes.summary_ready", "notes.organizing_review" -> notification.sourceNoteId
                ?.takeIf(::isCanonicalGuid)
                ?.let { noteId ->
                NotificationNavigationTarget.Note(noteId = noteId)
            } ?: NotificationNavigationTarget.NotificationCenter
            else -> notification.sourceNoteId
                ?.takeIf(::isCanonicalGuid)
                ?.let { noteId ->
                NotificationNavigationTarget.Note(noteId = noteId)
            } ?: NotificationNavigationTarget.NotificationCenter
        }
    }

    private fun isCanonicalGuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString().equals(value, ignoreCase = true) }
            .getOrDefault(false)
}
