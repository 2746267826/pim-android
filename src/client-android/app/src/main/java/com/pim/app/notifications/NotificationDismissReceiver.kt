package com.pim.app.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class NotificationDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val notificationId = intent.getStringExtra(EXTRA_NOTIFICATION_ID)
            ?.takeIf(String::isNotBlank) ?: return
        NotificationDismissWorker.enqueue(context, notificationId)
    }

    companion object {
        const val EXTRA_NOTIFICATION_ID = "com.pim.app.extra.NOTIFICATION_ID"
    }
}
