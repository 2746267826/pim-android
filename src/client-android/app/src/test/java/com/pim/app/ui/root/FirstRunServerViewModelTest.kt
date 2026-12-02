package com.pim.app.ui.root

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.pim.app.status.ConnectionFailureKind
import com.pim.app.status.ConnectionProbe
import com.pim.app.status.ConnectionProbeOutcome
import com.pim.app.status.ConnectionProbeResult
import com.pim.app.status.ConnectionProbeStage
import com.pim.app.status.ServerCapabilities
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FirstRunServerViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        tokens = TokenManager(
            securePreferencesFactory = FirstRunTestSecurePreferencesFactory(
                context.getSharedPreferences(AUTH_PREFS, Context.MODE_PRIVATE)
            ),
            nowMillis = { 1_000L }
        )
        settings = ServerSettingsStore(context, tokens)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun invalidAddressStopsBeforeProbe() {
        var probes = 0
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            probes++
            reachable()
        })
        viewModel.updateAddress("not-a-url")

        viewModel.connectAndContinue()

        assertEquals(0, probes)
        assertEquals("invalid-api-url", viewModel.state.value.error)
        assertEquals("", settings.getBaseUrl())
    }

    @Test
    fun blockedProbeKeepsTheSavedAddressForRetry() {
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            blocked(ConnectionFailureKind.Connect)
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertNotNull(viewModel.state.value.error)
        assertFalse(viewModel.state.value.isBusy)
        assertEquals(SERVER_URL, settings.getBaseUrl())
        assertTrue(viewModel.state.value.canReturnToLogin)
    }

    @Test
    fun partialProbeWithNativeCapabilityPersistsAddress() {
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            partialWithNativeCapability()
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertEquals(null, viewModel.state.value.error)
        assertFalse(viewModel.state.value.isBusy)
        assertEquals(SERVER_URL, settings.getBaseUrl())
    }

    @Test
    fun probeWithoutMobileCapabilityKeepsTheSavedAddressForRetry() {
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            reachable(mobileCapability = false)
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertNotNull(viewModel.state.value.error)
        assertEquals(SERVER_URL, settings.getBaseUrl())
    }

    @Test
    fun thrownProbeKeepsUserOnServerScreen() {
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            throw IOException("offline")
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertNotNull(viewModel.state.value.error)
        assertFalse(viewModel.state.value.isBusy)
        assertEquals(SERVER_URL, settings.getBaseUrl())
    }

    @Test
    fun addressCommitFailureStopsBeforeProbeAndKeepsThePreviousTarget() {
        var probes = 0
        val scripted = ScriptedCommitSharedPreferences(
            context.getSharedPreferences("first_run_server_failure", Context.MODE_PRIVATE)
        )
        val failing = ServerSettingsStore(
            SharedPreferencesContext(context, scripted),
            tokens,
        )
        check(failing.setBaseUrl("https://old.example/api/v1/"))
        scripted.failOnceAfterMemoryWrite = true
        val viewModel = FirstRunServerViewModel(failing, ConnectionProbe {
            probes++
            reachable()
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertEquals(0, probes)
        assertEquals("https://old.example/api/v1/", failing.getBaseUrl())
        assertNotNull(viewModel.state.value.error)
        assertFalse(viewModel.state.value.isBusy)
    }

    private fun reachable(
        mobileCapability: Boolean = true
    ): ConnectionProbeResult {
        return ConnectionProbeResult(
            outcome = ConnectionProbeOutcome.Reachable,
            checkedAtUtcMillis = 1_000L,
            serverIdentity = SERVER_URL,
            lastCompletedStage = ConnectionProbeStage.WebRoot,
            latencyMillisByStage = emptyMap(),
            capabilities = ServerCapabilities(
                mobileItemResultsV1 = mobileCapability,
                androidEmbedV1 = true
            )
        )
    }

    private fun partialWithNativeCapability(): ConnectionProbeResult {
        return ConnectionProbeResult(
            outcome = ConnectionProbeOutcome.Partial,
            checkedAtUtcMillis = 1_000L,
            serverIdentity = SERVER_URL,
            lastCompletedStage = ConnectionProbeStage.Version,
            latencyMillisByStage = emptyMap(),
            capabilities = ServerCapabilities(
                mobileItemResultsV1 = true,
                androidEmbedV1 = false
            )
        )
    }

    private fun blocked(kind: ConnectionFailureKind): ConnectionProbeResult {
        return ConnectionProbeResult(
            outcome = ConnectionProbeOutcome.Blocked,
            checkedAtUtcMillis = 1_000L,
            serverIdentity = SERVER_URL,
            lastCompletedStage = ConnectionProbeStage.Url,
            latencyMillisByStage = emptyMap(),
            capabilities = ServerCapabilities(false, false),
            failureKind = kind,
            safeMessage = "blocked"
        )
    }

    private companion object {
        const val AUTH_PREFS = "first_run_auth_test"
        const val SERVER_URL = "https://pim.example.com/api/v1/"
    }
}

private class SharedPreferencesContext(
    base: Context,
    private val preferences: SharedPreferences,
) : ContextWrapper(base) {
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = preferences
}

private class ScriptedCommitSharedPreferences(
    private val delegate: SharedPreferences,
) : SharedPreferences {
    var failOnceAfterMemoryWrite = false

    override fun getAll() = delegate.getAll()
    override fun getString(key: String, defValue: String?) = delegate.getString(key, defValue)
    override fun getStringSet(key: String, defValues: MutableSet<String>?) = delegate.getStringSet(key, defValues)
    override fun getInt(key: String, defValue: Int) = delegate.getInt(key, defValue)
    override fun getLong(key: String, defValue: Long) = delegate.getLong(key, defValue)
    override fun getFloat(key: String, defValue: Float) = delegate.getFloat(key, defValue)
    override fun getBoolean(key: String, defValue: Boolean) = delegate.getBoolean(key, defValue)
    override fun contains(key: String) = delegate.contains(key)
    override fun edit(): SharedPreferences.Editor = ScriptedEditor(delegate.edit())
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) =
        delegate.registerOnSharedPreferenceChangeListener(listener)
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) =
        delegate.unregisterOnSharedPreferenceChangeListener(listener)

    private inner class ScriptedEditor(
        private val delegate: SharedPreferences.Editor,
    ) : SharedPreferences.Editor {
        override fun putString(key: String, value: String?) = apply { delegate.putString(key, value) }
        override fun putStringSet(key: String, values: MutableSet<String>?) = apply { delegate.putStringSet(key, values) }
        override fun putInt(key: String, value: Int) = apply { delegate.putInt(key, value) }
        override fun putLong(key: String, value: Long) = apply { delegate.putLong(key, value) }
        override fun putFloat(key: String, value: Float) = apply { delegate.putFloat(key, value) }
        override fun putBoolean(key: String, value: Boolean) = apply { delegate.putBoolean(key, value) }
        override fun remove(key: String) = apply { delegate.remove(key) }
        override fun clear() = apply { delegate.clear() }

        override fun commit(): Boolean {
            if (failOnceAfterMemoryWrite) {
                failOnceAfterMemoryWrite = false
                delegate.commit()
                return false
            }
            return delegate.commit()
        }

        override fun apply() {
            delegate.apply()
        }
    }
}

private class FirstRunTestSecurePreferencesFactory(
    private val preferences: SharedPreferences
) : SecurePreferencesFactory {
    override fun open(): SharedPreferences = preferences
}
