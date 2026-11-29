package com.pim.app.ui.settings

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.view.WindowCompat
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.PimAppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class AppearanceScreenTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun allThreeOptionsAreVisibleAndTheCurrentOneIsSelected() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.FollowSystem) {
                AppearanceScreen(
                    appearance = AppearanceMode.FollowSystem,
                    saveError = null,
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithText("外观").assertIsDisplayed()
        composeRule.onNodeWithTag("appearance-system").assertIsSelected()
        composeRule.onNodeWithTag("appearance-light").assertIsDisplayed()
        composeRule.onNodeWithTag("appearance-dark").assertIsDisplayed()
        composeRule.onNodeWithText("跟随系统").assertIsDisplayed()
        composeRule.onNodeWithText("浅色").assertIsDisplayed()
        composeRule.onNodeWithText("深色").assertIsDisplayed()
    }

    @Test
    fun choosingDarkReportsTheChoiceAndRendersPureBlackBackground() {
        var selected by mutableStateOf(AppearanceMode.FollowSystem)
        var background = Color.Unspecified
        composeRule.setContent {
            PimAppTheme(appearance = selected) {
                val backgroundForTheme = MaterialTheme.colorScheme.background
                SideEffect { background = backgroundForTheme }
                AppearanceScreen(
                    appearance = selected,
                    saveError = null,
                    onSelect = { selected = it },
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithTag("appearance-dark").performClick()
        assertEquals(AppearanceMode.Dark, selected)
        composeRule.onNodeWithTag("appearance-dark").assertIsSelected()
        composeRule.onNodeWithTag("appearance-system").assertIsNotSelected()
        composeRule.runOnIdle {
            assertEquals(Color(0xFF000000), background)
        }
    }

    @Test
    fun storageFailureKeepsCurrentChoiceVisibleAndShowsAnError() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                AppearanceScreen(
                    appearance = AppearanceMode.Dark,
                    saveError = "外观偏好无法写入本机设置。当前显示已保留，请重试。",
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithTag("appearance-dark").assertIsSelected()
        composeRule.onNodeWithText("外观偏好无法写入本机设置。当前显示已保留，请重试。")
            .assertIsDisplayed()
    }

    @Test
    fun darkThemeSetsOpaqueBlackBarsWithLightSystemIcons() {
        composeRule.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                AppearanceScreen(
                    appearance = AppearanceMode.Dark,
                    saveError = null,
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            val window = composeRule.activity.window
            assertEquals(Color(0xFF000000).toArgb(), window.statusBarColor)
            assertEquals(Color(0xFF000000).toArgb(), window.navigationBarColor)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            assertFalse(controller.isAppearanceLightStatusBars)
            assertFalse(controller.isAppearanceLightNavigationBars)
        }
    }

    @Test
    fun followSystemUsesTheNightConfigurationAndManualLightOverridesIt() {
        var selected by mutableStateOf(AppearanceMode.FollowSystem)
        var background = Color.Unspecified
        composeRule.setContent {
            val base = LocalConfiguration.current
            val night = Configuration(base).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    Configuration.UI_MODE_NIGHT_YES
            }
            CompositionLocalProvider(LocalConfiguration provides night) {
                PimAppTheme(appearance = selected) {
                    val currentBackground = MaterialTheme.colorScheme.background
                    SideEffect { background = currentBackground }
                    AppearanceScreen(
                        appearance = selected,
                        saveError = null,
                        onSelect = { selected = it },
                        onBack = {},
                    )
                }
            }
        }
        composeRule.runOnIdle {
            assertEquals(Color(0xFF000000), background)
        }
        composeRule.runOnIdle { selected = AppearanceMode.Light }
        composeRule.runOnIdle {
            assertEquals(Color(0xFFF7F9FC), background)
        }
    }
}
