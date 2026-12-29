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
        val body = when (categoryKey) {
            "notes.summary_ready" -> "整理结果已就绪，请打开 PIM 查看。"
            "notes.transcription_attention" -> "笔记转写需要处理，请打开 PIM 查看具体问题。"
            "notes.organizing_review" -> "整理结果待复核，请打开 PIM 查看。"
            "uploads.attention_digest" -> "有笔记材料上传需要处理，请打开 PIM 查看。"
            "calendar.reminder_due" -> "有一条日历提醒已到期，请打开 PIM 查看。"
            else -> return null
        }
        val title = safeTitle(notification.title).ifBlank { fallbackTitle(categoryKey) }
        return NotificationPushPresentation(title, body)
    }

    private fun safeTitle(value: String): String = value
        .map { character -> if (character.isISOControl()) ' ' else character }
        .joinToString("")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(MAX_TITLE_LENGTH)

    private fun fallbackTitle(categoryKey: String): String = when (categoryKey) {
        "notes.summary_ready" -> "笔记整理完成"
        "notes.transcription_attention" -> "笔记转写需要处理"
        "notes.organizing_review" -> "笔记整理待复核"
        "uploads.attention_digest" -> "笔记上传需要处理"
        "calendar.reminder_due" -> "日历提醒"
        else -> "PIM 通知"
    }

    private const val MAX_TITLE_LENGTH = 120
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
