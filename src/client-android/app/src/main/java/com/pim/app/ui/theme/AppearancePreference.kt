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
 * Per-device appearance preference. Android uses AppCompat's night mode so both Compose and
 * the View-based offline editor/config resources observe the same effective setting.
 */
@Singleton
class AppearancePreference @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutableMode = MutableStateFlow(read())
    val mode: StateFlow<AppearanceMode> = mutableMode.asStateFlow()
    private var saveError: (() -> Unit)? = null

    fun setSaveErrorHandler(handler: (() -> Unit)?) {
        saveError = handler
    }

    @Synchronized
    fun select(mode: AppearanceMode): Boolean {
        mutableMode.value = mode
        AppCompatDelegate.setDefaultNightMode(mode.toNightMode())
        if (prefs.edit().putString(KEY_MODE, mode.name).commit()) return true
        // Keep the user's visible choice for this session, but say plainly that it was not saved.
        mutableMode.value = mode
        Timber.e("外观偏好写入失败：%s", mode.name)
        saveError?.invoke()
        return false
    }

    private fun read(): AppearanceMode {
        val stored = prefs.getString(KEY_MODE, null) ?: return AppearanceMode.FollowSystem
        return runCatching { AppearanceMode.valueOf(stored) }.getOrDefault(AppearanceMode.FollowSystem)
    }

    companion object {
        private const val PREFS_NAME = "pim_appearance"
        private const val KEY_MODE = "mode"

        fun applyAtStartup(context: Context) {
            val stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MODE, null)
            val mode = stored?.let { runCatching { AppearanceMode.valueOf(it) }.getOrNull() }
                ?: AppearanceMode.FollowSystem
            AppCompatDelegate.setDefaultNightMode(mode.toNightMode())
        }
    }
}

internal fun AppearanceMode.toNightMode(): Int = when (this) {
    AppearanceMode.FollowSystem -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    AppearanceMode.Light -> AppCompatDelegate.MODE_NIGHT_NO
    AppearanceMode.Dark -> AppCompatDelegate.MODE_NIGHT_YES
}
