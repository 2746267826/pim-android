package com.pim.app.ui.theme

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L11 wiring contract. These assertions stay readable when implementation files move:
 * they fail if the settings entry, startup preference, shared theme or pure-black resources
 * are disconnected, even when the palette unit tests still pass.
 */
class L11DarkModeContractTest {
    @Test
    fun appearancePreferenceIsAppliedBeforeBusinessContent() {
        val app = mainFile("java/com/pim/app/PimApp.kt").readText()
        assertTrue(app.contains("AppearancePreference.applyAtStartup(this)"))

        val preference = mainFile("java/com/pim/app/ui/theme/AppearancePreference.kt").readText()
        assertTrue(preference.contains("pim_appearance"))
        listOf("FollowSystem", "Light", "Dark").forEach { mode ->
            assertTrue("appearance mode $mode", preference.contains(mode))
        }
    }

    @Test
    fun settingsExposesTheConfirmedThreeAppearanceChoices() {
        val settings = mainFile("java/com/pim/app/ui/settings/SettingsScreen.kt").readText()
        assertTrue(settings.contains("settings-appearance"))

        val screen = mainFile("java/com/pim/app/ui/settings/AppearanceScreen.kt").readText()
        listOf("appearance-system", "appearance-light", "appearance-dark").forEach { tag ->
            assertTrue("appearance option $tag", screen.contains(tag))
        }
        listOf("跟随系统", "浅色", "深色").forEach { label ->
            assertTrue("appearance label $label", screen.contains(label))
        }
    }

    @Test
    fun everyNativeSurfaceUsesTheSharedAppearanceTheme() {
        val callers = listOf(
            "java/com/pim/app/ui/root/PimRootScreen.kt",
            "java/com/pim/app/notes/NativeNotesActivity.kt",
            "java/com/pim/app/ui/shell/PimShellActivity.kt",
        )
        callers.forEach { path ->
            assertTrue(path, mainFile(path).readText().contains("PimAppTheme(appearance"))
        }
    }

    @Test
    fun offlineEditorReceivesTheEffectiveColorSchemeWithoutReplacingContent() {
        val block = mainFile("java/com/pim/app/notes/MarkdownBlockView.kt").readText()
        assertTrue(block.contains("\"color-scheme\""))
        assertTrue(block.contains("\"on-primary\""))

        val host = repoFile("src/client-android/note-editor/src/main.mjs").readText()
        assertTrue(host.contains("style.colorScheme"))
    }

    @Test
    fun dayNightThemeAndPureBlackWindowAreDeclared() {
        val manifest = mainFile("AndroidManifest.xml").readText()
        assertTrue(manifest.contains("@style/Theme.Pim"))
        assertTrue(manifest.contains("android:configChanges=\"uiMode\""))

        val lightWindow = mainFile("res/values/colors.xml").readText()
        val nightWindow = mainFile("res/values-night/colors.xml").readText()
        assertTrue(lightWindow.contains("pim_window_background"))
        assertTrue(nightWindow.contains("#FF000000"))
        assertTrue(mainFile("res/values/themes.xml").readText().contains("Theme.AppCompat.DayNight"))
        assertTrue(mainFile("res/values-night/themes.xml").readText().contains("windowLightStatusBar\">false"))
    }

    private fun mainFile(path: String): File = repoFile("src/client-android/app/src/main/$path")

    private fun repoFile(path: String): File {
        var current: File? = File("").canonicalFile
        while (current != null) {
            val candidate = current.resolve(path)
            if (candidate.isFile) return candidate
            current = current.parentFile
        }
        error("Missing $path")
    }
}
