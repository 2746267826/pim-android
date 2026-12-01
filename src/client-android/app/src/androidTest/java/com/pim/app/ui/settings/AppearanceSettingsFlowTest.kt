package com.pim.app.ui.settings

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.ui.theme.PimLightColorScheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * First evidence path: the real launcher Activity, the real settings list and the real
 * appearance detail. No test-only Activity or preview stands in for the product entry.
 */
@RunWith(AndroidJUnit4::class)
class AppearanceSettingsFlowTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun restoreDefault() {
        preferences().edit().clear().commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @Test
    fun settingsEntryPersistsAllThreeChoicesAndRendersTheActualSurface() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.onNodeWithTag("settings-appearance").performClick()

        compose.onNodeWithTag("appearance-system").performClick()
        compose.onNodeWithTag("appearance-system").assertIsSelected()
        assertEquals("FollowSystem", preferences().getString("mode", null))

        val activityBeforeSwitch = compose.activity
        compose.onNodeWithTag("appearance-dark").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("appearance-dark").assertIsSelected()
        assertSame("theme switch must not recreate the visible Activity", activityBeforeSwitch, compose.activity)
        assertEquals("Dark", preferences().getString("mode", null))
        waitForSurfaceColor("appearance-root", Color(0xFF000000))

        compose.onNodeWithTag("appearance-light").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("appearance-light").assertIsSelected()
        assertEquals("Light", preferences().getString("mode", null))
        waitForSurfaceColor("appearance-root", PimLightColorScheme.background)

        compose.onNodeWithTag("appearance-system").performClick()
        compose.onNodeWithTag("appearance-system").assertIsSelected()
        assertEquals("FollowSystem", preferences().getString("mode", null))

        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        compose.waitForIdle()
        waitForSurfaceColor("appearance-root", Color(0xFF000000))
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        compose.waitForIdle()
        waitForSurfaceColor("appearance-root", PimLightColorScheme.background)

        compose.onNodeWithTag("appearance-back").performClick()
        compose.onNodeWithTag("settings-appearance").assertIsDisplayed()
    }

    private fun assertSurfaceColor(tag: String, expected: Color) {
        val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
        val actual = pixels[2, 2]
        assertEquals("$tag red", expected.red, actual.red, 0.01f)
        assertEquals("$tag green", expected.green, actual.green, 0.01f)
        assertEquals("$tag blue", expected.blue, actual.blue, 0.01f)
    }

    private fun waitForSurfaceColor(tag: String, expected: Color) {
        compose.waitUntil(timeoutMillis = 10_000) {
            runCatching {
                val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
                val actual = pixels[2, 2]
                kotlin.math.abs(expected.red - actual.red) <= 0.01f &&
                    kotlin.math.abs(expected.green - actual.green) <= 0.01f &&
                    kotlin.math.abs(expected.blue - actual.blue) <= 0.01f
            }.getOrDefault(false)
        }
        assertSurfaceColor(tag, expected)
    }

    private fun preferences() =
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE)
}
