package com.pim.app.ui.theme

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppearancePreferenceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun reset() {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @After
    fun restoreSystemDefault() {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @Test
    fun freshInstallDefaultsToFollowSystem() {
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE).edit().clear().commit()
        val preference = AppearancePreference(context)
        assertEquals(AppearanceMode.FollowSystem, preference.mode.value)
    }

    @Test
    fun eachChoicePersistsAndAppliesTheMatchingNightMode() {
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE).edit().clear().commit()
        val preference = AppearancePreference(context)
        assertTrue(preference.select(AppearanceMode.Dark))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
        assertTrue(preference.select(AppearanceMode.Light))
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.getDefaultNightMode())
        assertTrue(preference.select(AppearanceMode.FollowSystem))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
        assertEquals(AppearanceMode.FollowSystem, AppearancePreference(context).mode.value)
    }

    @Test
    fun corruptedStorageFallsBackToFollowSystem() {
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE)
            .edit().putString("mode", "not-a-mode").commit()
        assertEquals(AppearanceMode.FollowSystem, AppearancePreference(context).mode.value)
    }
}
