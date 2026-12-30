package com.pim.app

import android.content.Context
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.WindowCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * L11's real process-boundary evidence. The host runner seeds Dark, force-stops the package,
 * then runs the recovery case in a fresh process. Stable connected runs skip both cases because
 * only the host harness can supply the phase argument; no in-process recreation can pass them.
 */
@RunWith(AndroidJUnit4::class)
class L11ColdStartAcceptanceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun requirePhase(expected: String) {
        val phase = InstrumentationRegistry.getArguments().getString("l11ColdStartPhase")
        assumeTrue("L11 cold-start phase '$expected' was not requested (got $phase)", phase == expected)
    }

    @Before
    fun prepareSeedProcess() {
        if (InstrumentationRegistry.getArguments().getString("l11ColdStartPhase") != "seed") return
        preferences().edit().clear().commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        shell("cmd uimode night no")
    }

    @Test
    fun seedDarkThroughTheFormalSettingsEntry() {
        requirePhase("seed")
        val seedPid = Process.myPid()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(20_000) {
                compose.onAllNodes(androidx.compose.ui.test.hasTestTag("pim-nav-settings"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            openAppearance()
            compose.onNodeWithTag("appearance-dark").performClick()
            compose.waitUntil(10_000) {
                runCatching {
                    compose.onNodeWithTag("appearance-dark").assertIsSelected()
                    compose.onNodeWithTag("appearance-root").assertIsDisplayed()
                    surfaceCorners("appearance-root").all { it == BLACK }
                }.getOrDefault(false)
            }
            val stored = preferences().getString("mode", null)
            assertEquals("Dark", stored)
            var activityNight = Configuration.UI_MODE_NIGHT_NO
            scenario.onActivity { activity ->
                assertEquals(BLACK, activity.window.statusBarColor)
                assertEquals(BLACK, activity.window.navigationBarColor)
                activityNight = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            }
            val evidence = JSONObject()
                .put("phase", "seed")
                .put("pid", seedPid)
                .put("storedMode", stored)
                .put("activityNight", activityNight)
                .put("appearanceDarkSelected", true)
                .put("appearanceCorners", JSONArray(surfaceCorners("appearance-root")))
                .put("capturedAtMillis", System.currentTimeMillis())
            saveTag("appearance-root", "appearance-dark-seed.png")
            // The marker is the host's signal that the seed is complete. Write it last, then
            // keep this process alive until the host's `am force-stop` ends it.
            writeEvidence("cold-start-seed.json", evidence)
            Log.i("PimL11Evidence", "cold-start seed pid=$seedPid stored=$stored corners=${surfaceCorners("appearance-root")}")
            Log.i("PimL11Evidence", "cold-start seed holding pid=$seedPid until host force-stop")
            Thread.sleep(180_000)
        }
    }

    @Test
    fun darkChoiceAndPureBlackSurfaceSurviveTheRealProcessStop() {
        requirePhase("recover")
        val seedFile = evidenceFile("cold-start-seed.json")
        assertTrue("Run the host seed phase first: ${seedFile.absolutePath}", seedFile.isFile)
        val seed = JSONObject(seedFile.readText())
        val seedPid = seed.getInt("pid")
        val recoveryPid = Process.myPid()
        assertNotEquals("The recovery process must not be the seed process", seedPid, recoveryPid)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(20_000) {
                compose.onAllNodes(androidx.compose.ui.test.hasTestTag("pim-root"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            awaitPureBlackSurface("pim-root")
            val stored = preferences().getString("mode", null)
            assertEquals("Dark", stored)
            assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())

            val mainCorners = surfaceCorners("pim-root")
            assertTrue("main surface corners must be #000000: $mainCorners", mainCorners.all { it == BLACK })
            var statusBar = 0
            var navigationBar = 0
            var lightStatus = true
            var lightNavigation = true
            var activityNight = Configuration.UI_MODE_NIGHT_NO
            scenario.onActivity { activity ->
                statusBar = activity.window.statusBarColor
                navigationBar = activity.window.navigationBarColor
                val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                lightStatus = controller.isAppearanceLightStatusBars
                lightNavigation = controller.isAppearanceLightNavigationBars
                activityNight = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            }
            assertEquals(Configuration.UI_MODE_NIGHT_YES, activityNight)
            assertEquals(BLACK, statusBar)
            assertEquals(BLACK, navigationBar)
            assertFalse("dark bars require light icons", lightStatus)
            assertFalse("dark bars require light icons", lightNavigation)

            openAppearance()
            compose.onNodeWithTag("appearance-dark").assertIsSelected()
            val appearanceCorners = surfaceCorners("appearance-root")
            assertTrue("appearance surface corners must be #000000: $appearanceCorners", appearanceCorners.all { it == BLACK })
            saveTag("appearance-root", "appearance-dark-recovery.png")
            saveTag("pim-root", "main-dark-recovery.png")

            val evidence = JSONObject()
                .put("phase", "recover")
                .put("seedPid", seedPid)
                .put("recoveryPid", recoveryPid)
                .put("processDiscontinuous", seedPid != recoveryPid)
                .put("storedMode", stored)
                .put("activityNight", activityNight)
                .put("appearanceDarkSelected", true)
                .put("mainCorners", JSONArray(mainCorners))
                .put("appearanceCorners", JSONArray(appearanceCorners))
                .put("statusBarColor", statusBar)
                .put("navigationBarColor", navigationBar)
                .put("lightStatusIcons", lightStatus)
                .put("lightNavigationIcons", lightNavigation)
                .put("capturedAtMillis", System.currentTimeMillis())
            writeEvidence("cold-start-recovery.json", evidence)
            Log.i(
                "PimL11Evidence",
                "cold-start recovery seedPid=$seedPid recoveryPid=$recoveryPid stored=$stored " +
                    "main=$mainCorners appearance=$appearanceCorners bars=#%08X/#%08X".format(statusBar, navigationBar),
            )
        }
    }

    private fun openAppearance() {
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasTestTag("pim-nav-settings"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasTestTag("settings-appearance"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("settings-appearance").performScrollTo().performClick()
        compose.onNodeWithTag("appearance-root").assertIsDisplayed()
    }

    private fun surfaceCorners(tag: String): List<Int> {
        val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
        return listOf(
            pixels[2, 2].toArgb(),
            pixels[pixels.width - 3, 2].toArgb(),
            pixels[2, pixels.height - 3].toArgb(),
            pixels[pixels.width - 3, pixels.height - 3].toArgb(),
        )
    }

    private fun awaitPureBlackSurface(tag: String) {
        var lastCorners: List<Int>? = null
        var lastReadFailure: Throwable? = null
        try {
            compose.waitUntil(30_000) {
                runCatching { surfaceCorners(tag) }
                    .onSuccess { lastCorners = it }
                    .onFailure { lastReadFailure = it }
                    .getOrNull()
                    ?.all { it == BLACK } == true
            }
        } catch (failure: Throwable) {
            val detail = lastReadFailure?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "none"
            throw AssertionError(
                "Timed out waiting for pure-black $tag pixels; lastCorners=$lastCorners, lastReadFailure=$detail",
                failure,
            )
        }
    }

    private fun saveTag(tag: String, name: String) {
        val bitmap = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val target = evidenceFile(name)
        target.parentFile?.mkdirs()
        target.outputStream().use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
        Log.i("PimL11Evidence", "saved $tag -> ${target.absolutePath} sha256=${sha256(target.readBytes())}")
    }

    private fun writeEvidence(name: String, value: JSONObject) {
        val target = evidenceFile(name)
        target.parentFile?.mkdirs()
        target.writeText(value.toString(2))
        Log.i("PimL11Evidence", "evidence ${target.absolutePath} $value")
    }

    private fun evidenceFile(name: String) =
        File(context.filesDir, "l11-acceptance/$name")

    private fun preferences() =
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE)

    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .use { String(it.readBytes(), Charsets.UTF_8) }
    }

    private fun sha256(value: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }

    companion object {
        private const val BLACK = -0x1000000
    }
}
