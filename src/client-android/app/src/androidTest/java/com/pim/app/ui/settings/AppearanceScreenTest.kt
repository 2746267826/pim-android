package com.pim.app.ui.settings

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.pim.app.notes.INK_COLOR_BLUE
import com.pim.app.notes.InkCard
import com.pim.app.notes.InkData
import com.pim.app.notes.InkPoint
import com.pim.app.notes.InkStroke
import com.pim.app.notes.newNoteId
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.PimAppTheme
import com.pim.app.ui.theme.PimLightColorScheme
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
        composeRule.onNodeWithText("深色（纯黑）").assertIsDisplayed()
    }

    @Test
    fun choosingDarkRendersPureBlackSettingsSurfaceAndReportsTheChoice() {
        var selected by mutableStateOf(AppearanceMode.FollowSystem)
        composeRule.setContent {
            PimAppTheme(appearance = selected) {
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
        assertSurfaceColor("appearance-root", Color(0xFF000000))

        composeRule.onNodeWithTag("appearance-light").performClick()
        assertEquals(AppearanceMode.Light, selected)
        assertSurfaceColor("appearance-root", PimLightColorScheme.background)
    }

    @Test
    fun storageFailureKeepsTheCurrentChoiceVisibleAndShowsAnError() {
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
            assertEquals(PimLightColorScheme.background, background)
        }
    }

    @Test
    fun switchingThemeKeepsEffectiveTextSelectionAndInkData() {
        var selected by mutableStateOf(AppearanceMode.FollowSystem)
        var text by mutableStateOf(TextFieldValue("切换前输入", selection = TextRange(2, 4)))
        val inkId = newNoteId()
        val ink = InkData(
            width = 320f,
            height = 160f,
            strokes = listOf(
                InkStroke(
                    points = listOf(InkPoint(30f, 80f), InkPoint(290f, 80f)),
                    color = INK_COLOR_BLUE,
                    id = newNoteId(),
                ),
            ),
        )
        composeRule.setContent {
            PimAppTheme(appearance = selected) {
                Column {
                    AppearanceScreen(
                        appearance = selected,
                        saveError = null,
                        onSelect = { selected = it },
                        onBack = {},
                        modifier = Modifier.height(260.dp),
                    )
                    BasicTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.testTag("appearance-editor"),
                    )
                    InkCard(inkId, ink, readOnly = true, onChange = {})
                }
            }
        }

        composeRule.onNodeWithTag("appearance-editor").performClick()
        composeRule.onNodeWithTag("appearance-editor").performTextInput("有效")
        val before = text
        composeRule.onNodeWithTag("appearance-dark").performClick()
        composeRule.waitForIdle()

        assertEquals(before.text, text.text)
        assertEquals(before.selection, text.selection)
        assertEquals(INK_COLOR_BLUE, ink.strokes.single().color)
        composeRule.onNodeWithTag("ink-paper-$inkId").assertIsDisplayed()
    }

    private fun assertSurfaceColor(tag: String, expected: Color) {
        val pixels = composeRule.onNodeWithTag(tag).captureToImage().toPixelMap()
        val expectedArgb = expected.toArgb()
        listOf(
            "top-left" to pixels[2, 2],
            "top-right" to pixels[pixels.width - 3, 2],
            "bottom-left" to pixels[2, pixels.height - 3],
            "bottom-right" to pixels[pixels.width - 3, pixels.height - 3],
        ).forEach { (position, actual) ->
            assertEquals(
                "$tag $position expected #%08X but was #%08X".format(expectedArgb, actual.toArgb()),
                expectedArgb,
                actual.toArgb(),
            )
        }
    }
}
