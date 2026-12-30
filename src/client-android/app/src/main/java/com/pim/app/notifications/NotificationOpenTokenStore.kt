package com.pim.app.notifications

import android.content.Context
import android.content.SharedPreferences
import com.pim.core.auth.AndroidSecurePreferencesFactory
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Keeps notification-open authority in app-private storage instead of trusting exported Activity extras. */
@Singleton
class NotificationOpenTokenStore @Inject constructor(
    @ApplicationContext context: Context
) {
    private val preferences: SharedPreferences? = context.applicationContext.let { appContext ->
        appContext.deleteSharedPreferences(LEGACY_PREFERENCES_NAME)
        runCatching { AndroidSecurePreferencesFactory(appContext, PREFERENCES_NAME).open() }
            .getOrNull()
    }

    @Synchronized
    fun issue(notificationId: String): String {
        val token = UUID.randomUUID().toString()
        val key = tokenKey(token)
        val securePreferences = preferences
        if (securePreferences != null) {
            val editor = securePreferences.edit()
            securePreferences.all.forEach { (existingKey, value) ->
                if (existingKey.startsWith(TOKEN_KEY_PREFIX) && value == notificationId) {
                    editor.remove(existingKey)
                }
            }
            check(editor.putString(key, notificationId).commit()) {
                "Notification open authority could not be persisted"
            }
            synchronized(memoryTokens) {
                memoryTokens.entries.removeAll { it.value == notificationId }
            }
        } else {
            synchronized(memoryTokens) {
                memoryTokens.entries.removeAll { it.value == notificationId }
                memoryTokens[key] = notificationId
            }
        }
        return token
    }

    @Synchronized
    fun resolve(token: String): String? {
        val key = tokenKey(token)
        return preferences?.getString(key, null)
            ?: synchronized(memoryTokens) { memoryTokens[key] }
    }

    @Synchronized
    fun consume(token: String): String? {
        val notificationId = resolve(token) ?: return null
        return notificationId.takeIf { consume(token, it) }
    }

    @Synchronized
    fun consume(token: String, expectedNotificationId: String): Boolean {
        val key = tokenKey(token)
        val securePreferences = preferences
        if (securePreferences?.getString(key, null) == expectedNotificationId) {
            return securePreferences.edit().remove(key).commit()
        }
        return synchronized(memoryTokens) {
            if (memoryTokens[key] != expectedNotificationId) return@synchronized false
            memoryTokens.remove(key)
            true
        }
    }

    @Synchronized
    fun remove(notificationId: String) {
        preferences?.let { securePreferences ->
            val editor = securePreferences.edit()
            securePreferences.all.forEach { (key, value) ->
                if (key.startsWith(TOKEN_KEY_PREFIX) && value == notificationId) editor.remove(key)
            }
            editor.commit()
        }
        synchronized(memoryTokens) {
            memoryTokens.entries.removeAll { it.value == notificationId }
        }
    }

    @Synchronized
    fun clear() {
        preferences?.let { securePreferences ->
            val editor = securePreferences.edit()
            securePreferences.all.keys
                .filter { it.startsWith(TOKEN_KEY_PREFIX) }
                .forEach(editor::remove)
            editor.commit()
        }
        synchronized(memoryTokens) { memoryTokens.clear() }
    }

    private companion object {
        const val PREFERENCES_NAME = "q06-notification-open-authority-encrypted"
        const val LEGACY_PREFERENCES_NAME = "q06-notification-open-authority"
        const val TOKEN_KEY_PREFIX = "open-token:"
        val memoryTokens = mutableMapOf<String, String>()

        fun tokenKey(token: String) = TOKEN_KEY_PREFIX + token
    }
}

internal suspend fun <T> consumeNotificationOpenTokenAfterSuccessfulOpen(
    openTokens: NotificationOpenTokenStore,
    token: String,
    notificationId: String,
    readDetail: suspend () -> T?,
    enqueueReceipt: suspend () -> Unit
): T? {
    if (openTokens.resolve(token) != notificationId) return null
    val detail = readDetail() ?: return null
    enqueueReceipt()
    return detail.takeIf { openTokens.consume(token, notificationId) }
}
