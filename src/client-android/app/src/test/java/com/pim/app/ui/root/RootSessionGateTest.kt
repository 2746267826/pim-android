package com.pim.app.ui.root

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.settings.ServerSettingsStore
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RootSessionGateTest {
    private lateinit var context: Context
    private var nowMillis = 1_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.getSharedPreferences(AUTH_PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        nowMillis = 1_000L
    }

    @Test
    fun blankServerNeedsSetup() {
        val fixture = fixture()

        assertEquals(RootGateState.NeedsServer, fixture.gate.current())
    }

    @Test
    fun configuredServerWithoutSessionNeedsLoginAndKeepsKnownUsername() {
        val fixture = fixture()
        fixture.settings.setBaseUrl(SERVER_A_URL)
        fixture.settings.rememberLoginUsername("alice", SERVER_A_IDENTITY)

        assertEquals(RootGateState.NeedsLogin("alice"), fixture.gate.current())
    }

    @Test
    fun boundExpiredSessionStaysReadyForOfflineUse() {
        val fixture = fixture()
        fixture.settings.setBaseUrl(SERVER_A_URL)
        check(fixture.tokens.save("access-a", "refresh-a", 2_000L, SERVER_A_IDENTITY))
        nowMillis = 3_000L

        assertEquals(RootGateState.Ready, fixture.gate.current())
    }

    @Test
    fun restoreNetworkFailureKeepsOfflineSession() = runBlocking {
        val fixture = fixture(
            refresh = AuthRefreshOperation { _, _ -> throw IOException("offline") }
        )
        fixture.settings.setBaseUrl(SERVER_A_URL)
        check(fixture.tokens.save("access-a", "refresh-a", 2_000L, SERVER_A_IDENTITY))
        nowMillis = 3_000L

        fixture.gate.refreshIfSessionExpired()

        assertEquals(RootGateState.Ready, fixture.gate.current())
        assertEquals("access-a", fixture.tokens.snapshot().tokens?.accessToken)
    }

    @Test
    fun restoreRejectionClearsSessionAndReturnsToLoginWithUsername() = runBlocking {
        val fixture = fixture(
            refresh = AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }
        )
        fixture.settings.setBaseUrl(SERVER_A_URL)
        fixture.settings.rememberLoginUsername("alice", SERVER_A_IDENTITY)
        check(fixture.tokens.save("access-a", "refresh-a", 2_000L, SERVER_A_IDENTITY))
        nowMillis = 3_000L

        fixture.gate.refreshIfSessionExpired()

        assertNull(fixture.tokens.snapshot().tokens)
        assertEquals(RootGateState.NeedsLogin("alice"), fixture.gate.current())
    }

    @Test
    fun sessionBoundToAnotherServerNeedsLogin() {
        val fixture = fixture()
        fixture.settings.setBaseUrl(SERVER_A_URL)
        check(fixture.tokens.save("access-b", "refresh-b", Long.MAX_VALUE, SERVER_B_IDENTITY))

        assertEquals(RootGateState.NeedsLogin(null), fixture.gate.current())
    }

    @Test
    fun serverSwitchClearsOldSessionAndDoesNotBorrowItsUsername() {
        val fixture = fixture()
        fixture.settings.setBaseUrl(SERVER_A_URL)
        fixture.settings.rememberLoginUsername("alice", SERVER_A_IDENTITY)
        check(fixture.tokens.save("access-a", "refresh-a", Long.MAX_VALUE, SERVER_A_IDENTITY))

        fixture.settings.setBaseUrl(SERVER_B_URL)

        assertNull(fixture.tokens.snapshot().tokens)
        assertEquals(RootGateState.NeedsLogin(null), fixture.gate.current())
    }

    private fun fixture(
        refresh: AuthRefreshOperation = AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }
    ): Fixture {
        val tokens = TokenManager(
            securePreferencesFactory = TestSecurePreferencesFactory(
                context.getSharedPreferences(AUTH_PREFS, Context.MODE_PRIVATE)
            ),
            nowMillis = { nowMillis }
        )
        val settings = ServerSettingsStore(context, tokens)
        val coordinator = AuthRefreshCoordinator(tokens, refresh, nowMillis = { nowMillis })
        return Fixture(
            tokens = tokens,
            settings = settings,
            gate = RootSessionGate(settings, tokens, coordinator)
        )
    }

    private data class Fixture(
        val tokens: TokenManager,
        val settings: ServerSettingsStore,
        val gate: RootSessionGate
    )

    private companion object {
        const val AUTH_PREFS = "root_session_gate_auth_test"
        const val SERVER_A_URL = "https://server-a.example/api/v1/"
        const val SERVER_B_URL = "https://server-b.example/api/v1/"
        const val SERVER_A_IDENTITY = "https://server-a.example"
        const val SERVER_B_IDENTITY = "https://server-b.example"
    }
}

private class TestSecurePreferencesFactory(
    private val preferences: SharedPreferences
) : SecurePreferencesFactory {
    override fun open(): SharedPreferences = preferences
}
