package com.pim.app.ui.root

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.pim.app.MainActivity
import com.pim.core.auth.TokenManager
import dagger.hilt.android.EntryPointAccessors
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

class L09FirstRunLoginFlowTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private lateinit var server: MockWebServer
    private lateinit var dispatcher: IsolatedAuthDispatcher
    private var serverStopped = false

    @get:Rule
    val rules: RuleChain = RuleChain
        .outerRule(object : ExternalResource() {
            override fun before() {
                val context = ApplicationProvider.getApplicationContext<Context>()
                context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .commit()
                EntryPointAccessors.fromApplication(
                    context,
                    RootSessionTestEntryPoint::class.java
                ).tokenManager().clear()
            }
        })
        .around(compose)

    @Before
    fun startServer() {
        dispatcher = IsolatedAuthDispatcher()
        server = MockWebServer()
        server.dispatcher = dispatcher
        server.start()
        serverStopped = false
    }

    @After
    fun stopServer() {
        if (!serverStopped) server.shutdown()
    }

    @Test
    fun firstRunConnectLoginRenewsSameAccountThenSecondAccountKeepsDataAndSessionIsolated() {
        connectFirstRunAndLogin("alice", "alice-pass")

        val aliceSession = freshTokens().snapshot()
        assertEquals("alice", aliceSession.ownerName)
        assertNotNull(aliceSession.tokens)

        openAliceNotes()
        val firstAliceAccess = checkNotNull(dispatcher.lastNotesAuthorization)
            .removePrefix("Bearer ")
        val firstAliceMessage = directNotes(firstAliceAccess)
        assertEquals(200, firstAliceMessage.first)
        assertTrue(firstAliceMessage.second.contains("Alice 的云端笔记"))

        dispatcher.expireAccess(firstAliceAccess)
        clickCloudRefresh()
        compose.waitUntil(30_000) {
            dispatcher.refreshCalls >= 1 &&
                dispatcher.notesCalls >= 2 &&
                dispatcher.lastNotesAuthorization != "Bearer $firstAliceAccess"
        }
        assertEquals("alice", freshTokens().snapshot().ownerName)
        assertTrue(freshTokens().snapshot().tokens?.accessToken != firstAliceAccess)
        compose.onNodeWithText("Alice 的云端笔记").performScrollTo().assertIsDisplayed()

        val refreshedAliceAccess = checkNotNull(dispatcher.lastNotesAuthorization)
            .removePrefix("Bearer ")
        val refreshedAliceMessage = directNotes(refreshedAliceAccess)
        assertEquals(200, refreshedAliceMessage.first)
        assertTrue(refreshedAliceMessage.second.contains("Alice 的云端笔记"))

        compose.activityRule.scenario.recreate()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("alice", freshTokens().snapshot().ownerName)

        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.onNodeWithText("退出登录").performScrollTo().performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("login-username").assertTextContains("alice")

        compose.onNodeWithTag("login-username").performTextReplacement("bob")
        compose.onNodeWithTag("login-password").performTextReplacement("bob-pass")
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("login-submit").performScrollTo().performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty() &&
                freshTokens().snapshot().ownerName == "bob"
        }

        compose.onNodeWithTag("pim-nav-notes").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("notes-library").fetchSemanticsNodes().isNotEmpty()
        }
        clickCloudRefresh()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithText("Bob 的云端笔记").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithText("Alice 的云端笔记").fetchSemanticsNodes().isEmpty()
        }
        val bobAuthorization = checkNotNull(dispatcher.lastNotesAuthorization)
        assertTrue(bobAuthorization.startsWith("Bearer access-bob-"))

        val oldAliceStillOwnsOnlyAliceData = directNotes(refreshedAliceAccess)
        assertEquals(200, oldAliceStillOwnsOnlyAliceData.first)
        assertTrue(oldAliceStillOwnsOnlyAliceData.second.contains("Alice 的云端笔记"))
        assertFalse(oldAliceStillOwnsOnlyAliceData.second.contains("Bob 的云端笔记"))

        assertEquals("bob", freshTokens().snapshot().ownerName)
        assertTrue(freshTokens().snapshot().tokens?.accessToken?.startsWith("access-bob-") == true)
    }

    @Test
    fun firstRunAndSettingsMountTheSameServerAndLoginForms() {
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("first-run-server").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("server-connection-form").assertExists()

        // Validation is the same shared state logic on the formal first-run entry.
        compose.onNodeWithTag("first-run-server").performTextReplacement("not-a-url")
        compose.onNodeWithTag("first-run-connect").performScrollTo().performClick()
        compose.onNodeWithTag("first-run-error")
            .assertTextContains("地址问题：地址格式不正确")
        assertEquals("", persistedBaseUrl())

        // While the probe is pending, the draft is not persisted and the login
        // form must not be shown for an unverified address.
        dispatcher.probeDelayMillis = 5_000
        compose.onNodeWithTag("first-run-server").performTextReplacement(mockBaseUrl())
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("first-run-connect").performScrollTo().performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("server-connection-status").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("server-connection-status").assertTextContains("正在连接…")
        assertTrue(
            "pending first-run probe must not publish the address",
            persistedBaseUrl().isBlank(),
        )
        assertTrue(
            "pending first-run probe must not expose the login form",
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isEmpty(),
        )

        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty()
        }
        dispatcher.probeDelayMillis = 0
        compose.onNodeWithTag("account-credentials-form").assertExists()
        compose.onNodeWithTag("login-username").performTextReplacement("alice")
        compose.onNodeWithTag("login-password").performTextReplacement("alice-pass")
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("login-submit").performScrollTo().performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty() &&
                freshTokens().snapshot().ownerName == "alice"
        }

        // The formal Settings entry mounts the same address form and status tag.
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("settings-api-address").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("server-connection-form").assertExists()
        compose.onNodeWithTag("settings-api-address").performScrollTo()
            .performTextReplacement("not-a-url")
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithTag("settings-api-error")
            .assertTextContains("地址问题：地址格式不正确")

        compose.onNodeWithTag("settings-api-address").performTextReplacement(mockBaseUrl())
        dispatcher.probeFail = true
        compose.onNodeWithText("测试连接", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitUntil(60_000) {
            val status = textOf("server-connection-status")
            status.isNotBlank() && !status.contains("正在") && !status.contains("连接成功")
        }

        dispatcher.probeFail = false
        compose.onNodeWithText("测试连接", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitUntil(60_000) {
            textOf("server-connection-status").contains("连接成功")
        }
    }

    @Test
    fun expiredSessionOfflineRestartKeepsTheOriginalAccountAndEntersToday() {
        dispatcher.loginExpirySeconds = 2L
        connectFirstRunAndLogin("alice", "alice-pass")

        val expiresAt = checkNotNull(freshTokens().snapshot().tokens).expiresAtUtcMillis
        compose.waitUntil(10_000) { System.currentTimeMillis() > expiresAt }

        serverStopped = true
        server.shutdown()
        compose.activityRule.scenario.recreate()

        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "Offline restart must not fall back to the login gate",
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isEmpty()
        )
        assertEquals("alice", freshTokens().snapshot().ownerName)
        assertTrue(freshTokens().snapshot().tokens?.accessToken?.startsWith("access-alice-") == true)
    }

    @Test
    fun rejectedRefreshReturnsToLoginForTheSameAccount() {
        connectFirstRunAndLogin("alice", "alice-pass")
        openAliceNotes()
        val access = checkNotNull(dispatcher.lastNotesAuthorization).removePrefix("Bearer ")

        dispatcher.rejectRefresh = true
        dispatcher.expireAccess(access)
        clickCloudRefresh()

        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("login-username").assertTextContains("alice")
        assertNull(freshTokens().snapshot().tokens)
    }

    private fun connectFirstRunAndLogin(username: String, password: String) {
        compose.waitUntil(20_000) {
            compose.onAllNodesWithTag("first-run-server").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("first-run-server")
            .performTextReplacement(mockBaseUrl())
        compose.onNodeWithTag("first-run-server").assertTextContains(mockBaseUrl())
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("first-run-connect").performScrollTo().performClick()

        runCatching {
            compose.waitUntil(30_000) {
                compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty() ||
                    compose.onAllNodesWithTag("first-run-error").fetchSemanticsNodes().isNotEmpty()
            }
        }
        assertTrue(
            "first-run connect failed: ${firstRunError()}; " +
                "persisted=${persistedBaseUrl()}; requests=${dispatcher.requestsSnapshot()}",
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty()
        )
        assertTrue(
            "Android first-run/login must not expose a registration entry",
            compose.onAllNodesWithText("注册").fetchSemanticsNodes().isEmpty()
        )
        compose.onNodeWithTag("login-username").performTextReplacement(username)
        compose.onNodeWithTag("login-password").performTextReplacement(password)
        compose.onNodeWithTag("login-password-toggle").performClick()
        compose.onNodeWithTag("login-password-toggle").performClick()
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("login-submit").performScrollTo().performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty() &&
                freshTokens().snapshot().ownerName == username
        }
    }

    private fun openAliceNotes() {
        compose.onNodeWithTag("pim-nav-notes").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("notes-library").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-library")
            .performScrollToNode(hasTestTag("notes-cloud-refresh"))
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("notes-cloud-refresh").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(30_000) {
            compose.onAllNodesWithText("Alice 的云端笔记").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(dispatcher.lastNotesAuthorization?.startsWith("Bearer access-alice-") == true)
    }

    private fun clickCloudRefresh() {
        compose.onNodeWithTag("notes-library")
            .performScrollToNode(hasTestTag("notes-cloud-refresh"))
        compose.waitUntil(30_000) {
            runCatching {
                compose.onNodeWithTag("notes-cloud-refresh")
                    .performScrollTo()
                    .performClick()
            }.isSuccess
        }
    }

    private fun freshTokens(): TokenManager =
        TokenManager(ApplicationProvider.getApplicationContext<Context>())

    private fun persistedBaseUrl(): String = EntryPointAccessors.fromApplication(
        ApplicationProvider.getApplicationContext<Context>(),
        RootSessionTestEntryPoint::class.java
    ).serverSettingsStore().getBaseUrl()

    private fun mockBaseUrl(): String = "http://127.0.0.1:${server.port}/api/v1/"

    private fun firstRunError(): String {
        val node = compose.onAllNodesWithTag("first-run-error").fetchSemanticsNodes().firstOrNull()
            ?: return "no first-run error text"
        return node.config.getOrNull(SemanticsProperties.Text)
            ?.joinToString(separator = " ") { it.text }
            .orEmpty()
    }

    private fun textOf(tag: String): String {
        val node = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull() ?: return ""
        return node.config.getOrNull(SemanticsProperties.Text)
            ?.joinToString(separator = " ") { it.text }
            .orEmpty()
    }

    private fun directNotes(accessToken: String): Pair<Int, String> {
        val request = Request.Builder()
            .url("${mockBaseUrl()}native-notes?offset=0&limit=20")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        return OkHttpClient().newCall(request).execute().use { response ->
            response.code to response.body?.string().orEmpty()
        }
    }
}

private class IsolatedAuthDispatcher : Dispatcher() {
    private val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val accessToAccount = mutableMapOf<String, String>()
    private val revokedAccess = mutableSetOf<String>()
    private val refreshToAccount = mutableMapOf<String, String>()
    private var tokenSequence = 0
    var loginCalls = 0
        private set
    var refreshCalls = 0
        private set
    var notesCalls = 0
        private set
    @Volatile
    var loginExpirySeconds = 300L
    @Volatile
    var rejectRefresh = false
    @Volatile
    var lastNotesAuthorization: String? = null
        private set
    @Volatile
    var probeDelayMillis = 0L
    @Volatile
    var probeFail = false

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += "${request.method} ${request.requestUrl?.encodedPath}"
        val path = request.requestUrl?.encodedPath ?: return notFound()
        return when {
            request.method == "GET" && path == "/api/version" -> {
                if (probeDelayMillis > 0) Thread.sleep(probeDelayMillis)
                if (probeFail) {
                    json(
                        """{"code":503,"message":"probe unavailable","data":null,"timestamp":"2026-12-02T00:00:00Z"}""",
                        code = 503,
                    )
                } else {
                    json(
                        """{"version":"26.12.0","capabilities":["mobileItemResultsV1","androidEmbedV1"]}"""
                    )
                }
            }
            request.method == "GET" && path == "/" -> MockResponse()
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody("<!doctype html><html><body><div id=\"root\"></div></body></html>")
            request.method == "POST" && path == "/api/v1/auth/login" -> login(request)
            request.method == "POST" && path == "/api/v1/auth/refresh" -> refresh(request)
            request.method == "GET" && path == "/api/v1/native-notes" -> notes(request)
            request.method == "GET" && path == "/api/v1/status/summary" -> {
                val accessToken = request.getHeader("Authorization")
                    ?.removePrefix("Bearer ")
                    ?.trim()
                    .orEmpty()
                if (accessToken in accessToAccount) {
                    json("""{"code":0,"message":"ok","data":{},"timestamp":"2026-12-02T00:00:00Z"}""")
                } else {
                    unauthorized()
                }
            }
            else -> notFound()
        }
    }

    fun expireAccess(accessToken: String) {
        revokedAccess += accessToken
    }

    fun requestsSnapshot(): List<String> = synchronized(requests) { requests.toList() }

    private fun login(request: RecordedRequest): MockResponse {
        loginCalls++
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val username = body["username"]?.jsonPrimitive?.content.orEmpty()
        if (username != "alice" && username != "bob") return unauthorized()
        return authResponse(issueTokens(username, loginExpirySeconds))
    }

    private fun refresh(request: RecordedRequest): MockResponse {
        refreshCalls++
        if (rejectRefresh) return unauthorized()
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val refreshToken = body["refreshToken"]?.jsonPrimitive?.content.orEmpty()
        val account = refreshToAccount.remove(refreshToken) ?: return unauthorized()
        return authResponse(issueTokens(account, 300L))
    }

    private fun notes(request: RecordedRequest): MockResponse {
        notesCalls++
        val authorization = request.getHeader("Authorization")
        lastNotesAuthorization = authorization
        val accessToken = authorization?.removePrefix("Bearer ")?.trim().orEmpty()
        if (accessToken in revokedAccess) return unauthorized()
        val account = accessToAccount[accessToken] ?: return unauthorized()
        val note = if (account == "alice") {
            NoteFixture(
                noteId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                versionId = "aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa",
                title = "Alice 的云端笔记"
            )
        } else {
            NoteFixture(
                noteId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                versionId = "bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb",
                title = "Bob 的云端笔记"
            )
        }
        return json(
            """{"code":0,"message":"ok","data":{"items":[{"audio":{"recordingCount":0,"sampleRate":16000,"totalDurationMilliseconds":0,"totalSamples":0},"createdAt":"2026-12-02T00:00:00Z","currentVersionId":"${note.versionId}","hasConflict":false,"lastModifiedAt":"2026-12-02T00:00:00Z","noteId":"${note.noteId}","processing":{"organizationState":"NotApplicable","state":"Completed","transcriptionState":"NotApplicable","uploadCreatedAt":"2026-12-02T00:00:00Z","uploadPhase":"Uploaded"},"title":"${note.title}"}],"offset":0,"total":1},"timestamp":"2026-12-02T00:00:00Z"}"""
        )
    }

    private fun issueTokens(account: String, expirySeconds: Long): IssuedTokens {
        tokenSequence++
        val access = "access-$account-$tokenSequence"
        val refresh = "refresh-$account-$tokenSequence"
        accessToAccount[access] = account
        refreshToAccount.entries.removeAll { it.value == account }
        refreshToAccount[refresh] = account
        return IssuedTokens(
            account = account,
            access = access,
            refresh = refresh,
            expiresAt = Instant.now().plusSeconds(expirySeconds).toString()
        )
    }

    private fun authResponse(tokens: IssuedTokens): MockResponse {
        val userId = if (tokens.account == "alice") {
            "11111111-1111-4111-8111-111111111111"
        } else {
            "22222222-2222-4222-8222-222222222222"
        }
        val displayName = if (tokens.account == "alice") "Alice" else "Bob"
        return json(
            """{"code":0,"message":"ok","data":{"accessToken":"${tokens.access}","expiresAt":"${tokens.expiresAt}","refreshToken":"${tokens.refresh}","user":{"displayName":"$displayName","id":"$userId","role":"user","username":"${tokens.account}"}},"timestamp":"2026-12-02T00:00:00Z"}"""
        )
    }

    private fun unauthorized(): MockResponse = json(
        """{"code":401,"message":"unauthorized","data":null,"timestamp":"2026-12-02T00:00:00Z"}""",
        code = 401
    )

    private fun notFound(): MockResponse = json(
        """{"code":404,"message":"not found","data":null,"timestamp":"2026-12-02T00:00:00Z"}""",
        code = 404
    )

    private fun json(body: String, code: Int = 200): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json; charset=utf-8")
        .setBody(body)

    private data class IssuedTokens(
        val account: String,
        val access: String,
        val refresh: String,
        val expiresAt: String
    )

    private data class NoteFixture(
        val noteId: String,
        val versionId: String,
        val title: String
    )
}
