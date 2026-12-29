package com.pim.app.notifications

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Keeps notification-open authority in app-private storage instead of trusting exported Activity extras. */
@Singleton
class NotificationOpenTokenStore @Inject constructor(
    @ApplicationContext context: Context
) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun issue(notificationId: String): String {
        val token = UUID.randomUUID().toString()
        preferences.edit().putString(notificationId, token).apply()
        return token
    }

    @Synchronized
    fun consume(token: String): String? {
        val notificationId = preferences.all.entries
            .firstOrNull { (_, value) -> value == token }
            ?.key
            ?: return null
        preferences.edit().remove(notificationId).apply()
        return notificationId
    }

    @Synchronized
    fun remove(notificationId: String) {
        preferences.edit().remove(notificationId).apply()
    }

    @Synchronized
    fun clear() {
        preferences.edit().clear().apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "q06-notification-open-authority"
    }
}
