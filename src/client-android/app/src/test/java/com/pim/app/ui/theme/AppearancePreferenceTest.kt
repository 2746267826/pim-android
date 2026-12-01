package com.pim.app.ui.theme

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class AppearancePreferenceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun reset() {
        preferences().edit().clear().commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @After
    fun restoreSystemDefault() {
        preferences().edit().clear().commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @Test
    fun freshInstallDefaultsToFollowSystemAndStartupAppliesTheSameMode() {
        val preference = AppearancePreference(context)
        assertEquals(AppearanceMode.FollowSystem, preference.mode.value)

        AppearancePreference.applyAtStartup(context)
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun eachChoicePersistsPerDeviceAndSurvivesPreferenceRecreation() {
        val preference = AppearancePreference(context)

        assertTrue(preference.select(AppearanceMode.Dark))
        assertEquals("Dark", preferences().getString("mode", null))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
        assertEquals(AppearanceMode.Dark, AppearancePreference(context).mode.value)

        assertTrue(preference.select(AppearanceMode.Light))
        assertEquals("Light", preferences().getString("mode", null))
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.getDefaultNightMode())
        assertEquals(AppearanceMode.Light, AppearancePreference(context).mode.value)

        assertTrue(preference.select(AppearanceMode.FollowSystem))
        assertEquals("FollowSystem", preferences().getString("mode", null))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
        assertEquals(AppearanceMode.FollowSystem, AppearancePreference(context).mode.value)
    }

    @Test
    fun startupRestoresTheStoredModeBeforeAnyContentIsShown() {
        preferences().edit().putString("mode", "Dark").commit()

        AppearancePreference.applyAtStartup(context)

        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
        assertEquals(AppearanceMode.Dark, AppearancePreference(context).mode.value)
    }

    @Test
    fun corruptedStorageFallsBackToFollowSystem() {
        preferences().edit().putString("mode", "not-a-mode").commit()

        assertEquals(AppearanceMode.FollowSystem, AppearancePreference(context).mode.value)
        AppearancePreference.applyAtStartup(context)
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun wrongTypeStoredValueFallsBackToFollowSystemForReadAndStartup() {
        preferences().edit().putInt("mode", 7).commit()

        assertEquals(AppearanceMode.FollowSystem, AppearancePreference(context).mode.value)
        AppearancePreference.applyAtStartup(context)
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun unreadablePreferencesFallBackToFollowSystemForReadAndStartup() {
        val unreadable = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                throw SecurityException("injected unreadable preference store")
        }

        assertEquals(AppearanceMode.FollowSystem, AppearancePreference(unreadable).mode.value)
        AppearancePreference.applyAtStartup(unreadable)
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun unreadableStoreKeepsTheVisibleChoiceAndReportsTheSaveFailure() {
        val unreadable = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                throw SecurityException("injected unreadable preference store")
        }
        val preference = AppearancePreference(unreadable)

        assertFalse(preference.select(AppearanceMode.Dark))
        assertEquals(AppearanceMode.Dark, preference.mode.value)
        assertNotNull(preference.saveError.value)
    }

    @Test
    fun failedSaveKeepsTheVisibleChoiceAndClearsTheErrorOnTheNextSuccessfulSave() {
        val preference = AppearancePreference(context)
        preference.persistMode = { false }

        assertFalse(preference.select(AppearanceMode.Dark))
        assertEquals(AppearanceMode.Dark, preference.mode.value)
        assertEquals(
            "外观偏好无法写入本机设置。当前显示已保留，请重试。",
            preference.saveError.value,
        )

        preference.persistMode = { true }
        assertTrue(preference.select(AppearanceMode.Light))
        assertNull(preference.saveError.value)
        assertEquals(AppearanceMode.Light, preference.mode.value)
    }

    private fun preferences() =
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE)
}
