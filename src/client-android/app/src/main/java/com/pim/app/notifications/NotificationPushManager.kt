package com.pim.app.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.pim.app.MainActivity
import com.pim.app.R
import com.pim.app.mobile.sync.DeviceIdentityProvider
import com.pim.core.auth.AuthSessionStore
import com.pim.core.contract.CreateNotificationSubscriptionRequest
import com.pim.core.contract.NotificationDto
import com.pim.core.contract.RevokeCurrentNotificationSubscriptionRequest
import com.pim.core.contract.UpdateNotificationPreferencesRequest
import com.pim.core.network.ApiClientProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import retrofit2.HttpException

sealed class NotificationSubscriptionSyncResult {
    data object Synced : NotificationSubscriptionSyncResult()
    data class Informational(val message: String) : NotificationSubscriptionSyncResult()
    data class RetryableFailure(val message: String) : NotificationSubscriptionSyncResult()
}

/** This records the Android framework call outcome, not proof of rendering or human visibility. */
internal enum class NotificationSystemPostOutcome {
    SESSION_UNAVAILABLE,
    IN_APP_NOTE_UPDATE_QUEUED,
    ACCEPTED_BY_ANDROID_FRAMEWORK,
    SYSTEM_PERMISSION_BLOCKED,
    DEVICE_POLICY_BLOCKED,
    UNSUPPORTED_CATEGORY,
    SILENT_UPDATE_WITHOUT_VISIBLE_NOTIFICATION
}

@Singleton
class NotificationPushManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessions: AuthSessionStore,
    private val devices: DeviceIdentityProvider,
    private val clients: ApiClientProvider,
    private val foregroundRouter: NotificationForegroundRouter,
    private val openTokens: NotificationOpenTokenStore
) {
    suspend fun syncCurrentSubscription(): NotificationSubscriptionSyncResult {
        if (sessions.snapshot().tokens == null) {
            return NotificationSubscriptionSyncResult.Informational("登录后可启用本设备通知。")
        }
        val deviceId = devices.current().deviceId
        return try {
            val api = clients.apiService()
            val preferences = api.getNotificationPreferences(deviceId).data
                ?: return NotificationSubscriptionSyncResult.RetryableFailure(
                    "无法读取当前设备的通知设置。"
                )
            val permissionGranted = hasSystemPermission()
            val firebaseClientConfigured = preferences.pushEnabled && permissionGranted &&
                NotificationFirebaseBootstrap.ensureInitialized(context) &&
                FirebaseApp.getApps(context).isNotEmpty()
            when (
                notificationSubscriptionSyncAction(
                    pushEnabled = preferences.pushEnabled,
                    systemPermissionGranted = permissionGranted,
                    firebaseClientConfigured = firebaseClientConfigured
                )
            ) {
                NotificationSubscriptionSyncAction.REVOKE_AND_FINISH -> {
                    revokeSubscription(api, deviceId)
                    updateSystemPermissionIfChanged(api, deviceId, preferences, permissionGranted)
                    cancelAllLocalNotifications()
                    NotificationSubscriptionSyncResult.Synced
                }
                NotificationSubscriptionSyncAction.REVOKE_UNCONFIGURED_CLIENT_PRESERVING_PREFERENCE -> {
                    revokeSubscription(api, deviceId)
                    updateSystemPermissionIfChanged(api, deviceId, preferences, permissionGranted)
                    cancelAllLocalNotifications()
                    NotificationSubscriptionSyncResult.Informational(
                        "Firebase 客户端尚未配置，FCM 订阅不可用；已保留服务器上的本设备通知偏好。"
                    )
                }
                NotificationSubscriptionSyncAction.REGISTER_FCM -> {
                    val token = FirebaseMessaging.getInstance().token.awaitResult()
                    api.upsertNotificationSubscription(
                        CreateNotificationSubscriptionRequest(
                            channel = "FCM",
                            deviceId = deviceId,
                            endpoint = token
                        )
                    )
                    updateSystemPermissionIfChanged(api, deviceId, preferences, permissionGranted)
                    NotificationSubscriptionSyncResult.Synced
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val message = if (failure is HttpException) {
                "通知服务暂时不可用（HTTP " + failure.code() + "）。"
            } else {
                "通知服务暂时不可用。"
            }
            NotificationSubscriptionSyncResult.RetryableFailure(message)
        }
    }

    suspend fun setPushEnabled(
        enabled: Boolean,
        systemPermissionGranted: Boolean
    ): NotificationSubscriptionSyncResult {
        if (sessions.snapshot().tokens == null) {
            return NotificationSubscriptionSyncResult.Informational("请先登录后修改本设备通知设置。")
        }
        val deviceId = devices.current().deviceId
        return try {
            val api = clients.apiService()
            if (enabled && systemPermissionGranted) {
                if (!NotificationFirebaseBootstrap.ensureInitialized(context) ||
                    FirebaseApp.getApps(context).isEmpty()
                ) return NotificationSubscriptionSyncResult.Informational(
                    "Firebase 客户端尚未配置，FCM 推送暂不可用。"
                )

                val token = FirebaseMessaging.getInstance().token.awaitResult()
                api.upsertNotificationSubscription(
                    CreateNotificationSubscriptionRequest(
                        channel = "FCM",
                        deviceId = deviceId,
                        endpoint = token
                    )
                )
                api.updateNotificationPreferences(
                    deviceId,
                    UpdateNotificationPreferencesRequest(
                        pushEnabled = true,
                        systemPermissionGranted = true
                    )
                )
            } else {
                val revokeFailure = runCatching { revokeSubscription(api, deviceId) }.exceptionOrNull()
                api.updateNotificationPreferences(
                    deviceId,
                    UpdateNotificationPreferencesRequest(
                        pushEnabled = enabled,
                        systemPermissionGranted = systemPermissionGranted
                    )
                )
                cancelAllLocalNotifications()
                if (revokeFailure != null) {
                    return NotificationSubscriptionSyncResult.Informational(
                        "本设备通知设置已保存，旧推送订阅撤销将在服务恢复后重试。"
                    )
                }
            }
            NotificationSubscriptionSyncResult.Synced
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val message = if (failure is HttpException) {
                "通知设置保存失败（HTTP " + failure.code() + "）。"
            } else {
                "通知设置保存失败，请检查网络后重试。"
            }
            NotificationSubscriptionSyncResult.RetryableFailure(message)
        }
    }

    suspend fun revokeCurrentSubscription(): Boolean {
        if (sessions.snapshot().tokens == null) {
            cancelAllLocalNotifications()
            return true
        }
        val deviceId = devices.current().deviceId
        return try {
            val response = clients.apiService().revokeCurrentNotificationSubscription(
                RevokeCurrentNotificationSubscriptionRequest(deviceId = deviceId)
            )
            response.data != null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            cancelAllLocalNotifications()
        }
    }

    suspend fun dismiss(notificationId: String) {
        if (sessions.snapshot().tokens != null) {
            clients.apiService().dismissNotification(notificationId, devices.current().deviceId)
        }
        cancelLocalNotification(notificationId)
    }

    internal suspend fun receive(
        notificationId: String,
        silentUpdate: Boolean
    ): NotificationSystemPostOutcome {
        if (notificationId.isBlank()) {
            return NotificationSystemPostOutcome.SESSION_UNAVAILABLE
        }
        if (sessions.snapshot().tokens == null) {
            cancelLocalNotification(notificationId)
            return NotificationSystemPostOutcome.SESSION_UNAVAILABLE
        }
        val deviceId = devices.current().deviceId
        val api = clients.apiService()
        val notification = api.getNotification(notificationId, deviceId).data
        if (notification == null || !notificationMatchesRequestedId(notificationId, notification)) {
            cancelLocalNotification(notificationId)
            return NotificationSystemPostOutcome.DEVICE_POLICY_BLOCKED
        }
        if (notification.isInvalidated == true || notification.isDismissed == true ||
            notification.isRead || notification.isDeviceSuppressed == true
        ) {
            cancelLocalNotification(notificationId)
            return NotificationSystemPostOutcome.DEVICE_POLICY_BLOCKED
        }
        val preferences = api.getNotificationPreferences(deviceId).data
        val categoryKey = notification.categoryKey ?: notification.type
        if (preferences == null) {
            return NotificationSystemPostOutcome.DEVICE_POLICY_BLOCKED
        }
        if (foregroundRouter.routeToActiveNote(notification, preferences)) {
            return NotificationSystemPostOutcome.IN_APP_NOTE_UPDATE_QUEUED
        }
        if (!hasSystemPermission()) {
            if (preferences.systemPermissionGranted != false) {
                api.updateNotificationPreferences(
                    deviceId,
                    UpdateNotificationPreferencesRequest(systemPermissionGranted = false)
                )
            }
            if (preferences.pushEnabled) revokeSubscription(api, deviceId)
            cancelAllLocalNotifications()
            return NotificationSystemPostOutcome.SYSTEM_PERMISSION_BLOCKED
        }
        if (!preferences.pushEnabled || preferences.systemPermissionGranted == false ||
            !NotificationPreferencePolicy.categoryEnabled(preferences, categoryKey)
        ) {
            cancelLocalNotification(notificationId)
            return NotificationSystemPostOutcome.DEVICE_POLICY_BLOCKED
        }
        val outcome = post(notification, silentUpdate)
        if (outcome.shouldEnqueueLocalPostAcceptedReceipt()) {
            NotificationLocalPostAcceptedWorker.enqueue(context, notification.id)
        }
        return outcome
    }

    suspend fun open(notificationId: String, openToken: String? = null): NotificationDto? {
        if (sessions.snapshot().tokens == null) return null
        val api = clients.apiService()
        val deviceId = devices.current().deviceId
        suspend fun readDetail(): NotificationDto? {
            val notification = api.getNotification(notificationId, deviceId).data ?: return null
            if (!notificationMatchesRequestedId(notificationId, notification)) return null
            if (notification.isInvalidated == true || notification.isDismissed == true ||
                notification.isDeviceSuppressed == true
            ) return null
            return notification
        }

        val notification = if (openToken == null) {
            val detail = readDetail() ?: return null
            NotificationOpenReceiptWorker.enqueue(context, notificationId)
            detail
        } else {
            consumeNotificationOpenTokenAfterSuccessfulOpen(
                openTokens = openTokens,
                token = openToken,
                notificationId = notificationId,
                readDetail = ::readDetail,
                enqueueReceipt = { NotificationOpenReceiptWorker.enqueue(context, notificationId) }
            ) ?: return null
        }
        cancelLocalNotification(notificationId)
        return notification
    }

    suspend fun recordOpened(notificationId: String) {
        if (sessions.snapshot().tokens == null) return
        val deviceId = devices.current().deviceId
        val api = clients.apiService()
        api.markNotificationClicked(notificationId, deviceId)
        api.markNotificationRead(notificationId)
    }

    internal suspend fun recordLocalPostAccepted(notificationId: String) {
        if (sessions.snapshot().tokens == null) return
        clients.apiService().markNotificationLocalPostAccepted(
            notificationId,
            devices.current().deviceId
        )
    }

    suspend fun reconcileVisibleNotifications() {
        if (sessions.snapshot().tokens == null) {
            cancelAllLocalNotifications()
            return
        }
        val deviceId = devices.current().deviceId
        val preferences = clients.apiService().getNotificationPreferences(deviceId).data
        if (preferences == null || !preferences.pushEnabled ||
            preferences.systemPermissionGranted == false || !hasSystemPermission()
        ) {
            cancelAllLocalNotifications()
            return
        }
        val active = context.getSystemService(NotificationManager::class.java)
            ?.activeNotifications.orEmpty()
            .mapNotNull { it.tag?.takeIf { tag -> tag.startsWith(NOTIFICATION_TAG_PREFIX) } }
            .map { it.removePrefix(NOTIFICATION_TAG_PREFIX) }
            .distinct()
        for (notificationId in active) {
            try {
                val notification = clients.apiService().getNotification(notificationId, deviceId).data
                if (notification == null || !notificationMatchesRequestedId(notificationId, notification) ||
                    notification.isRead ||
                    notification.isInvalidated == true || notification.isDismissed == true ||
                    notification.isDeviceSuppressed == true ||
                    !NotificationPreferencePolicy.categoryEnabled(
                        preferences,
                        notification.categoryKey ?: notification.type
                    )
                ) cancelLocalNotification(notificationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the existing system notification while the API is unreachable.
            }
        }
    }

    private suspend fun revokeSubscription(
        api: com.pim.core.network.ApiService,
        deviceId: String
    ) {
        api.revokeCurrentNotificationSubscription(
            RevokeCurrentNotificationSubscriptionRequest(deviceId = deviceId)
        )
    }

    private suspend fun updateSystemPermissionIfChanged(
        api: com.pim.core.network.ApiService,
        deviceId: String,
        preferences: com.pim.core.contract.NotificationPreferenceDto,
        permissionGranted: Boolean
    ) {
        if (preferences.systemPermissionGranted != permissionGranted) {
            api.updateNotificationPreferences(
                deviceId,
                UpdateNotificationPreferencesRequest(systemPermissionGranted = permissionGranted)
            )
        }
    }

    private fun post(
        notification: NotificationDto,
        silentUpdate: Boolean
    ): NotificationSystemPostOutcome {
        if (!hasSystemPermission()) {
            cancelLocalNotification(notification.id)
            return NotificationSystemPostOutcome.SYSTEM_PERMISSION_BLOCKED
        }
        val presentation = NotificationPushPresentationPolicy.from(notification)
            ?: run {
                cancelLocalNotification(notification.id)
                return NotificationSystemPostOutcome.UNSUPPORTED_CATEGORY
            }
        val manager = NotificationManagerCompat.from(context)
        val tag = notificationTag(notification.id)
        val alreadyVisible = context.getSystemService(NotificationManager::class.java)
            ?.activeNotifications
            ?.any { it.tag == tag } == true
        if (silentUpdate && !alreadyVisible) {
            return NotificationSystemPostOutcome.SILENT_UPDATE_WITHOUT_VISIBLE_NOTIFICATION
        }
        ensureNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            cancelLocalNotification(notification.id)
            return NotificationSystemPostOutcome.SYSTEM_PERMISSION_BLOCKED
        }

        val openIntent = android.content.Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_NOTIFICATION_OPEN_TOKEN, openTokens.issue(notification.id))
            data = android.net.Uri.parse("pim-notification://open/${notification.id}")
            flags = android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val openPendingIntent = android.app.PendingIntent.getActivity(
            context,
            notification.id.hashCode(),
            openIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val dismissIntent = android.content.Intent(context, NotificationDismissReceiver::class.java).apply {
            putExtra(NotificationDismissReceiver.EXTRA_NOTIFICATION_ID, notification.id)
            data = android.net.Uri.parse("pim-notification://dismiss/${notification.id}")
        }
        val dismissPendingIntent = android.app.PendingIntent.getBroadcast(
            context,
            notification.id.hashCode(),
            dismissIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_quick_note)
            .setContentTitle(presentation.title)
            .setContentText(presentation.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(presentation.body))
            .setContentIntent(openPendingIntent)
            .setDeleteIntent(dismissPendingIntent)
            // The Activity removes the notification after authenticated click/read receipts.
            // Auto-cancel could race the delete intent and falsely record a device dismissal.
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        return try {
            manager.notify(tag, NOTIFICATION_ID, builder.build())
            // A normal return means the framework accepted the post request. Android does not expose
            // a reliable callback proving that the item rendered or that a person saw it.
            NotificationSystemPostOutcome.ACCEPTED_BY_ANDROID_FRAMEWORK
        } catch (_: SecurityException) {
            cancelLocalNotification(notification.id)
            NotificationSystemPostOutcome.SYSTEM_PERMISSION_BLOCKED
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "PIM 通知", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "PIM 笔记处理、上传、日程和任务通知"
            }
        )
    }

    private fun hasSystemPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun cancelLocalNotification(notificationId: String) {
        openTokens.remove(notificationId)
        runCatching {
            NotificationManagerCompat.from(context).cancel(notificationTag(notificationId), NOTIFICATION_ID)
        }
    }

    fun cancelAllLocalNotifications() {
        openTokens.clear()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val active = runCatching { manager.activeNotifications }.getOrNull()
            ?: return
        active
            .mapNotNull { it.tag?.takeIf { tag -> tag.startsWith(NOTIFICATION_TAG_PREFIX) } }
            .forEach { tag ->
                runCatching { manager.cancel(tag, NOTIFICATION_ID) }
            }
    }

    private fun notificationTag(notificationId: String) = "$NOTIFICATION_TAG_PREFIX$notificationId"

    private suspend fun <T> Task<T>.awaitResult(): T =
        suspendCancellableCoroutine { continuation ->
            addOnCompleteListener { task ->
                if (!continuation.isActive) return@addOnCompleteListener
                if (task.isSuccessful) continuation.resume(task.result)
                else continuation.resumeWithException(
                    task.exception ?: IllegalStateException("FCM token request failed")
                )
            }
        }

    companion object {
        private const val CHANNEL_ID = "pim-notifications"
        private const val NOTIFICATION_TAG_PREFIX = "pim-notification:"
        private const val NOTIFICATION_ID = 1
    }
}
