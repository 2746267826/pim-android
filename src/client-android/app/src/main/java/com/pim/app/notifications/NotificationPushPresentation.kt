package com.pim.app.notifications

import com.pim.core.contract.NotificationDto
import com.pim.core.contract.NotificationPreferenceDto

data class NotificationPushPresentation(val title: String, val body: String)

internal fun notificationMatchesRequestedId(
    requestedNotificationId: String,
    notification: NotificationDto
): Boolean = notification.id.equals(requestedNotificationId, ignoreCase = true)

internal data class NotificationPostEvidence(
    val androidFrameworkAccepted: Boolean,
    val inAppNoteUpdateQueued: Boolean,
    val osRendered: Boolean?,
    val userVisible: Boolean?,
    val serverDeviceReceiptRecorded: Boolean
)

internal fun NotificationSystemPostOutcome.evidence(): NotificationPostEvidence =
    if (this == NotificationSystemPostOutcome.ACCEPTED_BY_ANDROID_FRAMEWORK) {
        NotificationPostEvidence(
            androidFrameworkAccepted = true,
            inAppNoteUpdateQueued = false,
            osRendered = null,
            userVisible = null,
            serverDeviceReceiptRecorded = false
        )
    } else if (this == NotificationSystemPostOutcome.IN_APP_NOTE_UPDATE_QUEUED) {
        NotificationPostEvidence(
            androidFrameworkAccepted = false,
            inAppNoteUpdateQueued = true,
            osRendered = null,
            userVisible = null,
            serverDeviceReceiptRecorded = false
        )
    } else {
        NotificationPostEvidence(
            androidFrameworkAccepted = false,
            inAppNoteUpdateQueued = false,
            osRendered = null,
            userVisible = null,
            serverDeviceReceiptRecorded = false
        )
    }

internal fun NotificationSystemPostOutcome.shouldEnqueueLocalPostAcceptedReceipt(): Boolean =
    this == NotificationSystemPostOutcome.ACCEPTED_BY_ANDROID_FRAMEWORK

internal fun notificationInAppUpdateMessage(categoryKey: String): String? = when (categoryKey) {
    "notes.summary_ready" -> "当前笔记的整理结果已更新。"
    "notes.transcription_attention" -> "当前笔记的转写状态已更新。"
    "notes.organizing_review" -> "当前笔记有整理内容待复核。"
    "uploads.attention_digest" -> "当前笔记的上传状态已更新。"
    else -> null
}

internal enum class NotificationSubscriptionSyncAction {
    REVOKE_AND_FINISH,
    REVOKE_UNCONFIGURED_CLIENT_PRESERVING_PREFERENCE,
    REGISTER_FCM
}

internal fun notificationSubscriptionSyncAction(
    pushEnabled: Boolean,
    systemPermissionGranted: Boolean,
    firebaseClientConfigured: Boolean
): NotificationSubscriptionSyncAction = when {
    !pushEnabled || !systemPermissionGranted -> NotificationSubscriptionSyncAction.REVOKE_AND_FINISH
    !firebaseClientConfigured -> NotificationSubscriptionSyncAction.REVOKE_UNCONFIGURED_CLIENT_PRESERVING_PREFERENCE
    else -> NotificationSubscriptionSyncAction.REGISTER_FCM
}

/** Maps only the confirmed Q06 categories to a lock-screen-safe fixed status summary. */
internal object NotificationPushPresentationPolicy {
    fun from(notification: NotificationDto): NotificationPushPresentation? {
        val categoryKey = notification.categoryKey ?: notification.type
        if (categoryKey !in SUPPORTED_CATEGORIES) return null
        return NotificationPushPresentation(NOTIFICATION_TITLE, NOTIFICATION_BODY)
    }

    private const val NOTIFICATION_TITLE = "PIM 通知"
    private const val NOTIFICATION_BODY = "有一条新通知，请打开 PIM 查看。"
    private val SUPPORTED_CATEGORIES = setOf(
        "notes.summary_ready",
        "notes.transcription_attention",
        "notes.organizing_review",
        "uploads.attention_digest",
        "calendar.reminder_due"
    )
}

internal object NotificationPreferencePolicy {
    fun categoryEnabled(preferences: NotificationPreferenceDto, categoryKey: String): Boolean {
        val categories = preferences.categories
        if (categories != null) return categories[categoryKey] == true

        // Older API responses did not include the category map. Preserve their known
        // category switches while keeping every unrecognized category closed by default.
        return when (categoryKey) {
            "notes.summary_ready", "notes.organizing_review" -> preferences.noteDerivedCompleted
            "notes.transcription_attention" -> preferences.noteTranscriptionCompleted
            "uploads.attention_digest" -> true
            "calendar.reminder_due" -> preferences.calendarReminder
            else -> false
        }
    }
}
