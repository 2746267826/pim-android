package com.pim.app.ui.account

import android.content.Intent
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.PimAndroidJUnitRunner
import dagger.hilt.android.EntryPointAccessors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runner.Description
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class Q01AccountGateAcceptanceTest {
    private val accountGateActivityRule = ActivityScenarioRule<MainActivity>(
        Intent(
            InstrumentationRegistry.getInstrumentation().targetContext,
            MainActivity::class.java,
        ).putExtra(PimAndroidJUnitRunner.EXTRA_REQUIRE_ACCOUNT_GATE, true)
    )
    private val compose: AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity> =
        AndroidComposeTestRule(
            activityRule = accountGateActivityRule,
            activityProvider = ::activityFrom,
        )
    private val accountStateRule = object : TestWatcher() {
        override fun starting(description: Description) {
            clearAccountState()
            if (description.methodName == "returningSessionOpensMainScreen") {
                val serverAddress = "https://127.0.0.1:1/api/v1/"
                dependencies.serverSettingsStore().setBaseUrl(serverAddress)
                assertTrue(
                    dependencies.tokenManager().saveTokens(
                        accessToken = "test-access-token",
                        refreshToken = "test-refresh-token",
                        expiresAt = "2099-01-01T00:00:00Z",
                        serverUrl = serverAddress,
                    )
                )
            }
        }

        override fun finished(description: Description) {
            clearAccountState()
        }
    }

    @get:Rule
    val rule = RuleChain.outerRule(accountStateRule).around(compose)

    private val dependencies: AccountAccessQaEntryPoint
        get() = EntryPointAccessors.fromApplication(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AccountAccessQaEntryPoint::class.java,
        )

    private fun activityFrom(rule: ActivityScenarioRule<MainActivity>): MainActivity {
        var activity: MainActivity? = null
        rule.scenario.onActivity { activity = it }
        return requireNotNull(activity)
    }

    private fun clearAccountState() {
        dependencies.serverSettingsStore().clearBaseUrl()
        assertTrue(dependencies.tokenManager().clear())
    }

    @After
    fun clearAccountStateAfterTest() {
        dependencies.serverSettingsStore().clearBaseUrl()
        dependencies.tokenManager().clear()
    }

    @Test
    fun firstLaunchShowsServerSetupAndRequiresConnectionBeforeLogin() {
        compose.onNodeWithTag("account-access-title").assertIsDisplayed()
        compose.onNodeWithText("连接 PIM 服务器").assertIsDisplayed()
        compose.onNodeWithTag("account-username-field").performTextInput("alice")
        compose.onNodeWithTag("account-password-field").performTextInput("test-password")
        compose.onNodeWithTag("account-login").assertIsNotEnabled()
        compose.onNodeWithTag("settings-api-address-field").performTextInput("invalid")
        compose.onNodeWithTag("account-connect-server").performScrollTo().performClick()
        compose.onNodeWithText("请输入有效的服务器 API 地址。", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("account-login").assertIsNotEnabled()
    }

    @Test
    fun returningSessionOpensMainScreen() {
        compose.onNodeWithTag("pim-root").assertIsDisplayed()
        compose.onNodeWithTag("today-local-status").assertIsDisplayed()
        compose.onNodeWithTag("account-access-title").assertDoesNotExist()
    }

    @Test
    fun loginAndAdminUserLifecycleUseTheConfirmedServerAndCurrentSession() {
        val server = MockWebServer()
        val requestLog = ConcurrentLinkedQueue<Pair<String, String>>()
        val authorizationLog = ConcurrentLinkedQueue<Pair<String, String?>>()
        val rejectFirstAdminRead = AtomicBoolean(true)
        val userId = "00000000-0000-0000-0000-000000000111"
        val adminId = "00000000-0000-0000-0000-000000000001"
        var users = adminUserJson(adminId, "alice", "alice@example.test", "admin", true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val method = request.method.orEmpty()
                val path = request.path.orEmpty()
                val body = request.body.readUtf8()
                requestLog.add((method + " " + path) to body)
                authorizationLog.add((method + " " + path) to request.getHeader("Authorization"))
                return when {
                    method == "GET" && path == "/api/version" -> jsonResponse(
                        """{"version":"test","capabilities":["mobileItemResultsV1"]}"""
                    )
                    method == "POST" && path == "/api/v1/auth/login" -> jsonResponse(
                        """{"code":0,"data":{"accessToken":"test-access","refreshToken":"test-refresh","expiresAt":"2099-01-01T00:00:00Z","user":{"id":"$adminId","username":"alice","displayName":"Alice","role":"admin"}},"message":"ok","timestamp":"now"}"""
                    )
                    method == "POST" && path == "/api/v1/auth/refresh" -> jsonResponse(
                        """{"code":0,"data":{"accessToken":"test-refreshed-access","refreshToken":"test-refreshed-refresh","expiresAt":"2099-01-01T00:00:00Z","user":{"id":"$adminId","username":"alice","displayName":"Alice","role":"admin"}},"message":"ok","timestamp":"now"}"""
                    )
                    method == "GET" && path == "/api/v1/admin/users" && rejectFirstAdminRead.compareAndSet(true, false) ->
                        MockResponse().setResponseCode(401)
                    method == "GET" && path == "/api/v1/admin/users" -> jsonResponse(
                        """{"code":0,"data":[$users],"message":"ok","timestamp":"now"}"""
                    )
                    method == "POST" && path == "/api/v1/admin/users" -> {
                        val created = adminUserJson(userId, "bob", "bob@example.test", "user", true)
                        users += "," + created
                        jsonResponse("""{"code":0,"data":$created,"message":"created","timestamp":"now"}""")
                            .setResponseCode(201)
                    }
                    method == "POST" && path == "/api/v1/admin/users/$userId/role" -> {
                        val updated = adminUserJson(userId, "bob", "bob@example.test", "admin", true)
                        users = adminUserJson(adminId, "alice", "alice@example.test", "admin", true) + "," + updated
                        jsonResponse("""{"code":0,"data":$updated,"message":"updated","timestamp":"now"}""")
                    }
                    method == "POST" && path == "/api/v1/admin/users/$userId/status" -> {
                        val updated = adminUserJson(userId, "bob", "bob@example.test", "admin", false)
                        users = adminUserJson(adminId, "alice", "alice@example.test", "admin", true) + "," + updated
                        jsonResponse("""{"code":0,"data":$updated,"message":"updated","timestamp":"now"}""")
                    }
                    else -> MockResponse().setResponseCode(404).setBody("{}")
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val serverUrl = loopbackUrl(server, "/api/v1/")
        try {
            compose.onNodeWithTag("settings-api-address-field").performTextInput(serverUrl)
            compose.onNodeWithTag("account-connect-server").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                dependencies.serverSettingsStore().getBaseUrl() == serverUrl &&
                    compose.onAllNodesWithText("服务器连接成功，请登录。")
                        .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("account-username-field").performScrollTo().performTextInput("alice")
            compose.onNodeWithTag("account-password-field")
                .performScrollTo().performTextInput("correct-horse-battery")
            compose.onNodeWithTag("account-login").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("pim-root").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("today-local-status").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("alice", dependencies.serverSettingsStore().getLastLoginUsername())

            compose.onNodeWithTag("pim-nav-settings").performClick()
            compose.onNodeWithTag("settings-entry-account-server").performScrollTo().performClick()
            compose.onNodeWithTag("admin-users-open").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("admin-user-" + adminId).fetchSemanticsNodes().isNotEmpty()
            }

            compose.onNodeWithTag("admin-user-create-open").performScrollTo().performClick()
            compose.onNodeWithTag("admin-user-username-field").performScrollTo().performTextInput("bob")
            compose.onNodeWithTag("admin-user-email-field").performScrollTo().performTextInput("bob@example.test")
            compose.onNodeWithTag("admin-user-password-field")
                .performScrollTo().performTextInput("new-account-secret")
            compose.onNodeWithTag("admin-user-create-submit").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("admin-user-" + userId).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("admin-user-role-" + userId).performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onNodeWithTag("admin-user-state-" + userId)
                    .fetchSemanticsNode().config[SemanticsProperties.Text]
                    .single().text == "管理员 · 已启用"
            }
            compose.onNodeWithTag("admin-user-status-" + userId).performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onNodeWithTag("admin-user-state-" + userId)
                    .fetchSemanticsNode().config[SemanticsProperties.Text]
                    .single().text == "管理员 · 已停用"
            }

            val requests = requestLog.toList()
            assertTrue(requests.any { it.first == "POST /api/v1/auth/login" && it.second.contains("\"username\":\"alice\"") })
            assertTrue(requests.any { it.first == "POST /api/v1/auth/refresh" && it.second.contains("test-refresh") })
            assertTrue(authorizationLog.any { it.first == "GET /api/v1/admin/users" && it.second == "Bearer test-refreshed-access" })
            assertTrue(requests.any { it.first == "POST /api/v1/admin/users" && it.second.contains("\"role\":\"user\"") })
            assertTrue(requests.any { it.first == "POST /api/v1/admin/users/$userId/role" && it.second.contains("\"role\":\"admin\"") })
            assertTrue(requests.any { it.first == "POST /api/v1/admin/users/$userId/status" && it.second.contains("\"isActive\":false") })
            assertTrue(requests.filter { it.first == "GET /api/v1/admin/users" }.all { it.second.isEmpty() })

            val otherServer = MockWebServer()
            otherServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.method == "GET" && request.path == "/api/version") {
                        jsonResponse("""{"version":"test","capabilities":["mobileItemResultsV1"]}""")
                    } else MockResponse().setResponseCode(404).setBody("{}")
            }
            otherServer.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                val otherServerUrl = loopbackUrl(otherServer, "/api/v1/")
                compose.onNodeWithTag("settings-api-address-field")
                    .performTextReplacement(otherServerUrl)
                compose.onNodeWithTag("account-connect-server").performScrollTo().performClick()
                compose.waitUntil(10_000) {
                    dependencies.serverSettingsStore().getBaseUrl() == otherServerUrl &&
                        dependencies.tokenManager().snapshot().tokens == null &&
                        compose.onAllNodesWithText("服务器连接成功，请登录。")
                            .fetchSemanticsNodes().isNotEmpty()
                }
                compose.waitForIdle()
                assertTrue(
                    compose.onNodeWithTag("account-username-field")
                        .fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isEmpty()
                )
                assertTrue(dependencies.serverSettingsStore().getLastLoginUsername() == null)
            } finally {
                otherServer.shutdown()
            }
        } finally {
            server.shutdown()
        }
    }

    private fun jsonResponse(body: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun loopbackUrl(target: MockWebServer, path: String): String =
        target.url(path).newBuilder().host("127.0.0.1").build().toString()

    private fun adminUserJson(id: String, username: String, email: String, role: String, isActive: Boolean) =
        """{"createdAt":"2026-12-28T00:00:00Z","displayName":"$username","email":"$email","id":"$id","isActive":$isActive,"role":"$role","username":"$username"}"""
}
