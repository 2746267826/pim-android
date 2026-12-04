package com.pim.app.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.AuthSessionStore
import com.pim.core.auth.ServerBoundSetupResult
import com.pim.core.auth.ServerBoundSetupTransport
import com.pim.core.contract.SetupInitializeRequest
import com.pim.core.contract.SetupStatusResponse
import com.pim.core.contract.StringApiResponse
import com.pim.core.di.CoreModule
import com.pim.core.settings.ServerSettingsStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ServerBoundSetupProductionWiringTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun awayAndBackSwitchDuringStatusMakesProductionWiringStale() = runBlocking {
        val settings = ServerSettingsStore(context, EmptySessionStore)
        settings.setBaseUrl(SERVER_A_URL)
        val transport = object : ServerBoundSetupTransport {
            override suspend fun getStatus(serverIdentity: String): SetupStatusResponse {
                assertEquals(SERVER_A_IDENTITY, serverIdentity)
                settings.setBaseUrl(SERVER_B_URL)
                settings.setBaseUrl(SERVER_A_URL)
                return SetupStatusResponse(needsSetup = true)
            }

            override suspend fun initialize(
                serverIdentity: String,
                request: SetupInitializeRequest
            ): StringApiResponse = error("not used")
        }
        val coordinator = CoreModule.provideServerBoundSetupCoordinator(settings, transport)

        assertEquals(ServerBoundSetupResult.StaleServer, coordinator.getStatus())
    }

    private companion object {
        const val SERVER_A_URL = "https://server-a.example/api/v1/"
        const val SERVER_B_URL = "https://server-b.example/api/v1/"
        const val SERVER_A_IDENTITY = "https://server-a.example"
    }
}

private object EmptySessionStore : AuthSessionStore {
    override fun snapshot(): AuthSessionSnapshot = AuthSessionSnapshot(tokens = null)

    override fun save(
        accessToken: String,
        refreshToken: String,
        expiresAtUtcMillis: Long,
        serverIdentity: String
    ): Boolean = true

    override fun clear(): Boolean = true
}
