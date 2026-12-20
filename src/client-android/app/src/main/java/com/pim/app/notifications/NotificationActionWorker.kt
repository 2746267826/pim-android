package com.pim.app.notifications

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.core.contract.EndpointNotificationActionRequest
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import retrofit2.HttpException

class NotificationActionWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val clients: ApiClientProvider,
    private val logs: StructuredLogRepository
) : CoroutineWorker(context, parameters) {
    @AssistedFactory
    interface Factory {
        fun create(context: Context, parameters: WorkerParameters): NotificationActionWorker
    }

    override suspend fun doWork(): Result {
        // An interrupted POST may already have been applied. Only a new broadcast authorizes
        // another attempt, including when WorkManager reschedules interrupted work.
        if (runAttemptCount > 0) return failed("rescheduled")
        return try {
            val binding = BoundUploadSession(
                requireNotNull(inputData.getString(SERVER)),
                requireNotNull(inputData.getString(OWNER))
            )
            val sessionIdentity = inputData.getString(SESSION_IDENTITY)
                ?.takeIf(String::isNotBlank)
                ?: return failed("SessionIdentityMissing")
            val deviceId = requireNotNull(inputData.getString(DEVICE))
            val request = Json.decodeFromString<EndpointNotificationActionRequest>(
                requireNotNull(inputData.getString(REQUEST))
            )
            val key = NotificationActionKey(binding, deviceId, request)
            execution.executeOnce(key, onWaiting = { setProgress(workDataOf(WAITING to true)) }) {
                val api = clients.notificationActionApiService(binding, sessionIdentity)
                EndpointNotificationActionDispatcher(api).execute(deviceId, request)
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Do not log exception messages, URLs, request bodies, credentials or object IDs.
            val reason = if (failure is HttpException) "HTTP ${failure.code()}" else failure.javaClass.simpleName
            failed(reason)
        }
    }

    private suspend fun failed(reason: String): Result {
        logs.warn(TAG, "Notification action failed ($reason)")
        return Result.failure(workDataOf(FAILURE to reason))
    }

    companion object {
        internal const val TAG = "notification-action"
        internal const val WAITING = "waitingForSameAction"
        internal const val FAILURE = "failure"
        internal const val SERVER = "server"
        internal const val OWNER = "owner"
        internal const val SESSION_IDENTITY = "sessionIdentity"
        internal const val GENERATION = "generation"
        internal const val DEVICE = "device"
        internal const val REQUEST = "request"
        private val execution = NotificationActionExecution()

        internal fun request(
            binding: BoundUploadSession,
            sessionIdentity: String,
            deviceId: String,
            request: EndpointNotificationActionRequest
        ) = OneTimeWorkRequestBuilder<NotificationActionWorker>()
            .addTag(TAG)
            .setInputData(workDataOf(
                SERVER to binding.serverIdentity,
                OWNER to binding.ownerId,
                SESSION_IDENTITY to sessionIdentity,
                DEVICE to deviceId,
                REQUEST to Json.encodeToString(request)
            ))
            .build()
    }
}

internal data class NotificationActionKey(
    val binding: BoundUploadSession,
    val deviceId: String,
    val request: EndpointNotificationActionRequest
)

internal class NotificationActionExecution {
    // A completed success remains for the process lifetime. Only the sender can remove its
    // own claim on failure. A waiting delivery can be cancelled without affecting the sender.
    private val outcomes = ConcurrentHashMap<NotificationActionKey, CompletableDeferred<Boolean>>()

    suspend fun executeOnce(
        key: NotificationActionKey,
        onWaiting: suspend () -> Unit,
        send: suspend () -> Unit
    ) {
        val outcome = CompletableDeferred<Boolean>()
        while (true) {
            val previous = outcomes.putIfAbsent(key, outcome) ?: break
            if (!previous.isCompleted) onWaiting()
            if (previous.await()) return
        }

        var succeeded = false
        try {
            send()
            succeeded = true
        } finally {
            if (!succeeded) outcomes.remove(key, outcome)
            outcome.complete(succeeded)
        }
    }
}
