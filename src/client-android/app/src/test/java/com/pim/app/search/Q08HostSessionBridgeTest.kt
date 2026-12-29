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
import java.nio.charset.StandardCharsets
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
    fun `page logout attempts device subscription revoke while the authenticated session exists`() = runBlocking {
        val store = TestSessionStore()
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        var revokeSawAuthenticatedSession = false
        val bridge = bridge(store, beforeLogout = {
            revokeSawAuthenticatedSession = store.snapshot().tokens != null
        })
        bridge.handleMessage(LEGAL_PAGE_READY, origin, true)

        bridge.handleMessage(
            """{"v":1,"type":"page.logout","requestId":"req-logout-revoke"}""",
            origin,
            true,
        )

        assertTrue(revokeSawAuthenticatedSession)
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

    @Test
    fun `frameAtUtf8LimitIsAcceptedButOneByteOverIsRejectedBeforeSessionRead`() = runBlocking {
        val store = TestSessionStore()
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        val bridge = bridge(store)
        val atLimit = paddedHostFrame(4096)
        assertEquals(4096, atLimit.toByteArray(StandardCharsets.UTF_8).size)

        val accepted = bridge.handleMessage(atLimit, origin, true)

        assertEquals(
            "host.state",
            json.parseToJsonElement(accepted).jsonObject["type"]?.jsonPrimitive?.contentOrNull,
        )
        val readsAfterAccepted = store.snapshotCalls
        val overLimit = paddedHostFrame(4097)
        assertEquals(4097, overLimit.toByteArray(StandardCharsets.UTF_8).size)

        val rejected = bridge.handleMessage(overLimit, origin, true)

        assertInvalidRequest(rejected)
        assertEquals(
            "4097-byte host frame must be rejected before any session read",
            readsAfterAccepted,
            store.snapshotCalls,
        )
    }

    @Test
    fun `pageFrameTypesRejectUnknownFieldsBeforeSessionRead`() = runBlocking {
        val store = TestSessionStore()
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        var refreshCalls = 0
        val bridge = bridge(store) { _, _ ->
            refreshCalls += 1
            AuthRefreshResult.Success(AuthTokens(NEW_ACCESS, NEW_REFRESH, FAR_FUTURE))
        }

        val readyReads = store.snapshotCalls
        val ready = bridge.handleMessage(
            """{"v":1,"type":"page.ready","requestId":"req-extra-ready","clientNonce":"nonce-12345678","extra":"x"}""",
            origin,
            true,
        )
        assertInvalidRequest(ready)
        assertEquals(readyReads, store.snapshotCalls)

        val refreshReads = store.snapshotCalls
        val refresh = bridge.handleMessage(
            """{"v":1,"type":"page.refresh","requestId":"req-extra-refresh","extra":"x"}""",
            origin,
            true,
        )
        assertInvalidRequest(refresh)
        assertEquals(refreshReads, store.snapshotCalls)
        assertEquals(0, refreshCalls)

        val readyOk = bridge.handleMessage(LEGAL_PAGE_READY, origin, true)
        assertEquals(
            "host.state",
            json.parseToJsonElement(readyOk).jsonObject["type"]?.jsonPrimitive?.contentOrNull,
        )
        val clearsBefore = store.clearCalls
        val logoutReads = store.snapshotCalls
        val logout = bridge.handleMessage(
            """{"v":1,"type":"page.logout","requestId":"req-extra-logout","extra":"x"}""",
            origin,
            true,
        )
        assertInvalidRequest(logout)
        assertEquals("unknown logout field must not clear the session", clearsBefore, store.clearCalls)
        assertEquals(logoutReads, store.snapshotCalls)
        assertTrue(store.snapshot().tokens != null)
    }

    private fun assertInvalidRequest(response: String) {
        val frame = json.parseToJsonElement(response).jsonObject
        assertEquals("invalid_request", frame["errorCode"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `hostFrameWrongValueTypesAreRejectedBeforeSessionOperations`() = runBlocking {
        val store = TestSessionStore()
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        var refreshCalls = 0
        val bridge = bridge(store) { _, _ ->
            refreshCalls += 1
            AuthRefreshResult.Success(AuthTokens(NEW_ACCESS, NEW_REFRESH, FAR_FUTURE))
        }

        // v as string "1": must not pass as protocol version 1, no session read.
        val readsAfterSave = store.snapshotCalls
        val stringV = bridge.handleMessage(
            """{"v":"1","type":"page.ready","requestId":"req-type-vstr","clientNonce":"nonce-12345678"}""",
            origin,
            true,
        )
        assertInvalidRequest(stringV)
        assertEquals("string v must be rejected before any session read", readsAfterSave, store.snapshotCalls)

        // v as boolean true: must not pass, no session read.
        val boolV = bridge.handleMessage(
            """{"v":true,"type":"page.ready","requestId":"req-type-vbool","clientNonce":"nonce-12345678"}""",
            origin,
            true,
        )
        assertInvalidRequest(boolV)
        assertEquals("boolean v must be rejected before any session read", readsAfterSave, store.snapshotCalls)

        // clientNonce as number whose text matches the nonce regex.
        val numericNonce = bridge.handleMessage(
            """{"v":1,"type":"page.ready","requestId":"req-type-nonce","clientNonce":12345678}""",
            origin,
            true,
        )
        assertInvalidRequest(numericNonce)
        assertEquals("numeric clientNonce must be rejected before any session read", readsAfterSave, store.snapshotCalls)

        // Establish a real handshake so logout has a valid target.
        val ready = bridge.handleMessage(LEGAL_PAGE_READY, origin, true)
        assertEquals(
            "host.state",
            json.parseToJsonElement(ready).jsonObject["type"]?.jsonPrimitive?.contentOrNull,
        )

        // requestId as number on refresh: no session read, no coordinator call.
        val readsBeforeRefresh = store.snapshotCalls
        val numericRefresh = bridge.handleMessage(
            """{"v":1,"type":"page.refresh","requestId":12345678}""",
            origin,
            true,
        )
        assertInvalidRequest(numericRefresh)
        assertEquals("numeric requestId must be rejected before any session read", readsBeforeRefresh, store.snapshotCalls)
        assertEquals(0, refreshCalls)

        // requestId as boolean on refresh: same rejection.
        val boolRefresh = bridge.handleMessage(
            """{"v":1,"type":"page.refresh","requestId":true}""",
            origin,
            true,
        )
        assertInvalidRequest(boolRefresh)
        assertEquals("boolean requestId must be rejected before any session read", readsBeforeRefresh, store.snapshotCalls)
        assertEquals(0, refreshCalls)

        // requestId as number on logout: no clear.
        val clearsBefore = store.clearCalls
        val numericLogout = bridge.handleMessage(
            """{"v":1,"type":"page.logout","requestId":12345678}""",
            origin,
            true,
        )
        assertInvalidRequest(numericLogout)
        assertEquals("numeric requestId logout must not clear the session", clearsBefore, store.clearCalls)
    }

    @Test
    fun `pageLogoutFailureDoesNotReportSessionEndedWhenClearFails`() = runBlocking {
        val store = TestSessionStore(clearResult = false)
        store.save(ACCESS, REFRESH, FAR_FUTURE, origin)
        val bridge = bridge(store)
        val ready = bridge.handleMessage(LEGAL_PAGE_READY, origin, true)
        val readyFrame = json.parseToJsonElement(ready).jsonObject
        assertEquals("host.state", readyFrame["type"]?.jsonPrimitive?.contentOrNull)
        val handshakeId = readyFrame["handshakeId"]?.jsonPrimitive?.contentOrNull
        assertTrue(handshakeId != null)

        val response = bridge.handleMessage(
            """{"v":1,"type":"page.logout","requestId":"req-logout-fail"}""",
            origin,
            true,
        )

        val frame = json.parseToJsonElement(response).jsonObject
        val responseType = frame["type"]?.jsonPrimitive?.contentOrNull
        assertFalse(
            "failed persist clear must not report host.session.ended, got type=$responseType",
            responseType == "host.session.ended",
        )
        assertEquals(
            "host_logout_failed",
            frame["errorCode"]?.jsonPrimitive?.contentOrNull,
        )
        assertFalse(frame["ok"]?.jsonPrimitive?.boolean ?: true)
    }

    private fun paddedHostFrame(size: Int): String {
        val baseBytes = LEGAL_PAGE_READY.toByteArray(StandardCharsets.UTF_8).size
        require(size >= baseBytes) { "host frame size $size is smaller than the legal frame" }
        return LEGAL_PAGE_READY + " ".repeat(size - baseBytes)
    }

    private fun bridge(
        store: TestSessionStore,
        beforeLogout: (suspend () -> Unit)? = null,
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
            beforeLogout = beforeLogout,
        )
    }

    private class TestSessionStore(
        private val clearResult: Boolean = true,
    ) : AuthSessionStore {
        @Volatile
        private var current: AuthSessionSnapshot = AuthSessionSnapshot(null)

        @Volatile
        var snapshotCalls: Int = 0
            private set

        @Volatile
        var clearCalls: Int = 0
            private set

        override fun snapshot(): AuthSessionSnapshot {
            snapshotCalls += 1
            return current
        }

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
            clearCalls += 1
            current = AuthSessionSnapshot(null)
            return clearResult
        }
    }

    private companion object {
        const val ACCESS = "q08-native-access-token"
        const val REFRESH = "q08-native-refresh-token"
        const val NEW_ACCESS = "q08-native-access-rotated"
        const val NEW_REFRESH = "q08-native-refresh-rotated"
        const val FAR_FUTURE = 4_102_444_800_000L
        const val LEGAL_PAGE_READY =
            """{"v":1,"type":"page.ready","requestId":"req-limit","clientNonce":"nonce-12345678"}"""
    }
}
