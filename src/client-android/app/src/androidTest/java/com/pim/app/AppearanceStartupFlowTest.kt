package com.pim.app

import android.content.Context
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.AppearancePreference
import com.pim.app.ui.theme.AppearanceQaEntryPoint
import com.pim.app.ui.theme.PimLightColorScheme
import dagger.hilt.android.EntryPointAccessors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises the Application startup path with a real wrong-type preference value, then a real
 * Activity launch and a separate Activity recreation. The instrumentation process itself starts
 * before this test can seed storage, so a true process cold start remains a separate gap.
 */
@RunWith(AndroidJUnit4::class)
class AppearanceStartupFlowTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun reset() {
        preferences().edit().clear().commit()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            appearancePreference().select(AppearanceMode.FollowSystem)
        }
        preferences().edit().clear().commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        shell("cmd uimode night no")
    }

    @After
    fun restore() {
        preferences().edit().clear().commit()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            appearancePreference().select(AppearanceMode.FollowSystem)
        }
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        runCatching { shell("cmd uimode night no") }
    }

    @Test
    fun wrongTypePreferenceFollowsSystemOnStartupPathAndActivityRecreation() {
        preferences().edit().putInt("mode", 99).commit()
        assertEquals(99, preferences().getInt("mode", -1))

        // PimApp.onCreate calls exactly this before business content; the wrong type must not throw.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppearancePreference.applyAtStartup(context)
        }
        assertEquals(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.getDefaultNightMode(),
        )
        assertEquals(99, preferences().getInt("mode", -1))

        var firstActivity: MainActivity? = null
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitForIdle()
            compose.waitUntil(10_000) {
                var night = true
                scenario.onActivity { activity -> night = activity.isNightMode() }
                !night
            }
            scenario.onActivity { activity ->
                firstActivity = activity
                assertFalse(activity.isFinishing)
                assertFalse(activity.isNightMode())
            }
            compose.onNodeWithTag("pim-nav-settings").assertIsDisplayed()
            openAppearanceFromFirstActivity()
            assertFollowSystemLightSurface()
            assertEquals(99, preferences().getInt("mode", -1))
            Log.i(
                "PimL11Evidence",
                "wrong-type startup preference rendered follow-system light before Activity recreation",
            )

            scenario.recreate()
            compose.waitForIdle()
            scenario.onActivity { activity ->
                assertNotSame("Activity recreation must replace the instance", firstActivity, activity)
                assertFalse(activity.isNightMode())
            }
            if (compose.onAllNodesWithTag("appearance-root").fetchSemanticsNodes().isEmpty()) {
                openAppearanceFromFirstActivity()
            }
            assertFollowSystemLightSurface()
            assertEquals(99, preferences().getInt("mode", -1))
            Log.i(
                "PimL11Evidence",
                "wrong-type startup preference still rendered follow-system light after Activity recreation",
            )
        }
    }

    private fun openAppearanceFromFirstActivity() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.onNodeWithTag("settings-appearance").performScrollTo().performClick()
        compose.onNodeWithTag("appearance-root").assertIsDisplayed()
    }

    private fun assertFollowSystemLightSurface() {
        compose.onNodeWithTag("appearance-system").assertIsSelected()
        val expected = PimLightColorScheme.background
        compose.waitUntil(timeoutMillis = 10_000) {
            runCatching {
                val pixels = compose.onNodeWithTag("appearance-root").captureToImage().toPixelMap()
                val width = pixels.width
                val height = pixels.height
                listOf(
                    pixels[2, 2],
                    pixels[width - 3, 2],
                    pixels[2, height - 3],
                    pixels[width - 3, height - 3],
                ).all { it.toArgb() == expected.toArgb() }
            }.getOrDefault(false)
        }
        val pixels = compose.onNodeWithTag("appearance-root").captureToImage().toPixelMap()
        val expectedArgb = expected.toArgb()
        listOf(
            "top-left" to pixels[2, 2],
            "top-right" to pixels[pixels.width - 3, 2],
            "bottom-left" to pixels[2, pixels.height - 3],
            "bottom-right" to pixels[pixels.width - 3, pixels.height - 3],
        ).forEach { (position, actual) ->
            assertEquals(
                "appearance-root $position expected #%08X but was #%08X"
                    .format(expectedArgb, actual.toArgb()),
                expectedArgb,
                actual.toArgb(),
            )
        }
        Log.i("PimL11Evidence", "appearance-root exact follow-system light samples verified")
    }

    private fun MainActivity.isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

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
}
