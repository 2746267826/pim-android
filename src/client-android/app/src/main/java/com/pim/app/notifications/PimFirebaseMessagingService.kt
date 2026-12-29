package com.pim.app.notifications

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.UUID

/** FCM is a wake-up hint. The worker re-reads the authenticated inbox before presenting anything. */
class PimFirebaseMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        // Never put the registration token in WorkManager input data or application logs.
        NotificationSubscriptionSyncWorker.enqueue(applicationContext)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val payload = parseNotificationPushPayload(message.data) ?: return
        val request = OneTimeWorkRequestBuilder<NotificationDeliveryWorker>()
            .setInputData(
                workDataOf(
                    NotificationDeliveryWorker.NOTIFICATION_ID to payload.notificationId,
                    NotificationDeliveryWorker.SILENT_UPDATE to payload.silentUpdate
                )
            )
            .addTag(NotificationDeliveryWorker.TAG)
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                NotificationDeliveryWorker.INITIAL_BACKOFF_SECONDS,
                java.util.concurrent.TimeUnit.SECONDS
            )
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            NotificationDeliveryWorker.uniqueName(payload.notificationId),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    companion object {
        private const val KEY_NOTIFICATION_ID = "notificationId"
        private const val KEY_SILENT_UPDATE = "silentUpdate"
    }
}

internal data class NotificationPushPayload(val notificationId: String, val silentUpdate: Boolean)

internal fun parseNotificationPushPayload(data: Map<String, String>): NotificationPushPayload? {
    val notificationId = data["notificationId"] ?: return null
    val canonicalId = runCatching { UUID.fromString(notificationId).toString() }
        .getOrNull()
        ?.takeIf { it.equals(notificationId, ignoreCase = true) }
        ?: return null
    return NotificationPushPayload(
        notificationId = canonicalId,
        silentUpdate = data["silentUpdate"].equals("true", ignoreCase = true)
    )
}
