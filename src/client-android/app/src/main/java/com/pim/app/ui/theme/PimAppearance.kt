package com.pim.app.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * Resolves the effective theme from the persisted choice and the live system configuration.
 * FollowSystem is reactive: the system theme, a manual choice or a return from another screen
 * updates the composition without replacing note contents.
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
    val view = LocalView.current
    val lastAppearance = remember { mutableStateOf(appearance) }
    LaunchedEffect(appearance) {
        if (lastAppearance.value == appearance) return@LaunchedEffect
        lastAppearance.value = appearance
        // AppCompat updates the Activity Resources for a manual choice, but with
        // configChanges="uiMode" it does not dispatch that change to the view tree. Refresh
        // Compose's configuration so returning to FollowSystem does not keep a stale dark
        // override from the previous manual choice.
        view.dispatchConfigurationChanged(view.context.resources.configuration)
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
    val lightIcons = background.luminance() >= 0.5f
    DisposableEffect(view, background, lightIcons) {
        if (activity != null) applySystemBars(activity, background.toArgb(), lightIcons)
        onDispose { }
    }
}

/**
 * The window theme already carries the same colors for the configuration it was created with.
 * Writing only when a value differs keeps follow-system startup free of window/insets traffic
 * and limits runtime writes to a real manual appearance change.
 */
private fun applySystemBars(activity: Activity, color: Int, lightIcons: Boolean) {
    val window = activity.window
    if (window.statusBarColor != color) window.statusBarColor = color
    if (window.navigationBarColor != color) window.navigationBarColor = color
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    if (controller.isAppearanceLightStatusBars != lightIcons) {
        controller.isAppearanceLightStatusBars = lightIcons
    }
    if (controller.isAppearanceLightNavigationBars != lightIcons) {
        controller.isAppearanceLightNavigationBars = lightIcons
    }
}

private tailrec fun Context?.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
