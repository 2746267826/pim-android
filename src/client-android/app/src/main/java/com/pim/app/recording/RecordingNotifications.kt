package com.pim.app.recording

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.pim.app.MainActivity
import com.pim.app.notes.NativeNotesActivity

internal object RecordingNotifications {
    const val ID = 8201
    internal const val CHANNEL = "pim_recording_v1"
    const val PROBE_ACTIVITY = "com.pim.app.recording.RecordingProbeActivity"

    fun createChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "录音状态", NotificationManager.IMPORTANCE_LOW).apply {
                description = "用户主动开始的录音、暂停及中断状态"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
    }

    fun build(
        context: Context,
        state: RecordingState,
        interrupted: Boolean = false,
        resumed: Boolean = false,
    ): Notification {
        val session = state.session
        val autoResumed = resumed || state.autoResumed
        val title = when {
            session == null -> if (interrupted) "录音已中断" else "正在准备录音"
            session.phase == RecordingPhase.Interrupted && session.canContinue -> "录音已中断"
            session.phase == RecordingPhase.Interrupted -> "录音无法继续"
            session.phase == RecordingPhase.Paused && session.problem != null -> "录音无法继续"
            session.phase == RecordingPhase.Paused -> "录音已暂停"
            session.phase == RecordingPhase.Recording && session.problem != null -> "录音无法继续"
            autoResumed -> "已自动续接"
            session.phase == RecordingPhase.Recording -> "正在录音"
            session.phase == RecordingPhase.Completed -> "录音已保存"
            else -> "正在准备录音"
        }
        val interruptedTarget = session?.takeIf { it.canContinue }
        val activeSession = session?.takeIf { it.active && it.problem == null }
        val problem = state.problem ?: session?.problem
        val text = when {
            session?.phase == RecordingPhase.Interrupted && session.canContinue ->
                (problem ?: RecordingProblem.Input).message + "。可继续本次录音，仍沿用原录音编号"
            session?.phase == RecordingPhase.Interrupted ->
                (problem ?: RecordingProblem.Damaged).message + "。原始文件已保留，不会阻塞后续补录或结束本篇"
            session != null && session.problem != null ->
                session.problem.message + "。原始文件已保留，音频控制已停止"
            else -> "内部第 ${session?.currentSegment ?: 1} 段 · ${recordingDuration(session?.durationMillis ?: 0)} · 仅本机保存"
        }
        val publicText = "${recordingDuration(session?.durationMillis ?: 0)} · 内部第 ${session?.currentSegment ?: 1} 段"
        val publicVersion = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(publicText)
            .build()
        fun standard(): Notification {
            val builder = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(title).setContentText(text)
                .setContentIntent(PendingIntent.getActivity(context, 82010, openIntent(context, session?.noteId), FLAGS))
                .setOnlyAlertOnce(true)
                .setOngoing(activeSession != null || (session == null && !interrupted))
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
            if (activeSession != null) {
                actions(context, activeSession).forEach { (label, intent) -> builder.addAction(0, label, intent) }
            } else if (interruptedTarget != null) {
                builder.addAction(0, "继续本次录音", PendingIntent.getForegroundService(
                    context,
                    82013,
                    RecordingController.intent(
                        context,
                        RecordingController.CONTINUE,
                        interruptedTarget.id,
                        interruptedTarget.noteId,
                    ),
                    FLAGS,
                ))
            }
            return builder.build()
        }
        val promotedSession = activeSession
        val promotedAvailable = if (promotedSession != null && Build.VERSION.SDK_INT >= 36) {
            RecordingLiveUpdateCapability.isAvailable(context)
        } else false
        return if (promotedAvailable && promotedSession != null) {
            promotedOrFallback(
                promoted = { buildPromoted(context, promotedSession, title, text, publicVersion) },
                fallback = { standard() },
            )
        } else standard()
    }

    @SuppressLint("NewApi")
    private fun buildPromoted(
        context: Context,
        session: RecordingSession,
        title: String,
        text: String,
        publicVersion: Notification,
    ): Notification {
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title).setContentText(text)
            .setContentIntent(PendingIntent.getActivity(context, 82010, openIntent(context, session.noteId), FLAGS))
            .setOnlyAlertOnce(true).setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
        actions(context, session).forEach { (label, intent) ->
            builder.addAction(Notification.Action.Builder(null, label, intent).build())
        }
        builder.setRequestPromotedOngoing(true)
        builder.setShortCriticalText("${session.currentSegment}段")
        return builder.build()
    }

    internal inline fun <T> promotedOrFallback(promoted: () -> T, fallback: () -> T): T = try {
        promoted()
    } catch (_: Exception) {
        fallback()
    } catch (_: LinkageError) {
        fallback()
    }

    private fun actions(context: Context, session: RecordingSession): List<Pair<String, PendingIntent>> {
        val paused = session.phase == RecordingPhase.Paused
        val action = if (paused) RecordingController.RESUME else RecordingController.PAUSE
        return listOf(
            (if (paused) "继续" else "暂停") to PendingIntent.getService(
                context, 82011, RecordingController.intent(context, action, session.id), FLAGS),
            "结束录音" to PendingIntent.getService(
                context, 82012, RecordingController.intent(context, RecordingController.FINISH, session.id), FLAGS),
        )
    }

    fun openIntent(context: Context, noteId: String? = null): Intent {
        if (noteId != null) return NativeNotesActivity.intent(context, noteId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val probe = ComponentName(context.packageName, PROBE_ACTIVITY)
        val exists = runCatching { context.packageManager.getActivityInfo(probe, 0) }.isSuccess
        return (if (exists) Intent().setComponent(probe) else Intent(context, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
}
