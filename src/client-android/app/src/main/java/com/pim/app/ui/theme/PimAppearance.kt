package com.pim.app.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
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
    val backgroundDark = background.luminance() < 0.5f
    DisposableEffect(view, background, backgroundDark) {
        if (activity != null) {
            val color = background.toArgb()
            activity.window.statusBarColor = color
            activity.window.navigationBarColor = color
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activity.window.isNavigationBarContrastEnforced = false
            }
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
