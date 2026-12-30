package com.pim.app.ui.theme

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlin.math.roundToInt
import kotlin.math.min

internal data class PimMotionSettings(
    val enabled: Boolean,
    val durationScale: Float,
) {
    val panelDurationMillis: Int
        get() = (PANEL_DURATION_MILLIS * durationScale).roundToInt().coerceIn(1, MAX_DURATION_MILLIS)

    companion object {
        private const val PANEL_DURATION_MILLIS = 180
        private const val MAX_DURATION_MILLIS = 1_000
    }
}

internal fun pimMotionSettings(
    animatorDurationScale: Float,
    transitionAnimationScale: Float,
): PimMotionSettings {
    val animatorScale = animatorDurationScale.takeIf { it.isFinite() && it >= 0f } ?: 1f
    val transitionScale = transitionAnimationScale.takeIf { it.isFinite() && it >= 0f } ?: 1f
    val scale = min(animatorScale, transitionScale)
    return PimMotionSettings(enabled = scale > 0f, durationScale = scale)
}

internal fun readPimMotionSettings(contentResolver: ContentResolver): PimMotionSettings =
    pimMotionSettings(
        animatorDurationScale = readGlobalScale(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE),
        transitionAnimationScale = readGlobalScale(contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE),
    )

@Composable
internal fun rememberPimMotionSettings(): PimMotionSettings {
    val resolver = LocalContext.current.contentResolver
    var settings by remember(resolver) { mutableStateOf(readPimMotionSettings(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                settings = readPimMotionSettings(resolver)
            }
        }
        val animatorUri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        val transitionUri = Settings.Global.getUriFor(Settings.Global.TRANSITION_ANIMATION_SCALE)
        resolver.registerContentObserver(animatorUri, false, observer)
        resolver.registerContentObserver(transitionUri, false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return settings
}

private fun readGlobalScale(contentResolver: ContentResolver, name: String): Float =
    runCatching { Settings.Global.getFloat(contentResolver, name) }.getOrDefault(1f)
