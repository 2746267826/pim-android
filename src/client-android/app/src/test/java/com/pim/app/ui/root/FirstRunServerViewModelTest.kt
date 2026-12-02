package com.pim.app.ui.root

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.viewModelScope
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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
        assertTrue(
            "an invalid draft must show a user-facing address reason",
            viewModel.state.value.error?.contains("地址") == true,
        )
        assertEquals("", settings.getBaseUrl())
    }

    @Test
    fun blockedProbeKeepsThePreviousTargetAndNeverPublishesTheDraft() {
        val changeFlowBefore = settings.changeFlow.value
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            blocked(ConnectionFailureKind.Connect)
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertNotNull(viewModel.state.value.error)
        assertFalse(viewModel.state.value.isBusy)
        assertEquals("", settings.getBaseUrl())
        assertEquals(changeFlowBefore, settings.changeFlow.value)
        assertFalse(viewModel.state.value.canReturnToLogin)
    }

    @Test
    fun partialProbeWithNativeCapabilityPublishesOnlyAfterProbeCompletes() {
        var persistedWhileProbing: String? = null
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            persistedWhileProbing = settings.getBaseUrl()
            partialWithNativeCapability()
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertEquals(null, viewModel.state.value.error)
        assertFalse(viewModel.state.value.isBusy)
        assertEquals(SERVER_URL, settings.getBaseUrl())
        assertEquals("probe must see the unpublished draft", "", persistedWhileProbing)
    }

    @Test
    fun probeWithoutMobileCapabilityDoesNotPublishTheDraft() {
        val changeFlowBefore = settings.changeFlow.value
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            reachable(mobileCapability = false)
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertNotNull(viewModel.state.value.error)
        assertEquals("", settings.getBaseUrl())
        assertEquals(changeFlowBefore, settings.changeFlow.value)
        assertFalse(viewModel.state.value.canReturnToLogin)
    }

    @Test
    fun thrownProbeKeepsUserOnServerScreenWithoutPublishing() {
        val changeFlowBefore = settings.changeFlow.value
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            throw IOException("offline")
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertNotNull(viewModel.state.value.error)
        assertFalse(viewModel.state.value.isBusy)
        assertEquals("", settings.getBaseUrl())
        assertEquals(changeFlowBefore, settings.changeFlow.value)
        assertFalse(viewModel.state.value.canReturnToLogin)
    }

    @Test
    fun candidateAddressWriteFailureStopsBeforeProbeAndKeepsThePreviousTarget() {
        var probes = 0
        val scripted = ScriptedCommitSharedPreferences(
            context.getSharedPreferences("first_run_candidate_failure", Context.MODE_PRIVATE)
        )
        val failing = ServerSettingsStore(
            SharedPreferencesContext(context, scripted),
            tokens,
        )
        failing.setBaseUrl(OLD_SERVER_URL)
        assertTrue(
            tokens.saveOwned(
                "access-old",
                "refresh-old",
                Long.MAX_VALUE,
                OLD_SERVER_ORIGIN,
                ALICE_ID,
                "Alice",
            )
        )
        scripted.resetCommits()
        scripted.failOnCommit = 1
        val changeFlowBefore = failing.changeFlow.value
        val viewModel = FirstRunServerViewModel(failing, ConnectionProbe {
            probes++
            reachable()
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertEquals("a candidate write failure must not probe", 0, probes)
        assertEquals(OLD_SERVER_URL, failing.getBaseUrl())
        assertEquals(changeFlowBefore, failing.changeFlow.value)
        assertTrue(viewModel.state.value.error?.contains("保存") == true)
        assertFalse(viewModel.state.value.isBusy)
        assertTrue(viewModel.state.value.canReturnToLogin)
        assertEquals("access-old", tokens.getAccessTokenForServer(OLD_SERVER_URL))
    }

    @Test
    fun publishCommitFailureAfterSuccessfulProbeKeepsThePreviousTargetAndSession() {
        var probes = 0
        val scripted = ScriptedCommitSharedPreferences(
            context.getSharedPreferences("first_run_server_failure", Context.MODE_PRIVATE)
        )
        val failing = ServerSettingsStore(
            SharedPreferencesContext(context, scripted),
            tokens,
        )
        failing.setBaseUrl(OLD_SERVER_URL)
        assertTrue(
            tokens.saveOwned(
                "access-old",
                "refresh-old",
                Long.MAX_VALUE,
                OLD_SERVER_ORIGIN,
                ALICE_ID,
                "Alice",
            )
        )
        scripted.resetCommits()
        scripted.failOnCommit = 2
        val viewModel = FirstRunServerViewModel(failing, ConnectionProbe {
            probes++
            reachable()
        })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertEquals("the draft is probed before the atomic publish", 1, probes)
        assertEquals(OLD_SERVER_URL, failing.getBaseUrl())
        assertTrue(viewModel.state.value.error?.contains("保存") == true)
        assertFalse(viewModel.state.value.isBusy)
        assertTrue(viewModel.state.value.canReturnToLogin)
        assertEquals("access-old", tokens.getAccessTokenForServer(OLD_SERVER_URL))
        assertEquals(
            com.pim.core.settings.ServerSessionCommitResult.Committed,
            failing.commitSessionIfCurrentServer(OLD_SERVER_ORIGIN) { true },
        )
    }

    @Test
    fun pendingProbeDoesNotPublishTheAddressOrOfferLogin() {
        val probeResult = CompletableDeferred<ConnectionProbeResult>()
        val changeFlowBefore = settings.changeFlow.value
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe { probeResult.await() })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertTrue(viewModel.state.value.isBusy)
        assertEquals("", settings.getBaseUrl())
        assertEquals(changeFlowBefore, settings.changeFlow.value)
        assertFalse(viewModel.state.value.canReturnToLogin)

        probeResult.complete(reachable())
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.state.value.isBusy)
        assertEquals(SERVER_URL, settings.getBaseUrl())
        assertTrue(settings.changeFlow.value > changeFlowBefore)
        assertNull(viewModel.state.value.error)
    }

    @Test
    fun cancelledProbeNeverPublishesTheAddress() {
        val probeResult = CompletableDeferred<ConnectionProbeResult>()
        val changeFlowBefore = settings.changeFlow.value
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe { probeResult.await() })
        viewModel.updateAddress(SERVER_URL)
        viewModel.connectAndContinue()
        assertTrue(viewModel.state.value.isBusy)

        viewModel.viewModelScope.cancel()
        probeResult.complete(reachable())
        dispatcher.scheduler.runCurrent()

        assertEquals("", settings.getBaseUrl())
        assertEquals(changeFlowBefore, settings.changeFlow.value)
    }

    @Test
    fun leavingFirstRunCancelsAPendingProbeBeforeItCanPublish() {
        val probeResult = CompletableDeferred<ConnectionProbeResult>()
        val changeFlowBefore = settings.changeFlow.value
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe { probeResult.await() })
        viewModel.updateAddress(SERVER_URL)
        viewModel.connectAndContinue()
        assertTrue(viewModel.state.value.isBusy)

        viewModel.cancelPendingConnection()
        probeResult.complete(reachable())
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.state.value.isBusy)
        assertEquals("", settings.getBaseUrl())
        assertEquals(changeFlowBefore, settings.changeFlow.value)
    }

    @Test
    fun staleCancellationCleanupKeepsTheNextCandidateWhenTheAddressChanges() = runBlocking {
        assertStaleCancellationCleanupKeepsTheNextCandidate(sameAddress = false)
    }

    @Test
    fun staleCancellationCleanupKeepsTheNextCandidateOnSameAddressRetry() = runBlocking {
        assertStaleCancellationCleanupKeepsTheNextCandidate(sameAddress = true)
    }

    @Test
    fun tokenClearFailureAfterAddressCommitKeepsTheOldSessionAndReportsItsOwnError() {
        context.getSharedPreferences("first_run_auth_clear_failure", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val authPreferences = ScriptedCommitSharedPreferences(
            context.getSharedPreferences("first_run_auth_clear_failure", Context.MODE_PRIVATE)
        )
        val localTokens = TokenManager(
            securePreferencesFactory = FirstRunTestSecurePreferencesFactory(authPreferences),
            nowMillis = { 1_000L },
        )
        val localSettings = ServerSettingsStore(context, localTokens)
        localSettings.setBaseUrl(OLD_SERVER_URL)
        assertTrue(
            localTokens.saveOwned(
                "access-old",
                "refresh-old",
                Long.MAX_VALUE,
                OLD_SERVER_ORIGIN,
                ALICE_ID,
                "Alice",
            )
        )
        authPreferences.resetCommits()
        // Only the secure token store is scripted; the address stage/publish writes
        // still succeed, so commit 1 here is TokenManager.clear().
        authPreferences.failOnCommit = 1
        val viewModel = FirstRunServerViewModel(localSettings, ConnectionProbe { reachable() })
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertEquals(OLD_SERVER_URL, localSettings.getBaseUrl())
        assertTrue(
            "session-clear failure must not be reported as an address write failure",
            viewModel.state.value.error?.contains("旧会话") == true ||
                viewModel.state.value.error?.contains("登录状态") == true,
        )
        assertEquals("access-old", localTokens.getAccessTokenForServer(OLD_SERVER_URL))
        assertEquals(OLD_SERVER_ORIGIN, localTokens.snapshot().serverIdentity)
        assertEquals(
            com.pim.core.settings.ServerSessionCommitResult.Committed,
            localSettings.commitSessionIfCurrentServer(OLD_SERVER_ORIGIN) { true },
        )
    }

    private suspend fun assertStaleCancellationCleanupKeepsTheNextCandidate(sameAddress: Boolean) {
        val firstAddress = SERVER_URL
        val secondAddress = if (sameAddress) SERVER_URL else SECOND_SERVER_URL
        val firstProbe = CompletableDeferred<ConnectionProbeResult>()
        val secondProbe = CompletableDeferred<ConnectionProbeResult>()
        val firstViewModel = FirstRunServerViewModel(settings, ConnectionProbe { firstProbe.await() })
        firstViewModel.updateAddress(firstAddress)
        firstViewModel.connectAndContinue()
        assertTrue(firstViewModel.state.value.isBusy)

        val cleanupEntered = CompletableDeferred<Unit>()
        val cleanupRelease = CompletableDeferred<Unit>()
        firstViewModel.cancellationCleanupGate = {
            cleanupEntered.complete(Unit)
            cleanupRelease.await()
        }
        firstViewModel.cancelPendingConnection()
        dispatcher.scheduler.runCurrent()
        withTimeout(5_000) { cleanupEntered.await() }

        // A new first-run page instance stages its own candidate while the old
        // page's cancellation handler is still suspended in its late cleanup.
        val changeBeforeSecond = settings.changeFlow.value
        val secondViewModel = FirstRunServerViewModel(settings, ConnectionProbe { secondProbe.await() })
        secondViewModel.updateAddress(secondAddress)
        secondViewModel.connectAndContinue()
        assertTrue("the second request must be staged while its probe is pending", secondViewModel.state.value.isBusy)
        assertNull(secondViewModel.state.value.error)

        cleanupRelease.complete(Unit)
        dispatcher.scheduler.runCurrent()
        secondProbe.complete(reachable())
        dispatcher.scheduler.runCurrent()

        assertEquals(secondAddress, settings.getBaseUrl())
        assertNull(secondViewModel.state.value.error)
        assertEquals(changeBeforeSecond + 1, settings.changeFlow.value)
        assertFalse(secondViewModel.state.value.isBusy)
        assertTrue(firstViewModel.state.value.error == null)
    }

    @Test
    fun failedProbePreservesAnExistingAddressAndSession() {
        settings.setBaseUrl(OLD_SERVER_URL)
        assertTrue(
            tokens.saveOwned(
                "access-old",
                "refresh-old",
                Long.MAX_VALUE,
                OLD_SERVER_ORIGIN,
                ALICE_ID,
                "Alice",
            )
        )
        val viewModel = FirstRunServerViewModel(settings, ConnectionProbe {
            blocked(ConnectionFailureKind.Connect)
        })
        viewModel.reloadSavedAddress()
        viewModel.updateAddress(SERVER_URL)

        viewModel.connectAndContinue()

        assertEquals(OLD_SERVER_URL, settings.getBaseUrl())
        assertEquals("access-old", tokens.getAccessTokenForServer(OLD_SERVER_URL))
        assertTrue(viewModel.state.value.canReturnToLogin)
        assertEquals(
            com.pim.core.settings.ServerSessionCommitResult.ServerChanged,
            settings.commitSessionIfCurrentServer(SERVER_ORIGIN) { true },
        )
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
        const val SERVER_ORIGIN = "https://pim.example.com"
        const val SECOND_SERVER_URL = "https://second.example/api/v1/"
        const val OLD_SERVER_URL = "https://old.example/api/v1/"
        const val OLD_SERVER_ORIGIN = "https://old.example"
        const val ALICE_ID = "11111111-1111-4111-8111-111111111111"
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
    var failOnCommit: Int? = null
    private var commitAttempts = 0

    fun resetCommits() {
        commitAttempts = 0
        failOnCommit = null
    }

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
            commitAttempts += 1
            if (failOnCommit == commitAttempts) {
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
