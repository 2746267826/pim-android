package com.pim.app.recording

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

internal const val RECORDING_MICROPHONE_ISSUE_CODE = "recording-microphone-missing"
internal const val RECORDING_NOTIFICATION_PERMISSION_ISSUE_CODE = "recording-notification-permission-missing"
internal const val RECORDING_NOTIFICATIONS_DISABLED_ISSUE_CODE = "recording-notifications-disabled"
internal const val RECORDING_CHANNEL_DISABLED_ISSUE_CODE = "recording-channel-disabled"

enum class RecordingPermissionSetting {
    AppSettings,
    NotificationSettings,
    RecordingChannelSettings,
}

data class RecordingPermissions(
    val microphoneGranted: Boolean = true,
    val notificationPermissionGranted: Boolean = true,
    val notificationsEnabled: Boolean = true,
    val channelEnabled: Boolean = true,
    val notificationPermissionRequired: Boolean = true,
) {
    val canStart: Boolean
        get() = microphoneGranted && notificationsReady

    val notificationsReady: Boolean
        get() = (!notificationPermissionRequired || notificationPermissionGranted) &&
            notificationsEnabled && channelEnabled

    val canRequest: Boolean
        get() = !microphoneGranted || (notificationPermissionRequired && !notificationPermissionGranted)

    val requestActionLabel: String?
        get() = when {
            !canRequest -> null
            !microphoneGranted && notificationPermissionRequired && !notificationPermissionGranted -> "允许麦克风和使用通知"
            !microphoneGranted -> "允许麦克风"
            else -> "允许使用通知"
        }

    val missingLabels: List<String>
        get() = buildList {
            if (!microphoneGranted) add("麦克风权限")
            if (notificationPermissionRequired && !notificationPermissionGranted) add("通知权限")
            if (!notificationsEnabled) add("系统通知总开关")
            if (!channelEnabled) add("录音状态通知渠道")
        }

    val message: String
        get() = "还不能开始录音：" +
            (missingLabels.ifEmpty { listOf("录音权限授权未完成") }).joinToString("、") + "。" +
            "笔记仍保存在本机；完成授权或打开设置后，回到这里再点「开始录音」。"

    fun runtimePermissionsToRequest(sdkInt: Int): Array<String> = buildList {
        if (!microphoneGranted) add(Manifest.permission.RECORD_AUDIO)
        if (sdkInt >= 33 && !notificationPermissionGranted) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    fun startProblem(): RecordingProblem? = when {
        !microphoneGranted -> RecordingProblem.Permission
        (notificationPermissionRequired && !notificationPermissionGranted) || !notificationsEnabled -> RecordingProblem.Notifications
        !channelEnabled -> RecordingProblem.NotificationChannel
        else -> null
    }
}

internal fun RecordingPermissionSetting.createIntent(context: Context): Intent = when (this) {
    RecordingPermissionSetting.AppSettings ->
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    RecordingPermissionSetting.NotificationSettings ->
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    RecordingPermissionSetting.RecordingChannelSettings ->
        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, RecordingNotifications.CHANNEL)
}

internal object RecordingPermissionsInspector {
    fun inspect(context: Context): RecordingPermissions {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = manager?.getNotificationChannel(RecordingNotifications.CHANNEL)
        return RecordingPermissions(
            microphoneGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED,
            notificationPermissionGranted = Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED,
            notificationsEnabled = manager?.areNotificationsEnabled() ?: false,
            channelEnabled = manager != null && (channel == null ||
                channel.importance != NotificationManager.IMPORTANCE_NONE),
            notificationPermissionRequired = Build.VERSION.SDK_INT >= 33,
        )
    }
}
