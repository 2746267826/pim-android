package com.pim.app.ui.root

import android.content.Context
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

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val tokens = TokenManager(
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
    fun blockedProbeDoesNotPersistAddress() {
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            blocked(ConnectionFailureKind.Connect)
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertNotNull(viewModel.state.value.error)
        assertFalse(viewModel.state.value.isBusy)
        assertEquals("", settings.getBaseUrl())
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
    fun probeWithoutMobileCapabilityDoesNotPersistAddress() {
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            reachable(mobileCapability = false)
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertNotNull(viewModel.state.value.error)
        assertEquals("", settings.getBaseUrl())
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
        assertEquals("", settings.getBaseUrl())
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

private class FirstRunTestSecurePreferencesFactory(
    private val preferences: SharedPreferences
) : SecurePreferencesFactory {
    override fun open(): SharedPreferences = preferences
}
