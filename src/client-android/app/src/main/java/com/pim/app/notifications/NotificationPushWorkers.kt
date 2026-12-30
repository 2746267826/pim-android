package com.pim.app.notifications

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.pim.app.mobile.logs.StructuredLogRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import retrofit2.HttpException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class NotificationDeliveryWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val notifications: NotificationPushManager,
    private val logs: StructuredLogRepository
) : CoroutineWorker(context, parameters) {
    @AssistedFactory
    interface Factory {
        fun create(context: Context, parameters: WorkerParameters): NotificationDeliveryWorker
    }

    override suspend fun doWork(): Result {
        val notificationId = inputData.getString(NOTIFICATION_ID)
            ?.takeIf(String::isNotBlank) ?: return Result.failure()
        val silentUpdate = inputData.getBoolean(SILENT_UPDATE, false)
        return try {
            // The FCM payload's title/body are deliberately ignored. The authenticated inbox is
            // re-read so disabled, dismissed, read, expired and invalidated events stay hidden.
            val outcome = notifications.receive(notificationId, silentUpdate)
            val evidence = outcome.evidence()
            if (evidence.androidFrameworkAccepted) {
                logs.info(
                    TAG,
                    "Android framework accepted a local notification post; local-post receipt was queued; OS rendering and user visibility are unknown"
                )
            } else if (evidence.inAppNoteUpdateQueued) {
                logs.info(
                    TAG,
                    "Authenticated notification matched the active note and was queued for in-app status refresh; no system notification, OS display, account read, or server device receipt was recorded"
                )
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val code = (failure as? HttpException)?.code()
            if (code == 404 || code == 401 || (code != null && code in 400..499 && code !in RETRYABLE_HTTP_CODES)) {
                notifications.cancelLocalNotification(notificationId)
                logs.info(TAG, "Notification refresh ended without a post (HTTP $code)")
                Result.success()
            } else {
                logs.warn(TAG, "Notification refresh will retry" + (code?.let { " (HTTP $it)" } ?: ""))
                Result.retry()
            }
        }
    }

    companion object {
        internal const val TAG = "q06-notification-delivery"
        internal const val NOTIFICATION_ID = "notificationId"
        internal const val SILENT_UPDATE = "silentUpdate"
        internal const val INITIAL_BACKOFF_SECONDS = 15L
        private val RETRYABLE_HTTP_CODES = setOf(408, 425, 429)

        fun uniqueName(notificationId: String) = "q06-notification-$notificationId"
    }
}

class NotificationLocalPostAcceptedWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val notifications: NotificationPushManager,
    private val logs: StructuredLogRepository
) : CoroutineWorker(context, parameters) {
    @AssistedFactory
    interface Factory {
        fun create(context: Context, parameters: WorkerParameters): NotificationLocalPostAcceptedWorker
    }

    override suspend fun doWork(): Result {
        val notificationId = inputData.getString(NOTIFICATION_ID)
            ?.takeIf(String::isNotBlank) ?: return Result.failure()
        return try {
            notifications.recordLocalPostAccepted(notificationId)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val code = (failure as? HttpException)?.code()
            if (code != null && code in 400..499 && code !in RETRYABLE_HTTP_CODES) {
                logs.info(TAG, "Local notification handoff receipt ended without a retry (HTTP $code)")
                Result.success()
            } else {
                logs.warn(TAG, "Local notification handoff receipt will retry" + (code?.let { " (HTTP $it)" } ?: ""))
                Result.retry()
            }
        }
    }

    companion object {
        internal const val TAG = "q06-notification-local-post"
        private const val NOTIFICATION_ID = "notificationId"
        private val RETRYABLE_HTTP_CODES = setOf(408, 425, 429)

        fun enqueue(context: Context, notificationId: String) {
            val request = OneTimeWorkRequestBuilder<NotificationLocalPostAcceptedWorker>()
                .setInputData(workDataOf(NOTIFICATION_ID to notificationId))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "q06-notification-local-post-$notificationId",
                ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}

class NotificationOpenReceiptWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val notifications: NotificationPushManager,
    private val logs: StructuredLogRepository
) : CoroutineWorker(context, parameters) {
    @AssistedFactory
    interface Factory {
        fun create(context: Context, parameters: WorkerParameters): NotificationOpenReceiptWorker
    }

    override suspend fun doWork(): Result {
        val notificationId = inputData.getString(NOTIFICATION_ID)
            ?.takeIf(String::isNotBlank) ?: return Result.failure()
        return try {
            notifications.recordOpened(notificationId)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val code = (failure as? HttpException)?.code()
            if (code == 401 || code == 404) {
                Result.success()
            } else {
                logs.warn(TAG, "Notification open receipt will retry" + (code?.let { " (HTTP $it)" } ?: ""))
                Result.retry()
            }
        }
    }

    companion object {
        private const val TAG = "q06-notification-open"
        private const val NOTIFICATION_ID = "notificationId"

        suspend fun enqueue(context: Context, notificationId: String) {
            val request = OneTimeWorkRequestBuilder<NotificationOpenReceiptWorker>()
                .setInputData(workDataOf(NOTIFICATION_ID to notificationId))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            val operation = WorkManager.getInstance(context).enqueueUniqueWork(
                "q06-notification-open-$notificationId",
                ExistingWorkPolicy.KEEP,
                request
            )
            suspendCancellableCoroutine<Unit> { continuation ->
                operation.result.addListener({
                    try {
                        operation.result.get()
                        if (continuation.isActive) continuation.resume(Unit)
                    } catch (failure: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(failure)
                    }
                }, Executor { command -> command.run() })
            }
        }
    }
}

class NotificationSubscriptionSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val notifications: NotificationPushManager,
    private val logs: StructuredLogRepository
) : CoroutineWorker(context, parameters) {
    @AssistedFactory
    interface Factory {
        fun create(context: Context, parameters: WorkerParameters): NotificationSubscriptionSyncWorker
    }

    override suspend fun doWork(): Result = try {
        when (val result = notifications.syncCurrentSubscription()) {
            NotificationSubscriptionSyncResult.Synced,
            is NotificationSubscriptionSyncResult.Informational -> Result.success()
            is NotificationSubscriptionSyncResult.RetryableFailure -> {
                logs.warn(TAG, "Device notification subscription sync will retry")
                Result.retry()
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logs.warn(TAG, "Device notification subscription sync will retry")
        Result.retry()
    }

    companion object {
        private const val TAG = "q06-notification-subscription"
        private const val UNIQUE_NAME = "q06-notification-subscription-sync"

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<NotificationSubscriptionSyncWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}

class NotificationDismissWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val notifications: NotificationPushManager,
    private val logs: StructuredLogRepository
) : CoroutineWorker(context, parameters) {
    @AssistedFactory
    interface Factory {
        fun create(context: Context, parameters: WorkerParameters): NotificationDismissWorker
    }

    override suspend fun doWork(): Result {
        val notificationId = inputData.getString(NOTIFICATION_ID)
            ?.takeIf(String::isNotBlank) ?: return Result.failure()
        return try {
            notifications.dismiss(notificationId)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val code = (failure as? HttpException)?.code()
            if (code == 404 || code == 401) {
                Result.success()
            } else {
                logs.warn(TAG, "Device dismissal receipt will retry" + (code?.let { " (HTTP $it)" } ?: ""))
                Result.retry()
            }
        }
    }

    companion object {
        private const val TAG = "q06-notification-dismiss"
        private const val NOTIFICATION_ID = "notificationId"

        fun enqueue(context: Context, notificationId: String) {
            val request = OneTimeWorkRequestBuilder<NotificationDismissWorker>()
                .setInputData(workDataOf(NOTIFICATION_ID to notificationId))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "q06-notification-dismiss-$notificationId",
                ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}
