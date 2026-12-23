package com.pim.app.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.pim.app.notes.NativeNotesActivity
import com.pim.app.notes.NoteUploadJob
import com.pim.app.notes.NoteUploadPhase
import com.pim.app.notes.NoteUploadStore
import com.pim.core.network.BoundUploadSession

internal fun NoteUploadJob.requiresManualAttention(): Boolean =
    phase in setOf(NoteUploadPhase.NeedsLogin, NoteUploadPhase.Failed, NoteUploadPhase.Conflict)

internal fun uploadAttentionCount(jobs: List<NoteUploadJob>): Int = jobs.count { it.requiresManualAttention() }

internal fun shouldPublishUploadAttention(isAppVisible: Boolean, notificationAlreadyActive: Boolean): Boolean =
    !isAppVisible || notificationAlreadyActive

internal fun hasHiddenManualAttentionJobs(
    jobs: List<NoteUploadJob>,
    currentBinding: BoundUploadSession?,
): Boolean = jobs.any { job ->
    job.requiresManualAttention() &&
        (currentBinding == null || job.serverIdentity != currentBinding.serverIdentity || job.ownerId != currentBinding.ownerId)
}

object NoteUploadAttentionNotificationRenderer {
    const val CHANNEL_ID = "pim_note_upload_attention"
    const val NOTIFICATION_ID = 8202
    private const val NOTIFICATION_TAG = "pim-note-upload-attention"
    private const val REQUEST_CODE = 82020
    private val synchronizationLock = Any()

    fun synchronize(
        context: Context,
        isAppVisible: Boolean,
    ) = synchronized(synchronizationLock) {
        val jobs = try { NoteUploadStore.at(context.noBackupFilesDir).jobs() } catch (_: Exception) { return@synchronized }
        val manager = NotificationManagerCompat.from(context)
        val count = uploadAttentionCount(jobs)
        if (count == 0) {
            manager.cancel(NOTIFICATION_TAG, NOTIFICATION_ID)
            return@synchronized
        }

        val alreadyActive = runCatching {
            val platformManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                platformManager.activeNotifications.any { it.tag == NOTIFICATION_TAG && it.id == NOTIFICATION_ID }
        }.getOrDefault(false)
        if (!shouldPublishUploadAttention(isAppVisible, alreadyActive) || !manager.areNotificationsEnabled()) return@synchronized
        manager.notify(NOTIFICATION_TAG, NOTIFICATION_ID, build(context, count))
    }

    fun build(context: Context, count: Int): Notification {
        require(count > 0)
        ensureChannel(context)
        val title = "笔记上传需要处理"
        val detail = if (count == 1) "有 1 项材料上传需要处理" else "有 " + count + " 项材料上传需要处理"
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail + "，点按查看上传记录"))
            .setNumber(count)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openUploadHistoryPendingIntent(context))
            .build()
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "笔记上传提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "汇总需要登录、重试或选择版本的笔记上传记录"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    private fun openUploadHistoryPendingIntent(context: Context): PendingIntent {
        val intent = NativeNotesActivity.intent(context, openUploadHistory = true)
            .setData(Uri.parse("pim-upload-history://all"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getActivity(context, REQUEST_CODE, intent, flags)
    }
}
