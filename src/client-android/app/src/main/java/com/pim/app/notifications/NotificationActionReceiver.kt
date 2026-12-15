package com.pim.app.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.pim.app.location.acquisition.LocationAcquisitionCoordinator
import com.pim.app.location.liveupdate.LocationLiveUpdateNotificationRenderer
import com.pim.app.location.liveupdate.LocationLiveUpdatePublisher
import com.pim.app.location.service.ForegroundLocationController
import com.pim.app.permissions.PermissionStatusRepository
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.ui.shell.PimShellActivity
import com.pim.core.network.ApiClientProvider
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@AndroidEntryPoint
class NotificationActionReceiver : BroadcastReceiver() {
    @Inject lateinit var apiClientProvider: ApiClientProvider
    @Inject lateinit var permissionStatusRepository: PermissionStatusRepository
    @Inject lateinit var trackingSettingsStore: TrackingSettingsStore
    @Inject lateinit var foregroundLocationController: ForegroundLocationController
    @Inject lateinit var coordinator: LocationAcquisitionCoordinator
    @Inject lateinit var liveUpdatePublisher: LocationLiveUpdatePublisher

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ForegroundLocationController.ACTION_PAUSE_COLLECTION -> {
                foregroundLocationController.pause()
                return
            }
            ForegroundLocationController.ACTION_RESUME_COLLECTION -> {
                trackingSettingsStore.setContinuousCollectionEnabled(true)
                if (permissionStatusRepository.canStartCollection()) foregroundLocationController.start()
                return
            }
            ForegroundLocationController.ACTION_SYNC_NOW -> {
                foregroundLocationController.syncNow()
                return
            }
            ForegroundLocationController.ACTION_OPEN_STATUS -> {
                context.startActivity(foregroundLocationController.openStatusIntent())
                return
            }
            LocationLiveUpdateNotificationRenderer.ACTION_CANCEL_LOCATION_SESSION -> {
                val parsed = LocationLiveUpdateNotificationRenderer.parseSessionUri(intent.data)
                if (parsed != null && parsed.action == "cancel") {
                    coordinator.cancelCurrentSession(parsed.sessionId)
                }
                return
            }
            LocationLiveUpdateNotificationRenderer.ACTION_DISMISS_LOCATION_LIVE_UPDATE -> {
                val parsed = LocationLiveUpdateNotificationRenderer.parseSessionUri(intent.data)
                if (parsed != null && parsed.action == "delete") {
                    liveUpdatePublisher.suppressSession(parsed.sessionId)
                }
                return
            }
        }

        val action = intent.getStringExtra(EXTRA_ACTION).orEmpty()
        val riskLevel = intent.getStringExtra(EXTRA_RISK_LEVEL).orEmpty()
        val confirmationId = intent.getStringExtra(EXTRA_CONFIRMATION_ID)
        val relatedObjectType = intent.getStringExtra(EXTRA_RELATED_OBJECT_TYPE)
        val relatedObjectId = intent.getStringExtra(EXTRA_RELATED_OBJECT_ID)
        val route = PimNotificationRouter().route(
            action = action,
            riskLevel = riskLevel,
            confirmationId = confirmationId,
            relatedObjectType = relatedObjectType,
            relatedObjectId = relatedObjectId,
            isOnline = intent.getBooleanExtra(EXTRA_ONLINE, true)
        )

        when (route) {
            NotificationRoute.ExecuteOnline -> {
                val deviceId = notificationDeviceId(intent)
                val dedupeKey = ExecuteOnceKey(
                    deviceId = deviceId,
                    action = action,
                    riskLevel = riskLevel,
                    confirmationId = confirmationId,
                    relatedObjectType = relatedObjectType,
                    relatedObjectId = relatedObjectId
                )
                // Single in-process state per key: IN_FLIGHT while a send runs,
                // EXECUTED after it succeeds. A delivery that finds IN_FLIGHT waits
                // (off the broadcast main thread, inside its own goAsync window) for
                // that send's outcome: EXECUTED means skip; failure or an expired
                // wait releases the key so the waiting delivery issues its own single
                // send serially. It never posts concurrently with the first send,
                // and a failed send never retries by itself.
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        dispatchExecuteOnce(dedupeKey) {
                            EndpointNotificationActionDispatcher(apiClientProvider.apiService()).execute(
                                deviceId = deviceId,
                                action = action,
                                riskLevel = riskLevel,
                                confirmationId = confirmationId,
                                relatedObjectType = relatedObjectType,
                                relatedObjectId = relatedObjectId
                            )
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
            is NotificationRoute.OpenDetail -> {
                context.startActivity(
                    PimShellActivity.intentFor(context, route.detailUrl)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            NotificationRoute.RetryWhenOnline -> {
                context.startActivity(
                    PimShellActivity.intentFor(context, "/endpoint-shell")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    private data class ExecuteOnceKey(
        val deviceId: String,
        val action: String,
        val riskLevel: String,
        val confirmationId: String?,
        val relatedObjectType: String?,
        val relatedObjectId: String?
    )

    companion object {
        const val EXTRA_ACTION = "com.pim.app.extra.ACTION"
        const val EXTRA_RISK_LEVEL = "com.pim.app.extra.RISK_LEVEL"
        const val EXTRA_CONFIRMATION_ID = "com.pim.app.extra.CONFIRMATION_ID"
        const val EXTRA_RELATED_OBJECT_TYPE = "com.pim.app.extra.RELATED_OBJECT_TYPE"
        const val EXTRA_RELATED_OBJECT_ID = "com.pim.app.extra.RELATED_OBJECT_ID"
        const val EXTRA_ONLINE = "com.pim.app.extra.ONLINE"
        const val EXTRA_DEVICE_ID = "com.pim.app.extra.DEVICE_ID"

        // One in-process state map for execute-once dedupe (no parallel claimed /
        // executed sets): a key is IN_FLIGHT exactly while its send runs and
        // EXECUTED after that send succeeds; a failed send removes the key so a
        // later delivery may send again, and an expired wait also removes it.
        // EXECUTED keys are kept for the process lifetime so later duplicates keep
        // skipping; the map therefore grows with the number of distinct executed
        // keys in-process and resets on process restart. Failed keys are removed.
        private enum class ExecuteOnceState { IN_FLIGHT, EXECUTED }

        private val executeOnceStates =
            ConcurrentHashMap<ExecuteOnceKey, ExecuteOnceState>()

        // Bound for waiting on an in-flight same-key send. The wait runs on this
        // delivery's own IO coroutine inside its goAsync window, never on the
        // broadcast main thread; on expiry the wait gives up and the delivery
        // treats the key as not executed (see dispatchExecuteOnce).
        private const val EXECUTE_ONCE_WAIT_TIMEOUT_SECONDS = 10L

        private suspend fun dispatchExecuteOnce(
            dedupeKey: ExecuteOnceKey,
            send: suspend () -> Unit,
        ) {
            while (true) {
                val current = executeOnceStates[dedupeKey]
                when (current) {
                    ExecuteOnceState.EXECUTED -> return
                    ExecuteOnceState.IN_FLIGHT -> {
                        if (!awaitIfStillInFlight(dedupeKey)) return
                    }
                    null -> {
                        if (executeOnceStates.putIfAbsent(dedupeKey, ExecuteOnceState.IN_FLIGHT) == null) {
                            try {
                                send()
                                executeOnceStates[dedupeKey] = ExecuteOnceState.EXECUTED
                            } catch (throwable: Throwable) {
                                executeOnceStates.remove(dedupeKey, ExecuteOnceState.IN_FLIGHT)
                                throw throwable
                            }
                            return
                        }
                    }
                }
            }
        }

        private suspend fun awaitIfStillInFlight(dedupeKey: ExecuteOnceKey): Boolean {
            val deadlineNanos =
                System.nanoTime() + TimeUnit.SECONDS.toNanos(EXECUTE_ONCE_WAIT_TIMEOUT_SECONDS)
            while (executeOnceStates[dedupeKey] == ExecuteOnceState.IN_FLIGHT) {
                if (System.nanoTime() >= deadlineNanos) {
                    executeOnceStates.remove(dedupeKey, ExecuteOnceState.IN_FLIGHT)
                    return true
                }
                delay(EXECUTE_ONCE_POLL_INTERVAL_MILLIS)
            }
            return executeOnceStates[dedupeKey] != ExecuteOnceState.EXECUTED
        }

        private const val EXECUTE_ONCE_POLL_INTERVAL_MILLIS = 25L

        private fun notificationDeviceId(intent: Intent): String =
            intent.getStringExtra(EXTRA_DEVICE_ID)
                ?.takeIf { it.isNotBlank() }
                ?: "android-companion"
    }
}
