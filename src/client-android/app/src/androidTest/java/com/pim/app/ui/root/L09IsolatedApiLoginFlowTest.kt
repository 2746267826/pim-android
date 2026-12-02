package com.pim.app.ui.root

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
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
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.notes.NotesViewModel
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.settings.PimServerEndpoints
import dagger.hilt.android.EntryPointAccessors
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * L09 正式入口 + 固定 Test API 的隔离取证。
 *
 * 与 [L09FirstRunLoginFlowTest] 的 MockWebServer 用例分开：这里走正式首启地址配置、
 * 正式登录页和正式云端笔记列表，所有登录、续期、列表读回都由同一隔离 Test API 产生。
 * 账号只使用宿主预置的合成账号；测试先确认正式列表可用，再把本机保存的真实 access
 * 到期时间改到数秒后，并在已加载的正式页面点击刷新，以引导
 * [com.pim.core.network.AuthRefreshCoordinator] 发起真实续期。日志与断言不打印密码、
 * 令牌或 Authorization。
 */
class L09IsolatedApiLoginFlowTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
    private lateinit var base: String
    private var secondServer: MockWebServer? = null

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val supplied = InstrumentationRegistry.getArguments().getString("nativeNotesQaApi")
            assumeTrue("No isolated L09 API supplied", supplied != null)
            base = checkNotNull(supplied)
            val target = PimServerEndpoints.from(base)
            require(target.webOrigin.host == "127.0.0.1" && target.webOrigin.port != 5858) {
                "L09 QA must use its own loopback port"
            }
            clearServerAndSession()
            qaText("reset")
        }

        override fun after() {
            runCatching { qaText("reset") }
            runCatching { clearServerAndSession() }
        }
    }).around(compose)

    @After
    fun closeSecondServer() {
        secondServer?.shutdown()
        secondServer = null
    }

    @Test
    fun firstRunAliceLoginRealRefreshThenBobCannotSeeAlice() {
        val marker = "L09" + UUID.randomUUID().toString().replace("-", "").take(10)
        val aliceTitle = "合成甲云端笔记 $marker"
        val bobTitle = "合成乙云端笔记 $marker"
        val alice = seed("notes-qa-alice", aliceTitle, "合成甲的正文 $marker", marker)
        val bob = seed("notes-qa-bob", bobTitle, "合成乙的正文 $marker", marker)

        connectFirstRunAndLogin("notes-qa-alice")
        val login = tokenManager().snapshot()
        assertEquals("首启登录后的账号", "notes-qa-alice", login.ownerName)
        val loginTokens = checkNotNull(login.tokens) { "首启登录必须保存真实会话" }
        assertTrue("首启登录必须拿到真实 access", loginTokens.accessToken.isNotBlank())
        assertTrue("首启登录必须拿到真实 refresh", loginTokens.refreshToken.isNotBlank())
        assertTrue("首启登录必须绑定隔离服务器", login.serverIdentity == origin())
        listOf("pim-nav-today", "pim-nav-notes", "pim-nav-more", "pim-nav-settings").forEach { tag ->
            assertTrue(
                "正式主导航必须可达 $tag",
                compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty(),
            )
        }
        qaEvent(
            JSONObject()
                .put("phase", "first-run-login")
                .put("owner", login.ownerName.orEmpty())
                .put("server", origin())
                .put("accessPresent", true)
                .put("refreshPresent", true)
                .put("expiresInMs", loginTokens.expiresAtUtcMillis - System.currentTimeMillis())
                .put("marker", marker),
        )

        // 先用登录回执直连固定 API，确认宿主上的合成数据与正式契约一致。
        val loginItems = listNotes(loginTokens.accessToken)
        assertEquals("甲账号登录回执直连列表", 0, loginItems.envelopeCode)
        assertTrue(
            "甲账号登录回执必须读回同一笔记",
            loginItems.items.any { it.getString("noteId") == alice.noteId },
        )
        assertFalse(
            "甲账号登录回执不得读到乙的笔记",
            loginItems.items.any { it.getString("noteId") == bob.noteId },
        )

        // 第一次进入正式笔记页时令牌仍有效，先确认自动列表本身可用。
        openNotesAndAwait(aliceTitle)
        assertNoText(bobTitle)
        assertTrue(
            "合法首屏列表不得替换本机会话",
            loginTokens.accessToken == tokenManager().snapshot().tokens?.accessToken,
        )

        // 服务器在首屏之后新增甲的数据；正式页面只有重新请求后才会显示它。
        val aliceRefreshedTitle = "合成甲续期后笔记 $marker"
        seed("notes-qa-alice", aliceRefreshedTitle, "续期后读回的正文 $marker", marker)
        assertNoText(aliceRefreshedTitle)

        // 只缩短本机保存的同一组真实令牌的到期时间；不改写令牌来源，也不绕过登录。
        shortenLocalExpiry(login, loginTokens)
        assertTrue("本机 access 必须已经过期", tokenManager().isExpiredForServer(base))

        // 在已登录的正式页面点击刷新，由 AuthRefreshCoordinator 用真实 refresh 续期，
        // 再用续期后的 access 重新读取正式云端列表。
        clickCloudRefresh()
        awaitTokenRotation(loginTokens)
        awaitText(aliceRefreshedTitle, 120_000)
        awaitText(aliceTitle, 120_000)

        val refreshed = tokenManager().snapshot()
        val refreshedTokens = checkNotNull(refreshed.tokens) { "真实续期后必须仍有会话" }
        assertEquals("续期不得更换账号", "notes-qa-alice", refreshed.ownerName)
        assertEquals("续期不得更换服务器", login.serverIdentity, refreshed.serverIdentity)
        assertEquals("续期不得更换账号 ID", login.ownerId, refreshed.ownerId)
        assertTrue("真实续期必须收到新的 access", loginTokens.accessToken != refreshedTokens.accessToken)
        assertTrue("真实续期必须轮换 refresh", loginTokens.refreshToken != refreshedTokens.refreshToken)
        assertTrue(
            "真实续期回执必须带回未来有效期，实际剩余 ${refreshedTokens.expiresAtUtcMillis - System.currentTimeMillis()}ms",
            refreshedTokens.expiresAtUtcMillis > System.currentTimeMillis() + 60_000,
        )

        // 服务端轮换后旧 refresh 必须失效：证明续期来自真实 API，而不是测试补写本地令牌。
        val oldRefreshStatus = refreshStatus(loginTokens.refreshToken)
        assertEquals("旧 refresh 必须已被服务端轮换撤销", 401, oldRefreshStatus)
        qaEvent(
            JSONObject()
                .put("phase", "real-refresh")
                .put("owner", refreshed.ownerName.orEmpty())
                .put("server", origin())
                .put("ownerIdUnchanged", refreshed.ownerId == login.ownerId)
                .put("accessRotated", true)
                .put("refreshRotated", true)
                .put("oldRefreshStatus", oldRefreshStatus)
                .put("expiresInMs", refreshedTokens.expiresAtUtcMillis - System.currentTimeMillis())
                .put("marker", marker),
        )

        val aliceItems = listNotes(refreshedTokens.accessToken)
        assertEquals("甲账号直连列表回执", 0, aliceItems.envelopeCode)
        assertTrue("甲账号必须在服务端读回同一笔记", aliceItems.items.any { it.getString("noteId") == alice.noteId })
        assertTrue(
            "甲账号必须读回同一标题",
            aliceItems.items.any { it.getString("noteId") == alice.noteId && it.getString("title") == aliceTitle },
        )
        assertTrue(
            "甲账号必须读回续期请求之后的新笔记",
            aliceItems.items.any { it.getString("title") == aliceRefreshedTitle },
        )
        assertFalse("甲账号不得读到乙的笔记", aliceItems.items.any { it.getString("noteId") == bob.noteId })
        assertNoText(bobTitle)

        // 活动重建前再写入一篇甲的新笔记；本机列表尚未刷新，重建后必须重新请求服务端才能看到它。
        val aliceAfterRestartTitle = "合成甲重建后笔记 $marker"
        seed("notes-qa-alice", aliceAfterRestartTitle, "重建后读回的正文 $marker", marker)
        assertNoText(aliceAfterRestartTitle)

        // 活动重建后根门禁必须用同一真实会话恢复今日，并再次从正式列表读回甲的数据。
        compose.activityRule.scenario.recreate()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "活动重建后不得回退到登录门禁",
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isEmpty(),
        )
        val restored = tokenManager().snapshot()
        assertEquals("活动重建后账号", "notes-qa-alice", restored.ownerName)
        assertTrue(
            "活动重建后 access 不得被清空",
            refreshedTokens.accessToken == restored.tokens?.accessToken,
        )
        qaEvent(
            JSONObject()
                .put("phase", "activity-recreate")
                .put("owner", restored.ownerName.orEmpty())
                .put("server", origin())
                .put("loginGate", false)
                .put("accessPreserved", true)
                .put("marker", marker),
        )
        openNotesAndAwait(aliceTitle)
        clickCloudRefresh()
        awaitText(aliceAfterRestartTitle, 120_000)
        assertNoText(bobTitle)

        // 退出甲后正式登录页应保留同服务器上的已知账号，再显式切换为乙。
        logoutToLoginGate()
        compose.onNodeWithTag("login-username").assertTextContains("notes-qa-alice")
        loginAtGate("notes-qa-bob")
        val bobSession = tokenManager().snapshot()
        assertEquals("乙登录后的账号", "notes-qa-bob", bobSession.ownerName)
        val bobTokens = checkNotNull(bobSession.tokens) { "乙登录后必须保存真实会话" }
        assertTrue("乙不得继承甲的 access", refreshedTokens.accessToken != bobTokens.accessToken)
        assertNotEquals("乙不得继承甲的账号 ID", refreshed.ownerId, bobSession.ownerId)

        openNotes()
        clickCloudRefresh()
        awaitText(bobTitle, 120_000)
        assertNoText(aliceTitle)
        assertNoText(aliceRefreshedTitle)
        assertNoText(aliceAfterRestartTitle)
        val bobItems = listNotes(bobTokens.accessToken)
        assertEquals("乙账号直连列表回执", 0, bobItems.envelopeCode)
        assertTrue("乙账号必须在服务端读回自己的笔记", bobItems.items.any { it.getString("noteId") == bob.noteId })
        assertFalse("乙账号不得读到甲的笔记", bobItems.items.any { it.getString("noteId") == alice.noteId })
        qaEvent(
            JSONObject()
                .put("phase", "account-switch")
                .put("owner", bobSession.ownerName.orEmpty())
                .put("server", origin())
                .put("accessDiffersFromAlice", true)
                .put("bobSeesOnlyBob", true)
                .put("marker", marker),
        )

        // 甲的续期后 access 仍然有效，服务端也必须只返回甲自己的数据。
        val aliceAfterSwitch = listNotes(refreshedTokens.accessToken)
        assertEquals("甲旧会话直连列表回执", 0, aliceAfterSwitch.envelopeCode)
        assertTrue("甲旧会话仍只能读回甲的笔记",
            aliceAfterSwitch.items.any { it.getString("noteId") == alice.noteId })
        assertFalse("甲旧会话不得读到乙的笔记",
            aliceAfterSwitch.items.any { it.getString("noteId") == bob.noteId })
    }

    @Test
    fun switchingAccountClearsCloudProjectionBeforeManualRefreshAndDropsLateAliceResult() {
        val marker = "L09P" + UUID.randomUUID().toString().replace("-", "").take(10)
        val aliceTitle = "合成甲云端投影 $marker"
        val bobTitle = "合成乙云端投影 $marker"
        val alice = seed("notes-qa-alice", aliceTitle, "合成甲的投影正文 $marker", marker)
        val bob = seed("notes-qa-bob", bobTitle, "合成乙的投影正文 $marker", marker)

        connectFirstRunAndLogin("notes-qa-alice")
        openNotesAndAwait(aliceTitle)
        val model = mainNotesModel()
        val aliceBinding = checkNotNull(model.uploads.target()).binding
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val firstPublishBlocked = AtomicBoolean(false)
        model.cloudNotes.beforePublishGate = {
            if (firstPublishBlocked.compareAndSet(false, true)) {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            // Hold the real Alice request after the fixed API returned its page but
            // before it can publish. No test token is injected.
            clickCloudRefresh()
            runBlocking { withTimeout(30_000) { entered.await() } }

            logoutToLoginGate()
            loginAtGate("notes-qa-bob")
            openNotes()
            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-cloud-refresh"))

            // This is deliberately before any Bob-era refresh click. The reset must
            // have cleared Alice's projection as soon as the account changed.
            compose.waitUntil(20_000) {
                val target = model.uploads.target()
                val cloud = model.cloudNotesState.value
                target != null &&
                    target.binding != aliceBinding &&
                    cloud.binding == target.binding &&
                    !cloud.loading &&
                    cloud.entries.none { it.summary.noteId == alice.noteId }
            }
            val beforeRelease = model.cloudNotesState.value
            assertTrue("切换账号后不得保留旧 loading", !beforeRelease.loading)
            assertTrue("切换账号后不得保留旧错误", beforeRelease.problem == null)
            assertTrue(
                "Bob 手刷前不得出现 Alice 的云端条目",
                beforeRelease.entries.none { it.summary.noteId == alice.noteId },
            )
            assertNoText(aliceTitle)
            assertNoText("合成甲的投影正文 $marker")
            assertTrue(
                "Bob 手刷前不得出现 Alice 的云端卡片",
                compose.onAllNodesWithTag("cloud-note-open-${alice.noteId}")
                    .fetchSemanticsNodes().isEmpty(),
            )

            // Releasing the late Alice request must not publish entries, loading, or
            // errors into Bob's projection. Bob's automatically refreshed request can
            // then acquire the same repository mutex and converge.
            release.complete(Unit)
            awaitText(bobTitle, 120_000)
            assertNoText(aliceTitle)
            compose.waitUntil(30_000) {
                val target = model.uploads.target()
                val cloud = model.cloudNotesState.value
                target != null &&
                    cloud.binding == target.binding &&
                    !cloud.loading &&
                    cloud.entries.none { it.summary.noteId == alice.noteId } &&
                    cloud.entries.any { it.summary.noteId == bob.noteId }
            }
            qaEvent(
                JSONObject()
                    .put("phase", "cloud-account-projection")
                    .put("owner", "notes-qa-bob")
                    .put("server", origin())
                    .put("aliceHiddenBeforeRefresh", true)
                    .put("lateAlicePublished", false)
                    .put("marker", marker),
            )

            // A fresh formal NotesViewModel must not recover the old target's cloud
            // projection from the singleton repository.
            compose.activityRule.scenario.recreate()
            compose.waitUntil(60_000) {
                compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty()
            }
            openNotes()
            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-cloud-refresh"))
            val restoredModel = mainNotesModel()
            compose.waitUntil(60_000) {
                val target = restoredModel.uploads.target()
                val cloud = restoredModel.cloudNotesState.value
                target != null &&
                    cloud.binding == target.binding &&
                    !cloud.loading &&
                    cloud.entries.none { it.summary.noteId == alice.noteId }
            }
            awaitText(bobTitle, 120_000)
            assertNoText(aliceTitle)
            assertTrue(
                "重建后不得恢复 Alice 的云端卡片",
                compose.onAllNodesWithTag("cloud-note-open-${alice.noteId}")
                    .fetchSemanticsNodes().isEmpty(),
            )
        } finally {
            model.cloudNotes.beforePublishGate = null
            release.complete(Unit)
        }
    }

    @Test
    fun switchingServerClearsCloudProjectionBeforeManualRefresh() {
        val marker = "L09V" + UUID.randomUUID().toString().replace("-", "").take(10)
        val aliceTitle = "合成甲换服前云端 $marker"
        val secondTitle = "合成乙服务云端 $marker"
        val alice = seed("notes-qa-alice", aliceTitle, "换服前正文 $marker", marker)

        connectFirstRunAndLogin("notes-qa-alice")
        openNotesAndAwait(aliceTitle)
        val secondBase = startSecondCloudServer(secondTitle)

        openSettings()
        compose.onNodeWithTag("settings-api-address").performScrollTo().performTextReplacement(secondBase)
        closeSoftKeyboard()
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(secondBase, persistedBaseUrl())
        loginAtGate(SECOND_SERVER_USER)

        openNotes()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-cloud-refresh"))
        val model = mainNotesModel()
        val secondOrigin = PimServerEndpoints.from(secondBase).trustedOrigin
        compose.waitUntil(30_000) {
            val target = model.uploads.target()
            val cloud = model.cloudNotesState.value
            target != null &&
                target.binding.serverIdentity == secondOrigin &&
                cloud.binding == target.binding &&
                !cloud.loading &&
                cloud.entries.none { it.summary.noteId == alice.noteId }
        }
        val beforeRefresh = model.cloudNotesState.value
        assertTrue("切换服务器后不得保留旧 loading", !beforeRefresh.loading)
        assertTrue("切换服务器后不得保留旧错误", beforeRefresh.problem == null)
        assertNoText(aliceTitle)
        assertTrue(
            "换服后手刷前不得出现旧服务器云端卡片",
            compose.onAllNodesWithTag("cloud-note-open-${alice.noteId}")
                .fetchSemanticsNodes().isEmpty(),
        )

        awaitText(secondTitle, 120_000)
        assertNoText(aliceTitle)
        qaEvent(
            JSONObject()
                .put("phase", "cloud-server-projection")
                .put("from", origin())
                .put("to", secondOrigin)
                .put("oldProjectionHiddenBeforeRefresh", true)
                .put("marker", marker),
        )

        compose.activityRule.scenario.recreate()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty()
        }
        openNotes()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-cloud-refresh"))
        val restored = mainNotesModel()
        compose.waitUntil(60_000) {
            val target = restored.uploads.target()
            val cloud = restored.cloudNotesState.value
            target != null &&
                target.binding.serverIdentity == secondOrigin &&
                cloud.binding == target.binding &&
                !cloud.loading &&
                cloud.entries.none { it.summary.noteId == alice.noteId }
        }
        awaitText(secondTitle, 120_000)
        assertNoText(aliceTitle)
    }

    private fun connectFirstRunAndLogin(username: String) {
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("first-run-server").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("first-run-server").performTextReplacement(base)
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("first-run-connect").performScrollTo().performClick()
        runCatching {
            compose.waitUntil(90_000) {
                compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty() ||
                    compose.onAllNodesWithTag("first-run-error").fetchSemanticsNodes().isNotEmpty()
            }
        }
        assertTrue(
            "首启连接失败：error=${firstRunError()}; persisted=${persistedBaseUrl()}; visible=${visibleTexts()}",
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "Android 正式入口不得提供注册",
            compose.onAllNodesWithText("注册").fetchSemanticsNodes().isEmpty(),
        )
        compose.onNodeWithTag("login-username").performTextReplacement(username)
        compose.onNodeWithTag("login-password").performTextReplacement(FIXTURE_PASSWORD)
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("login-submit").performScrollTo().performClick()
        compose.waitUntil(90_000) {
            tokenManager().snapshot().ownerName == username &&
                compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun loginAtGate(username: String) {
        compose.onNodeWithTag("login-username").performTextReplacement(username)
        compose.onNodeWithTag("login-password").performTextReplacement(FIXTURE_PASSWORD)
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.onNodeWithTag("login-submit").performScrollTo().performClick()
        compose.waitUntil(90_000) {
            tokenManager().snapshot().ownerName == username &&
                compose.onAllNodesWithTag("pim-nav-today").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun logoutToLoginGate() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithText("退出登录").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("退出登录").performScrollTo().performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun openNotesAndAwait(title: String) {
        openNotes()
        clickCloudRefresh()
        awaitText(title, 120_000)
    }

    private fun awaitTokenRotation(before: com.pim.core.auth.AuthTokens) {
        compose.waitUntil(90_000) {
            val current = tokenManager().snapshot()
            val tokens = current.tokens
            tokens != null &&
                tokens.accessToken != before.accessToken &&
                tokens.refreshToken != before.refreshToken
        }
    }

    private fun openNotes() {
        compose.onNodeWithTag("pim-nav-notes").performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("notes-library").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun openSettings() {
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("pim-nav-settings").fetchSemanticsNodes().isNotEmpty()
        }
        repeat(3) {
            if (compose.onAllNodesWithTag("settings-api-address").fetchSemanticsNodes().isNotEmpty()) return
            compose.onNodeWithTag("pim-nav-settings").performClick()
            compose.waitForIdle()
            val opened = runCatching {
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithTag("settings-api-address").fetchSemanticsNodes().isNotEmpty()
                }
                true
            }.getOrDefault(false)
            if (opened) return
        }
        throw AssertionError("正式设置页未打开；当前账号=${tokenManager().snapshot().ownerName.orEmpty()}")
    }

    private fun mainNotesModel(): NotesViewModel =
        ViewModelProvider(compose.activity)[NotesViewModel::class.java]

    private fun startSecondCloudServer(title: String): String {
        val server = MockWebServer()
        server.dispatcher = SecondCloudDispatcher(title)
        server.start()
        secondServer = server
        return server.url("/api/v1/").toString()
    }

    private fun clickCloudRefresh() {
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-cloud-refresh"))
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("notes-cloud-refresh").fetchSemanticsNodes().isNotEmpty()
        }
        val deadline = System.currentTimeMillis() + 60_000
        var last: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            val clicked = runCatching {
                compose.onNodeWithTag("notes-cloud-refresh").performScrollTo().performClick()
            }
            if (clicked.isSuccess) return
            last = clicked.exceptionOrNull()
            Thread.sleep(100)
        }
        throw AssertionError("云端刷新按钮点击失败", last)
    }

    private fun awaitText(text: String, timeoutMillis: Long) {
        try {
            compose.waitUntil(timeoutMillis) {
                compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (failure: Throwable) {
            throw AssertionError(
                "等待正式页面显示「$text」超时；session=${sessionDiagnostics()}; visible=${visibleTexts()}",
                failure,
            )
        }
    }

    private fun assertNoText(text: String) {
        assertTrue(
            "正式页面不应显示「$text」；session=${sessionDiagnostics()}; visible=${visibleTexts()}",
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty(),
        )
    }

    private fun shortenLocalExpiry(session: AuthSessionSnapshot, tokens: com.pim.core.auth.AuthTokens) {
        val ownerId = checkNotNull(session.ownerId) { "缩短有效期前必须有账号 ID" }
        val ownerName = checkNotNull(session.ownerName) { "缩短有效期前必须有账号名" }
        val shortExpiry = System.currentTimeMillis() + 2_000L
        assertTrue(
            "必须能保存同一组真实令牌的短有效期",
            tokenManager().saveTokens(
                tokens.accessToken,
                tokens.refreshToken,
                Instant.ofEpochMilli(shortExpiry).toString(),
                base,
                ownerId,
                ownerName,
            ),
        )
        compose.waitUntil(20_000) { System.currentTimeMillis() > shortExpiry }
        val saved = checkNotNull(tokenManager().snapshot().tokens) { "缩短有效期后必须有会话" }
        assertTrue("缩短有效期不得更换 access", tokens.accessToken == saved.accessToken)
        assertTrue("缩短有效期不得更换 refresh", tokens.refreshToken == saved.refreshToken)
        assertTrue("本机会话必须已过期", tokenManager().isExpiredForServer(base))
    }

    private data class SeededNote(val noteId: String, val title: String)

    private fun seed(owner: String, title: String, body: String, marker: String): SeededNote {
        val now = System.currentTimeMillis()
        val response = qa(
            "search-seed",
            mapOf(
                "owner" to owner,
                "token" to marker,
                "kind" to "body",
                "suffix" to "l09",
                "title" to title,
                "body" to body,
                "createdAtMillis" to (now - 3_600_000L).toString(),
                "updatedAtMillis" to (now - 1_800_000L).toString(),
            ),
        )
        return SeededNote(response.getString("noteId"), response.getString("title"))
    }

    private data class NotesPage(val envelopeCode: Int, val items: List<JSONObject>) {
        val noteIds: Set<String> get() = items.map { it.getString("noteId") }.toSet()
    }

    private fun listNotes(accessToken: String): NotesPage {
        val request = Request.Builder()
            .url("${base.trimEnd('/')}/native-notes?offset=0&limit=50")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        return http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            assertEquals("正式列表直连 HTTP 状态（body 长度 ${body.length}）", 200, response.code)
            val root = JSONObject(body)
            val data = root.optJSONObject("data")
            val items = data?.optJSONArray("items").toItems()
            NotesPage(root.optInt("code"), items)
        }
    }

    private fun refreshStatus(refreshToken: String): Int {
        val payload = JSONObject().put("refreshToken", refreshToken).toString()
        val request = Request.Builder()
            .url("${base.trimEnd('/')}/auth/refresh")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return http.newCall(request).execute().use { response -> response.code }
    }

    private fun JSONArray?.toItems(): List<JSONObject> {
        if (this == null) return emptyList()
        return (0 until length()).map { getJSONObject(it) }
    }

    private fun qa(path: String, params: Map<String, String?> = emptyMap()): JSONObject {
        val builder = "${origin()}/__qa/$path".toHttpUrl().newBuilder()
        params.forEach { (key, value) -> if (value != null) builder.addQueryParameter(key, value) }
        val request = Request.Builder().url(builder.build()).get().build()
        return http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA $path 失败 HTTP ${response.code}: $body" }
            JSONObject(body)
        }
    }

    private fun qaText(path: String): String {
        val request = Request.Builder().url("${origin()}/__qa/$path".toHttpUrl()).get().build()
        return http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA $path 失败 HTTP ${response.code}: $body" }
            body
        }
    }

    private fun qaEvent(event: JSONObject) {
        val request = Request.Builder()
            .url("${origin()}/__qa/event".toHttpUrl())
            .post(event.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA event 失败 HTTP ${response.code}: $body" }
        }
    }

    private fun origin(): String = PimServerEndpoints.from(base).trustedOrigin

    private fun tokenManager(): TokenManager = EntryPointAccessors.fromApplication(
        ApplicationProvider.getApplicationContext<Context>(),
        RootSessionTestEntryPoint::class.java,
    ).tokenManager()

    private fun clearServerAndSession() {
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        tokenManager().clear()
    }

    private fun persistedBaseUrl(): String = EntryPointAccessors.fromApplication(
        ApplicationProvider.getApplicationContext<Context>(),
        RootSessionTestEntryPoint::class.java,
    ).serverSettingsStore().getBaseUrl()

    private fun firstRunError(): String {
        val node = compose.onAllNodesWithTag("first-run-error").fetchSemanticsNodes().firstOrNull()
            ?: return "no first-run error text"
        return node.config.getOrNull(SemanticsProperties.Text)
            ?.joinToString(separator = " ") { it.text }
            .orEmpty()
    }

    private fun visibleTexts(): List<String> =
        compose.onAllNodes(SemanticsMatcher("visible text") { true })
            .fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
            .distinct()
            .take(80)

    private fun sessionDiagnostics(): String {
        val session = tokenManager().snapshot()
        val tokens = session.tokens
        return buildString {
            append("owner=${session.ownerName}")
            append(", server=${session.serverIdentity}")
            append(", access=").append(if (tokens?.accessToken.isNullOrBlank()) "missing" else "present")
            append(", refresh=").append(if (tokens?.refreshToken.isNullOrBlank()) "missing" else "present")
            append(", expiresInMs=").append(tokens?.let { it.expiresAtUtcMillis - System.currentTimeMillis() })
        }
    }

    companion object {
        const val FIXTURE_PASSWORD = "password123"
        const val SECOND_SERVER_USER = "notes-qa-second"
        const val SECOND_SERVER_OWNER_ID = "33333333-3333-4333-8333-333333333333"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Second, loopback-only origin for the formal Settings server switch. It
 * implements just the contracts used by the root probe, login gate and cloud
 * projection; the real second API remains NOT-VERIFIED.
 */
private class SecondCloudDispatcher(private val title: String) : Dispatcher() {
    private var sequence = 0

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.requestUrl?.encodedPath ?: return notFound()
        return when {
            request.method == "GET" && path == "/api/version" -> json(
                """{"version":"26.12.0","capabilities":["mobileItemResultsV1","androidEmbedV1"]}""",
            )
            request.method == "GET" && path == "/" -> MockResponse()
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody("<!doctype html><html><body><div id=\"root\"></div></body></html>")
            request.method == "POST" && path == "/api/v1/auth/login" -> login(request)
            request.method == "POST" && path == "/api/v1/auth/refresh" -> login(request)
            request.method == "GET" && path == "/api/v1/native-notes" -> json(
                """{"code":0,"message":"ok","data":{"items":[{"audio":{"recordingCount":0,"sampleRate":16000,"totalDurationMilliseconds":0,"totalSamples":0},"createdAt":"2026-12-02T00:00:00Z","currentVersionId":"cccccccc-1111-4111-8111-cccccccccccc","hasConflict":false,"lastModifiedAt":"2026-12-02T00:00:00Z","noteId":"cccccccc-cccc-4ccc-8ccc-cccccccccccc","processing":{"organizationState":"NotApplicable","state":"Completed","transcriptionState":"NotApplicable","uploadCreatedAt":"2026-12-02T00:00:00Z","uploadPhase":"Uploaded"},"title":${JSONObject.quote(title)}}],"offset":0,"total":1},"timestamp":"2026-12-02T00:00:00Z"}""",
            )
            request.method == "GET" && path == "/api/v1/status/summary" -> json(
                """{"code":0,"message":"ok","data":{},"timestamp":"2026-12-02T00:00:00Z"}""",
            )
            else -> notFound()
        }
    }

    private fun login(request: RecordedRequest): MockResponse {
        val body = runCatching { JSONObject(request.body.readUtf8()) }.getOrElse { JSONObject() }
        val username = body.optString("username").ifBlank { L09IsolatedApiLoginFlowTest.SECOND_SERVER_USER }
        sequence += 1
        val access = "second-access-$sequence"
        val refresh = "second-refresh-$sequence"
        val expiresAt = Instant.now().plusSeconds(3_600).toString()
        return json(
            """{"code":0,"message":"ok","data":{"accessToken":"$access","expiresAt":"$expiresAt","refreshToken":"$refresh","user":{"displayName":"$username","id":"${L09IsolatedApiLoginFlowTest.SECOND_SERVER_OWNER_ID}","role":"user","username":${JSONObject.quote(username)}}},"timestamp":"2026-12-02T00:00:00Z"}""",
        )
    }

    private fun json(body: String, code: Int = 200): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json; charset=utf-8")
        .setBody(body)

    private fun notFound(): MockResponse = json(
        """{"code":404,"message":"not found","data":null,"timestamp":"2026-12-02T00:00:00Z"}""",
        code = 404,
    )
}
