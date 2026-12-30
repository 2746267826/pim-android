package com.pim.app.notifications

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.pim.app.BuildConfig

object NotificationFirebaseBootstrap {
    fun isClientConfigured(context: Context): Boolean =
        FirebaseApp.getApps(context).isNotEmpty() ||
            (BuildConfig.FCM_API_KEY.isNotBlank() &&
                BuildConfig.FCM_APPLICATION_ID.isNotBlank() &&
                BuildConfig.FCM_SENDER_ID.isNotBlank() &&
                BuildConfig.FCM_PROJECT_ID.isNotBlank())

    fun ensureInitialized(context: Context): Boolean {
        if (FirebaseApp.getApps(context).isNotEmpty()) return true
        if (!isClientConfigured(context)) return false

        return runCatching {
            FirebaseApp.initializeApp(
                context,
                FirebaseOptions.Builder()
                    .setApiKey(BuildConfig.FCM_API_KEY)
                    .setApplicationId(BuildConfig.FCM_APPLICATION_ID)
                    .setGcmSenderId(BuildConfig.FCM_SENDER_ID)
                    .setProjectId(BuildConfig.FCM_PROJECT_ID)
                    .build()
            ) != null
        }.getOrDefault(false)
    }
}
