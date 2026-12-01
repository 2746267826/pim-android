package com.pim.app.ui.theme

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

enum class AppearanceMode {
    FollowSystem,
    Light,
    Dark,
}

/**
 * Per-device appearance choice. AppCompat's night mode keeps Compose, window resources and
 * the offline editor on the same effective configuration; the preference itself never leaves
 * this device.
 */
@Singleton
class AppearancePreference @Inject constructor(@ApplicationContext private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val mutableMode = MutableStateFlow(read())
    val mode: StateFlow<AppearanceMode> = mutableMode.asStateFlow()
    private val mutableSaveError = MutableStateFlow<String?>(null)
    val saveError: StateFlow<String?> = mutableSaveError.asStateFlow()
    internal var persistMode: (AppearanceMode) -> Boolean = { mode ->
        runCatching { prefs.edit().putString(KEY_MODE, mode.name).commit() }.getOrDefault(false)
    }

    @Synchronized
    fun select(mode: AppearanceMode): Boolean {
        mutableSaveError.value = null
        mutableMode.value = mode
        AppCompatDelegate.setDefaultNightMode(mode.toNightMode())
        if (runCatching { persistMode(mode) }.getOrDefault(false)) return true
        // Keep the visible choice for this session, but say plainly that it was not saved.
        mutableMode.value = mode
        Timber.e("外观偏好写入失败：%s", mode.name)
        mutableSaveError.value = "外观偏好无法写入本机设置。当前显示已保留，请重试。"
        return false
    }

    private fun read(): AppearanceMode = readStoredMode(context)

    companion object {
        private const val PREFS_NAME = "pim_appearance"
        private const val KEY_MODE = "mode"

        /**
         * Startup and the in-process singleton share one fallback rule. A missing key, an
         * unknown name, a value stored under another type or an unreadable store all mean
         * FollowSystem; no preference failure may block the first screen.
         */
        private fun readStoredMode(context: Context): AppearanceMode = runCatching {
            val stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MODE, null)
                ?: return@runCatching AppearanceMode.FollowSystem
            AppearanceMode.valueOf(stored)
        }.getOrDefault(AppearanceMode.FollowSystem)

        fun applyAtStartup(context: Context) {
            AppCompatDelegate.setDefaultNightMode(readStoredMode(context).toNightMode())
        }
    }
}

internal fun AppearanceMode.toNightMode(): Int = when (this) {
    AppearanceMode.FollowSystem -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    AppearanceMode.Light -> AppCompatDelegate.MODE_NIGHT_NO
    AppearanceMode.Dark -> AppCompatDelegate.MODE_NIGHT_YES
}
