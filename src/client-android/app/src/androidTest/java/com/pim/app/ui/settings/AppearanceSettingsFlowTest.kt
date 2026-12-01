package com.pim.app.ui.settings

import android.content.Context
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.ui.theme.PimLightColorScheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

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

    @Before
    fun resetPreference() {
        preferences().edit().clear().commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @After
    fun restoreDefault() {
        preferences().edit().clear().commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @Test
    fun settingsEntryPersistsAllThreeChoicesAndRendersTheActualSurface() {
        val originalSystemNightMode = systemNightMode()
        try {
            compose.onNodeWithTag("pim-nav-settings").performClick()
            compose.onNodeWithTag("settings-appearance").performClick()

            // Fresh app data: no preference has been written and the default is FollowSystem.
            assertNull(preferences().getString("mode", null))
            compose.onNodeWithTag("appearance-system").assertIsSelected()
            compose.onNodeWithTag("appearance-system").performClick()
            assertEquals("FollowSystem", preferences().getString("mode", null))

            val activityBeforeSystemChange = compose.activity
            setSystemNightMode("no")
            waitForFollowSystemSurface(dark = false)
            assertSame(
                "a system light change must not recreate the visible Activity",
                activityBeforeSystemChange,
                compose.activity,
            )

            setSystemNightMode("yes")
            waitForFollowSystemSurface(dark = true)
            assertSame(
                "a system dark change must not recreate the visible Activity",
                activityBeforeSystemChange,
                compose.activity,
            )

            setSystemNightMode("no")
            waitForFollowSystemSurface(dark = false)

            compose.onNodeWithTag("appearance-dark").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("appearance-dark").assertIsSelected()
            assertEquals("Dark", preferences().getString("mode", null))
            waitForSurfaceColor("appearance-root", Color(0xFF000000))

            // Reopen the Activity with the saved preference and the already rendered detail page.
            compose.activityRule.scenario.recreate()
            compose.waitForIdle()
            compose.waitUntil(timeoutMillis = 10_000) {
                runCatching {
                    compose.onAllNodesWithTag("appearance-root").fetchSemanticsNodes().isNotEmpty() ||
                        compose.onAllNodesWithTag("settings-appearance").fetchSemanticsNodes().isNotEmpty()
                }.getOrDefault(false)
            }
            if (compose.onAllNodesWithTag("appearance-root").fetchSemanticsNodes().isEmpty()) {
                compose.onNodeWithTag("settings-appearance").performClick()
            }
            compose.onNodeWithTag("appearance-dark").assertIsSelected()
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
            waitForSurfaceColor("appearance-root", PimLightColorScheme.background)

            compose.onNodeWithTag("appearance-back").performClick()
            compose.onNodeWithTag("settings-appearance").assertIsDisplayed()
        } finally {
            runCatching { setSystemNightMode(restorableSystemNightMode(originalSystemNightMode)) }
        }
    }

    private fun waitForFollowSystemSurface(dark: Boolean) {
        val expected = if (dark) Color(0xFF000000) else PimLightColorScheme.background
        try {
            compose.waitUntil(timeoutMillis = 20_000) {
                val configuration = compose.activity.resources.configuration
                val activityNight =
                    (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                        Configuration.UI_MODE_NIGHT_YES
                activityNight == dark && runCatching {
                    colorMatches(samplePixel("appearance-root"), expected)
                }.getOrDefault(false)
            }
            assertSurfaceColor("appearance-root", expected)
        } catch (error: Throwable) {
            val activityNight = runCatching {
                val configuration = compose.activity.resources.configuration
                (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            }.getOrNull()
            val pixel = runCatching { samplePixel("appearance-root") }.getOrNull()
            val system = runCatching { systemNightMode() }.getOrElse { it.message ?: "unknown" }
            throw AssertionError(
                "跟随系统未渲染为${if (dark) "深色" else "浅色"}：" +
                    "system=$system, activityNight=$activityNight, pixel=$pixel",
                error,
            )
        }
    }

    private fun assertSurfaceColor(tag: String, expected: Color) {
        val actual = samplePixel(tag)
        assertEquals("$tag red", expected.red, actual.red, 0.01f)
        assertEquals("$tag green", expected.green, actual.green, 0.01f)
        assertEquals("$tag blue", expected.blue, actual.blue, 0.01f)
    }

    private fun samplePixel(tag: String): Color {
        val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
        return pixels[2, 2]
    }

    private fun colorMatches(actual: Color, expected: Color): Boolean =
        abs(actual.red - expected.red) <= 0.01f &&
            abs(actual.green - expected.green) <= 0.01f &&
            abs(actual.blue - expected.blue) <= 0.01f

    private fun waitForSurfaceColor(tag: String, expected: Color) {
        compose.waitUntil(timeoutMillis = 10_000) {
            runCatching { colorMatches(samplePixel(tag), expected) }.getOrDefault(false)
        }
        assertSurfaceColor(tag, expected)
    }

    /**
     * AppCompat's setDefaultNightMode only updates app resources. With configChanges="uiMode"
     * it does not dispatch a configuration change to the Compose view tree, so it cannot stand in
     * for a real system night-mode switch. Use the platform command instead.
     */
    private fun setSystemNightMode(mode: String) {
        shell("cmd uimode night $mode")
    }

    private fun systemNightMode(): String {
        val output = shell("cmd uimode night")
        return Regex("Night mode:\\s*(\\w+)").find(output)?.groupValues?.get(1)?.lowercase()
            ?: error("无法读取系统夜间模式：$output")
    }

    private fun restorableSystemNightMode(original: String): String =
        if (original in setOf("yes", "no", "auto", "custom_schedule", "custom_bedtime")) {
            original
        } else {
            "auto"
        }

    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .use { String(it.readBytes(), Charsets.UTF_8) }
    }

    private fun preferences() =
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE)
}
