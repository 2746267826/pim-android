package com.pim.app.ui.settings

import android.content.Context
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.ui.theme.AppearanceFailureSink
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.AppearancePreference
import com.pim.app.ui.theme.AppearanceQaEntryPoint
import com.pim.app.ui.theme.PimLightColorScheme
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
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

    @Before
    fun resetPreference() {
        preferences().edit().clear().commit()
        appearancePreference().select(AppearanceMode.FollowSystem)
        preferences().edit().clear().commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        setSystemNightMode("no")
    }

    @After
    fun restoreDefault() {
        appearancePreference().select(AppearanceMode.FollowSystem)
        preferences().edit().clear().commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        runCatching { setSystemNightMode("no") }
    }

    @Test
    fun settingsEntryPersistsAllThreeChoicesAndRendersTheActualSurface() {
        val originalSystemNightMode = systemNightMode()
        try {
            openAppearance()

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
                compose.onNodeWithTag("settings-appearance").performScrollTo().performClick()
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

    @Test
    fun systemLightManualDarkThenFollowSystemReturnsToLightImmediately() {
        setSystemNightMode("no")
        openAppearance()
        waitForFollowSystemSurface(dark = false)
        compose.onNodeWithTag("appearance-system").assertIsSelected()
        val activityBeforeManualChoice = compose.activity

        compose.onNodeWithTag("appearance-dark").performClick()
        compose.onNodeWithTag("appearance-dark").assertIsSelected()
        compose.onNodeWithTag("appearance-system").assertIsNotSelected()
        assertEquals("Dark", preferences().getString("mode", null))
        waitForSurfaceColor("appearance-root", Color(0xFF000000))
        assertSystemBars(Color(0xFF000000), lightIcons = false)

        compose.onNodeWithTag("appearance-system").performClick()
        compose.onNodeWithTag("appearance-system").assertIsSelected()
        compose.onNodeWithTag("appearance-dark").assertIsNotSelected()
        assertEquals("FollowSystem", preferences().getString("mode", null))
        waitForSurfaceColor("appearance-root", PimLightColorScheme.background)
        assertSystemBars(PimLightColorScheme.background, lightIcons = true)
        assertSame(
            "system light -> manual dark -> follow system must not recreate the Activity",
            activityBeforeManualChoice,
            compose.activity,
        )
    }

    @Test
    fun systemDarkManualLightThenFollowSystemReturnsToDarkImmediately() {
        setSystemNightMode("yes")
        openAppearance()
        waitForFollowSystemSurface(dark = true)
        compose.onNodeWithTag("appearance-system").assertIsSelected()
        val activityBeforeManualChoice = compose.activity

        compose.onNodeWithTag("appearance-light").performClick()
        compose.onNodeWithTag("appearance-light").assertIsSelected()
        compose.onNodeWithTag("appearance-system").assertIsNotSelected()
        assertEquals("Light", preferences().getString("mode", null))
        waitForSurfaceColor("appearance-root", PimLightColorScheme.background)
        assertSystemBars(PimLightColorScheme.background, lightIcons = true)

        compose.onNodeWithTag("appearance-system").performClick()
        compose.onNodeWithTag("appearance-system").assertIsSelected()
        compose.onNodeWithTag("appearance-light").assertIsNotSelected()
        assertEquals("FollowSystem", preferences().getString("mode", null))
        waitForSurfaceColor("appearance-root", Color(0xFF000000))
        assertSystemBars(Color(0xFF000000), lightIcons = false)
        assertSame(
            "system dark -> manual light -> follow system must not recreate the Activity",
            activityBeforeManualChoice,
            compose.activity,
        )
    }

    @Test
    fun formalSettingsEntryShowsStorageFailureLogsAndRetries() {
        setSystemNightMode("no")
        val preference = appearancePreference()
        assertTrue(preference.select(AppearanceMode.Light))
        openAppearance()
        compose.onNodeWithTag("appearance-light").assertIsSelected()
        val logs = structuredLogs()
        assertTrue("could not clear the production diagnostic log", runBlocking { logs.clear() })
        val originalPersist = preference.persistMode
        try {
            // Android 14 commit() applies the value to the in-process cache, then reports the
            // disk failure. The injected write must therefore land before it returns false.
            preference.persistMode = { mode ->
                preferences().edit().putString("mode", mode.name).commit()
                false
            }
            compose.onNodeWithTag("appearance-dark").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("appearance-dark").assertIsSelected()
            compose.onNodeWithTag("appearance-save-error").assertIsDisplayed()
            assertEquals("Light", preferences().getString("mode", null))
            assertEquals(
                AppearanceMode.Light,
                AppearancePreference(context, AppearanceFailureSink { _, _ -> }).mode.value,
            )
            compose.waitUntil(10_000) {
                runBlocking {
                    logs.recent(20).any { entry ->
                        entry.level == "error" &&
                            entry.tag == "appearance.preference.save" &&
                            entry.message.contains("外观偏好写入失败") &&
                            entry.message.contains("Dark")
                    }
                }
            }

            preference.persistMode = originalPersist
            compose.onNodeWithTag("appearance-dark").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("appearance-dark").assertIsSelected()
            assertEquals("Dark", preferences().getString("mode", null))
            assertEquals(
                AppearanceMode.Dark,
                AppearancePreference(context, AppearanceFailureSink { _, _ -> }).mode.value,
            )
            assertEquals(
                0,
                compose.onAllNodesWithTag("appearance-save-error").fetchSemanticsNodes().size,
            )
        } finally {
            preference.persistMode = originalPersist
        }
    }

    @Test
    fun failedCommitThatUpdatedTheInProcessCacheKeepsVisibleDarkAndStoredLight() {
        setSystemNightMode("no")
        preferences().edit().putString("mode", "Light").commit()
        val preference = appearancePreference()
        assertTrue(preference.select(AppearanceMode.Light))
        val originalPersist = preference.persistMode
        try {
            // Android 14 commit() applies the value to the in-process cache, then reports the
            // disk failure. The visible choice stays Dark while readable storage stays Light.
            preference.persistMode = { mode ->
                preferences().edit().putString("mode", mode.name).commit()
                false
            }
            assertFalse(preference.select(AppearanceMode.Dark))
            assertEquals(AppearanceMode.Dark, preference.mode.value)
            assertEquals("Light", preferences().getString("mode", null))
            assertEquals(
                AppearanceMode.Light,
                AppearancePreference(context, AppearanceFailureSink { _, _ -> }).mode.value,
            )
            assertNotNull(preference.saveError.value)

            preference.persistMode = originalPersist
            assertTrue(preference.select(AppearanceMode.Dark))
            assertEquals("Dark", preferences().getString("mode", null))
            assertEquals(
                AppearanceMode.Dark,
                AppearancePreference(context, AppearanceFailureSink { _, _ -> }).mode.value,
            )
            assertNull(preference.saveError.value)
        } finally {
            preference.persistMode = originalPersist
        }
    }

    @Test
    fun darkAppearanceReadsBackOnTheFormalSettingsPage() {
        setSystemNightMode("no")
        openAppearance()
        compose.onNodeWithTag("appearance-dark").performClick()
        waitForSurfaceColor("appearance-root", Color(0xFF000000))

        compose.onNodeWithTag("appearance-back").performClick()
        compose.onNodeWithTag("settings-appearance").assertIsDisplayed()
        waitForSurfaceColor("settings-root", Color(0xFF000000))
    }

    private fun openAppearance() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.onNodeWithTag("settings-appearance").performScrollTo().performClick()
        compose.onNodeWithTag("appearance-root").assertIsDisplayed()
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
                    colorMatches(backgroundSamples("appearance-root"), expected.toArgb())
                }.getOrDefault(false)
            }
            assertSurfaceColor("appearance-root", expected)
        } catch (error: Throwable) {
            val activityNight = runCatching {
                val configuration = compose.activity.resources.configuration
                (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            }.getOrNull()
            val samples = runCatching { backgroundSamples("appearance-root") }.getOrNull()
            val system = runCatching { systemNightMode() }.getOrElse { it.message ?: "unknown" }
            throw AssertionError(
                "跟随系统未渲染为${if (dark) "深色" else "浅色"}：" +
                    "system=$system, activityNight=$activityNight, samples=$samples",
                error,
            )
        }
    }

    private fun assertSurfaceColor(tag: String, expected: Color) {
        val expectedArgb = expected.toArgb()
        val samples = backgroundSamples(tag)
        samples.forEach { (position, actual) ->
            assertEquals(
                "$tag $position expected ${hex(expectedArgb)} but was ${hex(actual)}",
                expectedArgb,
                actual,
            )
        }
        Log.i("PimL11Evidence", "$tag exact background samples: ${samples.mapValues { hex(it.value) }}")
    }

    private fun backgroundSamples(tag: String): Map<String, Int> {
        val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
        val width = pixels.width
        val height = pixels.height
        return linkedMapOf(
            "top-left" to pixels[2, 2].toArgb(),
            "top-right" to pixels[width - 3, 2].toArgb(),
            "bottom-left" to pixels[2, height - 3].toArgb(),
            "bottom-right" to pixels[width - 3, height - 3].toArgb(),
        )
    }

    private fun colorMatches(actual: Map<String, Int>, expected: Int): Boolean =
        actual.isNotEmpty() && actual.values.all { it == expected }

    private fun waitForSurfaceColor(tag: String, expected: Color) {
        val expectedArgb = expected.toArgb()
        compose.waitUntil(timeoutMillis = 10_000) {
            runCatching { colorMatches(backgroundSamples(tag), expectedArgb) }.getOrDefault(false)
        }
        assertSurfaceColor(tag, expected)
    }

    private fun assertSystemBars(expected: Color, lightIcons: Boolean) {
        val expectedArgb = expected.toArgb()
        compose.waitUntil(timeoutMillis = 10_000) {
            val window = compose.activity.window
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            window.statusBarColor == expectedArgb &&
                window.navigationBarColor == expectedArgb &&
                controller.isAppearanceLightStatusBars == lightIcons &&
                controller.isAppearanceLightNavigationBars == lightIcons
        }
        val window = compose.activity.window
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        assertEquals("status bar ${hex(window.statusBarColor)}", expectedArgb, window.statusBarColor)
        assertEquals(
            "navigation bar ${hex(window.navigationBarColor)}",
            expectedArgb,
            window.navigationBarColor,
        )
        assertEquals(lightIcons, controller.isAppearanceLightStatusBars)
        assertEquals(lightIcons, controller.isAppearanceLightNavigationBars)
        Log.i(
            "PimL11Evidence",
            "system bars status=${hex(window.statusBarColor)} " +
                "navigation=${hex(window.navigationBarColor)} " +
                "lightStatus=${controller.isAppearanceLightStatusBars} " +
                "lightNavigation=${controller.isAppearanceLightNavigationBars}",
        )
    }

    private fun hex(argb: Int): String = "#%08X".format(argb)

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

    private fun appearancePreference() =
        EntryPointAccessors.fromApplication(context, AppearanceQaEntryPoint::class.java)
            .appearancePreference()

    private fun structuredLogs() =
        EntryPointAccessors.fromApplication(context, AppearanceQaEntryPoint::class.java)
            .structuredLogRepository()
}
