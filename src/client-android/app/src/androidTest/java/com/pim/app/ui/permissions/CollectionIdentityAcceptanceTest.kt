package com.pim.app.ui.permissions

import android.net.ConnectivityManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.keepalive.ui.KeepAliveSectionReadState
import com.pim.app.keepalive.ui.KeepAliveViewModel
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.app.ui.settings.SettingsViewModel
import com.pim.app.ui.status.StatusCenterViewModel
import com.pim.core.settings.PimServerEndpoints
import dagger.hilt.android.EntryPointAccessors
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

class CollectionIdentityAcceptanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val compose = createAndroidComposeRule<MainActivity>()
    private val deps by lazy { EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java) }
    private lateinit var host: PimServerEndpoints
    private var previousMode = "default"
    private data class LocalFacts(val today: String, val permissions: Map<String, List<String>>)

    // The existing fixed-API harness provides a fresh loopback server and a disposable emulator.
    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val base = InstrumentationRegistry.getArguments().getString("calendarQaApi")
            assumeNotNull(base)
            host = PimServerEndpoints.from(requireNotNull(base))
            require(host.webOrigin.scheme == "http" && host.webOrigin.host == "127.0.0.1" && host.webOrigin.port != 5858)
            val mode = shell("cmd appops get ${context.packageName} GET_USAGE_STATS")
            previousMode = Regex("""(?m)^GET_USAGE_STATS:\s*(\w+)""").find(mode)?.groupValues?.get(1) ?: "default"
            check(shell("cmd appops set ${context.packageName} GET_USAGE_STATS allow").isBlank())
        }
        override fun after() {
            check(shell("cmd appops set ${context.packageName} GET_USAGE_STATS $previousMode").isBlank())
        }
    }).around(compose)

    @Test
    fun signedOutSameAccountOnNewServerAndSecondAccountKeepTheSixLocalReadings() {
        val credentials = OkHttpClient.Builder().followRedirects(false).build().newCall(
            Request.Builder().url("${host.trustedOrigin}/__qa/device-login").build()
        ).execute().use { response ->
            check(response.isSuccessful)
            JSONObject(requireNotNull(response.body).string())
        }
        val originalUser = credentials.getString("username")
        val formValue = credentials.getString("password")
        signOut()
        val expected = localFacts("未登录")
        assertTrue("A granted permission must survive identity changes", "已就绪" in expected.permissions.getValue("usage-access"))
        val firstId = signIn(originalUser, formValue, host.apiBaseUrl.toString())
        assertEquals(expected, localFacts("已登录"))

        MockWebServer().use { second ->
            val secondUser = "p04-local-user"
            val secondForm = UUID.randomUUID().toString()
            val ids = mapOf(originalUser to firstId, secondUser to UUID.randomUUID().toString())
            second.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "POST" || request.path != "/api/v1/auth/login") {
                        return MockResponse().setResponseCode(404)
                    }
                    val login = JSONObject(request.body.readUtf8())
                    if (login.optString("password") != secondForm) return MockResponse().setResponseCode(401)
                    val name = login.getString("username")
                    val id = ids[name] ?: return MockResponse().setResponseCode(401)
                    val user = JSONObject().put("id", id).put("username", name).put("role", "User")
                    val body = JSONObject().put("user", user).put("expiresAt", "2099-01-01T00:00:00Z")
                        .put("accessToken", UUID.randomUUID().toString()).put("refreshToken", UUID.randomUUID().toString())
                    return MockResponse().setHeader("Content-Type", "application/json").setBody(
                        JSONObject().put("code", 0).put("message", "OK")
                            .put("timestamp", "2026-01-01T00:00:00Z").put("data", body).toString()
                    )
                }
            }
            second.start()
            val base = second.url("/api/v1/").toString()
            assertNotEquals(host.trustedOrigin, PimServerEndpoints.from(base).trustedOrigin)
            assertEquals(firstId, signIn(originalUser, secondForm, base))
            assertEquals(expected, localFacts("已登录"))
            signOut()
            assertEquals(expected, localFacts("未登录"))
            assertNotEquals(firstId, signIn(secondUser, secondForm, base))
            assertEquals(expected, localFacts("已登录"))
            signOut()
        }
    }

    @Test
    fun airplaneModeKeepsTheRecordedHeartbeatAndPermissionReadingsVisible() {
        val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        val expected = localFacts()
        val initialMode = shell("cmd connectivity airplane-mode").trim()
        assertEquals("Dedicated emulator must start online", "disabled", initialMode)
        compose.waitUntil(20_000) { network.activeNetwork != null }
        val status = compose.runOnIdle { ViewModelProvider(compose.activity)[StatusCenterViewModel::class.java] }
        // The ledger deduplicates within a second; write a fresh event after the observed one.
        val nextSecond = System.currentTimeMillis() / 1_000 + 1
        compose.waitUntil(5_000) { System.currentTimeMillis() / 1_000 >= nextSecond }
        val writtenAt = System.currentTimeMillis()
        assertTrue("Persist a local heartbeat before disconnecting", runBlocking {
            deps.wakeHeartbeatRecorder().record(writtenAt, SystemClock.elapsedRealtime())
        })
        try {
            shell("cmd connectivity airplane-mode enable")
            compose.waitUntil(15_000) { network.activeNetwork == null }
            assertEquals(expected, localFacts())
            compose.waitUntil(10_000) { (status.liveness.value?.lastHeartbeatAtUtcMillis ?: 0L) >= writtenAt }
            compose.onNodeWithTag("status-network").performScrollTo().assertIsDisplayed()
            val networkRow = hasAnyAncestor(hasTestTag("status-network"))
            var rendered = "未读到"
            try {
                compose.waitUntil(10_000) {
                    rendered = listOf("不可用", "受限", "已验证").firstOrNull { value ->
                        compose.onAllNodes(networkRow and hasText(value), useUnmergedTree = true)
                            .fetchSemanticsNodes().isNotEmpty()
                    } ?: "未读到"
                    rendered == "不可用"
                }
                compose.onNode(networkRow and hasText("不可用"), useUnmergedTree = true).assertIsDisplayed()
            } finally {
                Log.i("P04Acceptance", "offline activeNetworkPresent=${network.activeNetwork != null} model=${status.state.value.networkAvailability} row=$rendered")
            }
            compose.onNodeWithTag("status-liveness-last-heartbeat").performScrollTo()
                .assertTextContains("距今", substring = true).assertIsDisplayed()
        } finally {
            shell("cmd connectivity airplane-mode disable")
            compose.waitUntil(30_000) { network.activeNetwork != null }
        }
    }

    private fun localFacts(loginState: String? = null): LocalFacts {
        compose.onNodeWithTag("pim-nav-today").performClick()
        val keepAlive = compose.runOnIdle { ViewModelProvider(compose.activity)[KeepAliveViewModel::class.java] }
        compose.waitUntil(15_000) { keepAlive.sectionState.value.readState == KeepAliveSectionReadState.Loaded }
        val chip = compose.onNodeWithTag("today-local-status").assertIsDisplayed()
        val checked = hasText("项待处理", substring = true) or hasText("采集已就绪", substring = true)
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("today-local-status") and checked).fetchSemanticsNodes().isNotEmpty() }
        val today = chip.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        chip.performClick()
        val facts = listOf("notification", "precise-location", "background-location", "usage-access",
            "activity-recognition", "battery-optimization").associateWith { suffix ->
            val tag = "status-permission-$suffix"
            val ready = hasText("已就绪") or hasText("未就绪") or hasText("受限", substring = true) or hasText("检查失败")
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(tag) and ready).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag(tag).performScrollTo().fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        }
        if (loginState != null) {
            compose.onNode(hasText(loginState) and hasAnySibling(hasText("登录状态")))
                .performScrollTo().assertIsDisplayed()
        }
        return LocalFacts(today, facts)
    }

    private fun signIn(user: String, formValue: String, base: String): String {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.runOnUiThread {
            val settings = ViewModelProvider(compose.activity)[SettingsViewModel::class.java]
            settings.updateApiAddress(base)
            settings.login(user, formValue)
        }
        val origin = PimServerEndpoints.from(base).trustedOrigin
        compose.waitUntil(25_000) {
            val session = deps.tokenManager().snapshot()
            session.ownerName == user && session.serverIdentity == origin
        }
        return requireNotNull(deps.tokenManager().snapshot().ownerId)
    }

    private fun signOut() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[SettingsViewModel::class.java].logout() }
        compose.waitUntil(10_000) { deps.tokenManager().snapshot().tokens == null }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
}
