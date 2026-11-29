package com.pim.app.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.platform.LocalView
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat

/**
 * Resolves the effective theme from the persisted choice and the live system configuration.
 * FollowSystem is reactive: rotating, changing the system theme or returning from settings
 * updates the composition without recreating note contents.
 */
@Composable
fun PimAppTheme(
    appearance: AppearanceMode = AppearanceMode.FollowSystem,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (appearance) {
        AppearanceMode.FollowSystem -> systemDark
        AppearanceMode.Light -> false
        AppearanceMode.Dark -> true
    }
    PimTheme(darkTheme = dark) {
        PimSystemBars()
        content()
    }
}

@Composable
fun PimSystemBars() {
    val view = LocalView.current
    val activity = view.context.findActivity()
    val background = MaterialTheme.colorScheme.background
    val backgroundDark = background.luminance() < 0.5f
    DisposableEffect(view, backgroundDark) {
        if (activity != null) {
            val color = background.toArgb()
            activity.window.statusBarColor = color
            activity.window.navigationBarColor = color
            WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
                isAppearanceLightStatusBars = !backgroundDark
                isAppearanceLightNavigationBars = !backgroundDark
            }
        }
        onDispose { }
    }
}

private tailrec fun Context?.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
