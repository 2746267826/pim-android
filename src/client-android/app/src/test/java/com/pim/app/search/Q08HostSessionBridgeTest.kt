package com.pim.app.search

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pim.app.ui.shell.AndroidWebMessageBridge
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.AuthSessionStore
import com.pim.core.auth.AuthTokens
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.settings.ServerSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Q08 Important 3: the Web v1 host-session frames used by /tasks and
 * /calendar. Tokens stay in the native AuthSessionStore; replies never echo
 * them into the page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Q08HostSessionBridgeTest {

    private lateinit var context: Context
    private val json = Json { ignoreUnknownKeys = true }
    private val origin = "http://127.0.0.1:5858"
    private val serverUrl = "$origin/api/v1/"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `page ready returns fixed host product and authenticated state`() = runBlocking {
        val store = TestSessionStore()
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        val bridge = bridge(store)

        val response = bridge.handleMessage(
            """{"v":1,"type":"page.ready","requestId":"req-task-1","clientNonce":"nonce-12345678"}""",
            origin,
            true,
        )

        val frame = json.parseToJsonElement(response).jsonObject
        assertEquals("host.state", frame["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("req-task-1", frame["requestId"]?.jsonPrimitive?.contentOrNull)
        assertEquals("nonce-12345678", frame["clientNonce"]?.jsonPrimitive?.contentOrNull)
        assertEquals("pim-host-windows", frame["product"]?.jsonPrimitive?.contentOrNull)
        assertEquals(origin, frame["apiOrigin"]?.jsonPrimitive?.contentOrNull)
        assertTrue(frame["authenticated"]?.jsonPrimitive?.boolean == true)
        assertTrue(
            "handshakeId must be a UUID",
            Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
                .matches(frame["handshakeId"]?.jsonPrimitive?.contentOrNull.orEmpty()),
        )
        assertFalse(response.contains(ACCESS))
        assertFalse(response.contains(REFRESH))
        assertNull(frame["accessToken"])
    }

    @Test
    fun `page refresh renews through the native coordinator without echoing tokens`() = runBlocking {
        val store = TestSessionStore()
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        var refreshedWith: Pair<String, String>? = null
        val bridge = bridge(store) { refreshToken, serverIdentity ->
            refreshedWith = refreshToken to serverIdentity
            AuthRefreshResult.Success(
                AuthTokens(NEW_ACCESS, NEW_REFRESH, FAR_FUTURE),
            )
        }

        val response = bridge.handleMessage(
            """{"v":1,"type":"page.refresh","requestId":"req-refresh-1"}""",
            origin,
            true,
        )

        val frame = json.parseToJsonElement(response).jsonObject
        assertEquals("host.refresh.result", frame["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("req-refresh-1", frame["requestId"]?.jsonPrimitive?.contentOrNull)
        assertTrue(frame["ok"]?.jsonPrimitive?.boolean == true)
        assertNull(frame["reason"])
        assertEquals(REFRESH to origin, refreshedWith)
        assertEquals(NEW_ACCESS, store.snapshot().tokens?.accessToken)
        assertFalse(response.contains(ACCESS))
        assertFalse(response.contains(REFRESH))
        assertFalse(response.contains(NEW_ACCESS))
        assertFalse(response.contains(NEW_REFRESH))
    }

    @Test
    fun `rejected page refresh reports unauthenticated and keeps no stale session`() = runBlocking {
        val store = TestSessionStore()
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        val bridge = bridge(store) { _, _ -> AuthRefreshResult.Rejected }

        val response = bridge.handleMessage(
            """{"v":1,"type":"page.refresh","requestId":"req-refresh-2"}""",
            origin,
            true,
        )

        val frame = json.parseToJsonElement(response).jsonObject
        assertEquals("host.refresh.result", frame["type"]?.jsonPrimitive?.contentOrNull)
        assertFalse(frame["ok"]?.jsonPrimitive?.boolean ?: true)
        assertEquals("unauthenticated", frame["reason"]?.jsonPrimitive?.contentOrNull)
        assertNull(store.snapshot().tokens)
        assertFalse(response.contains(ACCESS))
        assertFalse(response.contains(REFRESH))
    }

    @Test
    fun `page logout ends the current handshake and clears the native session`() = runBlocking {
        val store = TestSessionStore()
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        val bridge = bridge(store)
        val ready = bridge.handleMessage(
            """{"v":1,"type":"page.ready","requestId":"req-ready","clientNonce":"nonce-abcdefgh"}""",
            origin,
            true,
        )
        val handshakeId = json.parseToJsonElement(ready).jsonObject["handshakeId"]
            ?.jsonPrimitive?.contentOrNull

        val response = bridge.handleMessage(
            """{"v":1,"type":"page.logout","requestId":"req-logout"}""",
            origin,
            true,
        )

        val frame = json.parseToJsonElement(response).jsonObject
        assertEquals("host.session.ended", frame["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals(handshakeId, frame["handshakeId"]?.jsonPrimitive?.contentOrNull)
        assertEquals("logout", frame["reason"]?.jsonPrimitive?.contentOrNull)
        assertEquals("req-logout", frame["requestId"]?.jsonPrimitive?.contentOrNull)
        assertNull(store.snapshot().tokens)
    }

    @Test
    fun `host frames from another origin are rejected before any session read`() = runBlocking {
        val store = TestSessionStore()
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        val bridge = bridge(store)

        val response = bridge.handleMessage(
            """{"v":1,"type":"page.ready","requestId":"req-cross","clientNonce":"nonce-12345678"}""",
            "http://127.0.0.1:5859",
            true,
        )

        val frame = json.parseToJsonElement(response).jsonObject
        assertFalse(frame["ok"]?.jsonPrimitive?.boolean ?: true)
        assertEquals("server_mismatch", frame["errorCode"]?.jsonPrimitive?.contentOrNull)
        assertFalse(response.contains(ACCESS))
    }

    private fun bridge(
        store: TestSessionStore,
        refresh: suspend (String, String) -> AuthRefreshResult = { _, _ ->
            AuthRefreshResult.Rejected
        },
    ): AndroidWebMessageBridge {
        val settings = ServerSettingsStore(context, store)
        settings.setBaseUrl(serverUrl)
        return AndroidWebMessageBridge(
            serverSettingsStore = settings,
            scope = CoroutineScope(Dispatchers.Unconfined),
            authSessionStore = store,
            authRefreshCoordinator = AuthRefreshCoordinator(
                sessionStore = store,
                refreshOperation = AuthRefreshOperation { token, identity -> refresh(token, identity) },
                nowMillis = { 0L },
            ),
        )
    }

    private class TestSessionStore : AuthSessionStore {
        @Volatile
        private var current: AuthSessionSnapshot = AuthSessionSnapshot(null)

        override fun snapshot(): AuthSessionSnapshot = current

        override fun save(
            accessToken: String,
            refreshToken: String,
            expiresAtUtcMillis: Long,
            serverIdentity: String,
        ): Boolean {
            current = AuthSessionSnapshot(
                tokens = AuthTokens(accessToken, refreshToken, expiresAtUtcMillis),
                serverIdentity = serverIdentity,
            )
            return true
        }

        override fun clear(): Boolean {
            current = AuthSessionSnapshot(null)
            return true
        }
    }

    private companion object {
        const val ACCESS = "q08-native-access-token"
        const val REFRESH = "q08-native-refresh-token"
        const val NEW_ACCESS = "q08-native-access-rotated"
        const val NEW_REFRESH = "q08-native-refresh-rotated"
        const val FAR_FUTURE = 4_102_444_800_000L
    }
}
