package com.pim.app.network

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.contract.RefreshRequest
import com.pim.core.contract.SetupInitializeRequest
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.AuthInterceptor
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.settings.ServerSettingsStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SetupApiServiceProviderTest {
    private lateinit var context: Context
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun setupStatusUsesRootPathAndNeverSendsAnExistingAccountToken() = runBlocking {
        val settings = settingsWithStoredAccountToken()
        val provider = apiClientProvider(settings)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"needsSetup":true}""")
        )

        val response = provider.setupApiServiceForServer(settings.trustedOrigin()).getSetupStatus()

        assertTrue(response.needsSetup)
        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/api/setup/status", recorded.path)
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun setupInitializeUsesRootPathAndTheContractBody() = runBlocking {
        val settings = settingsWithStoredAccountToken()
        val provider = apiClientProvider(settings)

        server.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"code":0,"data":"管理员已创建","message":"ok","timestamp":"2026-12-04T00:00:00Z"}"""
                )
        )

        val request = SetupInitializeRequest(
            token = "bootstrap-token",
            username = "root",
            password = "correct-horse",
        )
        val response = provider
            .setupApiServiceForServer(settings.trustedOrigin())
            .initializeSetup(request)

        assertEquals(0, response.code)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/setup/initialize", recorded.path)
        assertNull(recorded.getHeader("Authorization"))
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals(setOf("token", "username", "password"), body.keys)
        assertEquals("bootstrap-token", body.getValue("token").jsonPrimitive.content)
        assertEquals("root", body.getValue("username").jsonPrimitive.content)
        assertEquals("correct-horse", body.getValue("password").jsonPrimitive.content)
    }

    @Test
    fun existingApiEndpointsStayUnderApiV1() = runBlocking {
        val settings = settingsWithStoredAccountToken()
        val provider = apiClientProvider(settings)
        server.enqueue(MockResponse().setResponseCode(401))

        val response = provider
            .refreshApiServiceForServer(settings.trustedOrigin())
            .refresh(RefreshRequest(refreshToken = "refresh-token"))

        assertEquals(401, response.code())
        assertEquals("/api/v1/auth/refresh", server.takeRequest().path)
    }

    @Test
    fun ambiguousOrInvalidServerIdentityIsRejectedBeforeAnyRequest() {
        val settings = settingsWithStoredAccountToken()
        val provider = apiClientProvider(settings)

        listOf(
            "https://server-a.example/api/v1/",
            "https://server-a.example?redirect=https://server-b.example",
            "https://user:pass@server-a.example",
        ).forEach { identity ->
            assertThrows(IllegalArgumentException::class.java) {
                provider.setupApiServiceForServer(identity)
            }
        }
        assertEquals(0, server.requestCount)
    }

    private fun settingsWithStoredAccountToken(): ServerSettingsStore {
        val tokenManager = TokenManager(
            securePreferencesFactory = TestSecurePreferencesFactory(
                context.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE)
            ),
            nowMillis = { 1_000L },
        )
        val settings = ServerSettingsStore(context, tokenManager)
        val baseUrl = server.url("/api/v1/").toString()
        settings.setBaseUrl(baseUrl)
        assertTrue(
            tokenManager.saveTokens(
                accessToken = "stale-account-token",
                refreshToken = "stale-refresh-token",
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = baseUrl,
                ownerId = "11111111-1111-4111-8111-111111111111",
                ownerName = "alice",
            )
        )
        return settings
    }

    private fun apiClientProvider(settings: ServerSettingsStore): ApiClientProvider {
        val tokenManager = settings.let {
            // The same secure prefs are used by the settings store's session store; reading the
            // persisted token here keeps the authenticated client intentionally "stale".
            TokenManager(
                securePreferencesFactory = TestSecurePreferencesFactory(
                    context.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE)
                ),
                nowMillis = { 1_000L },
            )
        }
        val refreshCoordinator = AuthRefreshCoordinator(
            tokenManager,
            AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected },
        )
        val authenticatedClient = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(tokenManager, refreshCoordinator, settings))
            .build()
        return ApiClientProvider(
            okHttpClient = authenticatedClient,
            json = Json { ignoreUnknownKeys = true },
            settingsStore = settings,
        )
    }

    private fun ServerSettingsStore.trustedOrigin(): String =
        com.pim.core.settings.PimServerEndpoints.from(getBaseUrl()).trustedOrigin

    private companion object {
        const val AUTH_PREFS_NAME = "setup_api_provider_auth_test"
    }
}

private class TestSecurePreferencesFactory(
    private val preferences: SharedPreferences
) : SecurePreferencesFactory {
    override fun open(): SharedPreferences = preferences
}
