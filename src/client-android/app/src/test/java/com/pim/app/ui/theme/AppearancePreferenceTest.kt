package com.pim.app.ui.theme

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ApplicationProvider
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.TestPimApp
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
        val preference = newPreference()
        assertEquals(AppearanceMode.FollowSystem, preference.mode.value)

        AppearancePreference.applyAtStartup(context)
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun eachChoicePersistsPerDeviceAndSurvivesPreferenceRecreation() {
        val preference = newPreference()

        assertTrue(preference.select(AppearanceMode.Dark))
        assertEquals("Dark", preferences().getString("mode", null))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
        assertEquals(AppearanceMode.Dark, newPreference().mode.value)

        assertTrue(preference.select(AppearanceMode.Light))
        assertEquals("Light", preferences().getString("mode", null))
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.getDefaultNightMode())
        assertEquals(AppearanceMode.Light, newPreference().mode.value)

        assertTrue(preference.select(AppearanceMode.FollowSystem))
        assertEquals("FollowSystem", preferences().getString("mode", null))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
        assertEquals(AppearanceMode.FollowSystem, newPreference().mode.value)
    }

    @Test
    fun startupRestoresTheStoredModeBeforeAnyContentIsShown() {
        preferences().edit().putString("mode", "Dark").commit()

        AppearancePreference.applyAtStartup(context)

        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
        assertEquals(AppearanceMode.Dark, newPreference().mode.value)
    }

    @Test
    fun corruptedStorageFallsBackToFollowSystem() {
        preferences().edit().putString("mode", "not-a-mode").commit()

        assertEquals(AppearanceMode.FollowSystem, newPreference().mode.value)
        AppearancePreference.applyAtStartup(context)
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun wrongTypeStoredValueFallsBackToFollowSystemForReadAndStartup() {
        preferences().edit().putInt("mode", 7).commit()

        assertEquals(AppearanceMode.FollowSystem, newPreference().mode.value)
        AppearancePreference.applyAtStartup(context)
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun unreadablePreferencesFallBackToFollowSystemForReadAndStartup() {
        val unreadable = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                throw SecurityException("injected unreadable preference store")
        }

        assertEquals(AppearanceMode.FollowSystem, newPreference(unreadable).mode.value)
        AppearancePreference.applyAtStartup(unreadable)
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun unreadableStoreKeepsTheVisibleChoiceAndReportsTheSaveFailure() {
        val unreadable = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                throw SecurityException("injected unreadable preference store")
        }
        val preference = newPreference(unreadable)

        assertFalse(preference.select(AppearanceMode.Dark))
        assertEquals(AppearanceMode.Dark, preference.mode.value)
        assertNotNull(preference.saveError.value)
    }

    @Test
    fun failedSaveKeepsTheVisibleChoiceAndClearsTheErrorOnTheNextSuccessfulSave() {
        val preference = newPreference()
        val persist = preference.persistMode
        preference.persistMode = { false }

        assertFalse(preference.select(AppearanceMode.Dark))
        assertEquals(AppearanceMode.Dark, preference.mode.value)
        assertEquals(
            "外观偏好无法写入本机设置。当前显示已保留，请重试。",
            preference.saveError.value,
        )

        preference.persistMode = persist
        assertTrue(preference.select(AppearanceMode.Light))
        assertNull(preference.saveError.value)
        assertEquals(AppearanceMode.Light, preference.mode.value)
    }

    @Test
    fun failedSaveDoesNotOverwriteThePreviouslyStoredChoice() {
        preferences().edit().putString("mode", "Light").commit()
        val flaky = CommitFailurePreferences(preferences(), failedCommits = 1)
        val preference = newPreference(flakyContext(flaky))
        assertEquals(AppearanceMode.Light, preference.mode.value)

        assertFalse(preference.select(AppearanceMode.Dark))

        assertEquals("Light", preferences().getString("mode", null))
        assertEquals(AppearanceMode.Dark, preference.mode.value)
        assertNotNull(preference.saveError.value)
        assertEquals(AppearanceMode.Light, newPreference(flakyContext(flaky)).mode.value)

        assertTrue(preference.select(AppearanceMode.Dark))
        assertEquals("Dark", preferences().getString("mode", null))
        assertEquals(AppearanceMode.Dark, newPreference(flakyContext(flaky)).mode.value)
        assertNull(preference.saveError.value)
    }

    @Test
    fun failedCommitThatUpdatedTheInProcessCacheRestoresTheStoredModeEvenWhenTheRepairFails() {
        preferences().edit().putString("mode", "Light").commit()
        // Android 14 applies commit()'s value to the process cache before the disk result is
        // known. Both the choice and its compensating write report a failed disk write here.
        val flaky = CommitFailurePreferences(preferences(), failedCommits = 2)
        val preference = newPreference(flakyContext(flaky))
        assertEquals(AppearanceMode.Light, preference.mode.value)

        assertFalse(preference.select(AppearanceMode.Dark))

        assertEquals(AppearanceMode.Dark, preference.mode.value)
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
        assertEquals("Light", preferences().getString("mode", null))
        assertEquals(AppearanceMode.Light, newPreference(flakyContext(flaky)).mode.value)
        assertNotNull(preference.saveError.value)

        assertTrue(preference.select(AppearanceMode.Dark))
        assertEquals("Dark", preferences().getString("mode", null))
        assertEquals(AppearanceMode.Dark, newPreference(flakyContext(flaky)).mode.value)
        assertNull(preference.saveError.value)
    }

    @Test
    fun failedSaveReachesProductionStructuredLog() = runBlocking {
        val logs = StructuredLogRepository(
            context,
            TrackingSettingsStore(context.getSharedPreferences("pim_tracking", Context.MODE_PRIVATE)),
        )
        assertTrue(logs.clear())
        val preference = AppearancePreference(context, StructuredAppearanceFailureSink(logs))
        preference.persistMode = { false }

        assertFalse(preference.select(AppearanceMode.Dark))
        val entry = withTimeoutOrNull(5_000) {
            while (true) {
                logs.recent(20)
                    .firstOrNull { it.tag == "appearance.preference.save" }
                    ?.let { return@withTimeoutOrNull it }
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

        assertNotNull(entry)
        assertEquals("error", entry!!.level)
        assertTrue(entry.message.contains("外观偏好写入失败：Dark"))
        assertTrue(logs.clear())
    }

    private fun preferences() =
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE)

    private fun newPreference(context: Context = this.context) =
        AppearancePreference(context, AppearanceFailureSink { _, _ -> })

    private fun flakyContext(flaky: SharedPreferences): Context = object : ContextWrapper(context) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == "pim_appearance") flaky else super.getSharedPreferences(name, mode)
    }

    /**
     * Mirrors Android 14's failing commit: the editor still applies its value to the same
     * in-process store, then the disk result is reported as false.
     */
    private class CommitFailurePreferences(
        private val delegate: SharedPreferences,
        private var failedCommits: Int,
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor = CommitFailureEditor(delegate.edit(), this)

        fun consumeFailure(): Boolean {
            if (failedCommits <= 0) return false
            failedCommits -= 1
            return true
        }
    }

    private class CommitFailureEditor(
        private val delegate: SharedPreferences.Editor,
        private val owner: CommitFailurePreferences,
    ) : SharedPreferences.Editor by delegate {
        override fun putString(key: String?, value: String?): SharedPreferences.Editor =
            also { delegate.putString(key, value) }

        override fun remove(key: String?): SharedPreferences.Editor =
            also { delegate.remove(key) }

        override fun clear(): SharedPreferences.Editor =
            also { delegate.clear() }

        override fun commit(): Boolean {
            val persisted = delegate.commit()
            check(persisted) { "the simulated commit must reach the in-memory store" }
            return if (owner.consumeFailure()) false else persisted
        }
    }
}
