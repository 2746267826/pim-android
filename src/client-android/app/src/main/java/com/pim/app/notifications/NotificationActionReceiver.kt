package com.pim.app.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.WorkManager
import com.pim.app.location.acquisition.LocationAcquisitionCoordinator
import com.pim.app.location.liveupdate.LocationLiveUpdateNotificationRenderer
import com.pim.app.location.liveupdate.LocationLiveUpdatePublisher
import com.pim.app.location.service.ForegroundLocationController
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.permissions.PermissionStatusRepository
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.ui.shell.PimShellActivity
import com.pim.core.auth.AuthSessionStore
import com.pim.core.contract.EndpointNotificationActionRequest
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@AndroidEntryPoint
class NotificationActionReceiver : BroadcastReceiver() {
    @Inject lateinit var sessions: AuthSessionStore
    @Inject lateinit var settings: ServerSettingsStore
    @Inject lateinit var logs: StructuredLogRepository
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
            NotificationRoute.ExecuteOnline -> enqueueAction(
                context.applicationContext,
                notificationDeviceId(intent),
                EndpointNotificationActionRequest(
                    action = action,
                    riskLevel = riskLevel,
                    confirmationId = confirmationId,
                    relatedObjectType = relatedObjectType,
                    relatedObjectId = relatedObjectId
                )
            )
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

    private fun enqueueAction(context: Context, deviceId: String, request: EndpointNotificationActionRequest) {
        // Capture the target at broadcast receipt. Never resolve a delayed action against a later login.
        val generation = sessions.sessionIdentityGeneration()
        val session = sessions.snapshot()
        val sessionIdentity = session.sessionIdentity
        val ownerId = session.ownerId
        val origin = settings.getServerBinding()?.identity
        val authenticated = session.tokens != null && sessionIdentity != null &&
            session.serverIdentity == origin &&
            sessions.sessionIdentityGeneration() == generation

        // Android can serialize manifest broadcasts to this process until finish(). Only keep
        // the broadcast open for the handoff, so an unrelated action can run during a slow POST.
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!authenticated || ownerId == null || origin == null || sessionIdentity == null) {
                    logs.warn(NotificationActionWorker.TAG, "Notification action has no matching signed-in owner")
                    return@launch
                }
                val work = NotificationActionWorker.request(
                    BoundUploadSession(origin, ownerId), sessionIdentity, deviceId, request
                )
                WorkManager.getInstance(context).enqueue(work).result.get(5, TimeUnit.SECONDS)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val reason = (failure.cause ?: failure).javaClass.simpleName
                logs.warn(NotificationActionWorker.TAG, "Notification handoff not confirmed ($reason)")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val EXTRA_ACTION = "com.pim.app.extra.ACTION"
        const val EXTRA_RISK_LEVEL = "com.pim.app.extra.RISK_LEVEL"
        const val EXTRA_CONFIRMATION_ID = "com.pim.app.extra.CONFIRMATION_ID"
        const val EXTRA_RELATED_OBJECT_TYPE = "com.pim.app.extra.RELATED_OBJECT_TYPE"
        const val EXTRA_RELATED_OBJECT_ID = "com.pim.app.extra.RELATED_OBJECT_ID"
        const val EXTRA_ONLINE = "com.pim.app.extra.ONLINE"
        const val EXTRA_DEVICE_ID = "com.pim.app.extra.DEVICE_ID"

        private fun notificationDeviceId(intent: Intent): String =
            intent.getStringExtra(EXTRA_DEVICE_ID)
                ?.takeIf { it.isNotBlank() }
                ?: "android-companion"
    }
}
