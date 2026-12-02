package com.pim.app.notes

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.core.auth.TokenManager
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.time.Instant
import java.util.UUID
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * A04 已发布契约的真实 Test API 取证。
 *
 * 契约（f67666c）没有 noteFields/resultSetRevision，因此这里只保留已发布字段可证明的
 * 真实登录、认证查询、标题/正文位置、同词三序和甲乙隔离；范围筛选、结果集修订与
 * 409 重开由候选契约单独取证。宿主仍使用生产的材料上传链路造数，不启动 MockWebServer。
 */
class A04SearchIsolatedAcceptanceTest {
    private val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            isolatedServerOnly()
            qaText("reset")
        }

        override fun after() {
            qaText("reset")
        }
    }).around(compose)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext.applicationContext
    private val qaClient = OkHttpClient()
    private lateinit var base: String

    @Test
    fun realSearchReturnsSameWordIdentityThroughAuthenticatedRequest() {
        val token = "A04发布首链" + UUID.randomUUID().toString().take(8)
        val titleHit = seed("notes-qa-alice", token, "title", "首链标题",
            at("2026-11-30T08:00:00Z"), at("2026-11-30T08:00:00Z"))
        val bodyHit = seed("notes-qa-alice", token, "body", "首链正文",
            at("2026-11-20T08:00:00Z"), at("2026-11-20T08:00:00Z"))

        login("notes-qa-alice")
        openSearch()
        val before = searchCalls().size
        submit(token)
        val call = awaitSearch(before, "首链路没有真实服务结果") {
            it.optString("q") == token && it.optString("page") == "1" && it.optInt("status") == 200
        }
        awaitResults(setOf(titleHit.id, bodyHit.id))
        assertTrue("首链路必须经过真实 Bearer 认证", call.optBoolean("authenticated"))
        assertEquals("首链路必须请求笔记域", "note", call.optString("scope"))
        assertEquals("首链路结果总数", 2, call.optInt("totalCount"))
        assertEquals("首链路必须带回两条真实命中", setOf(titleHit.id, bodyHit.id),
            call.itemIds().toSet())
        assertPublishedContract(call)
        assertTrue("标题命中必须带标题位置",
            call.item(titleHit.id)?.locations().orEmpty().any {
                it.field == "title" && it.label == "标题"
            })
        assertTrue("正文命中必须带正文位置",
            call.item(bodyHit.id)?.locations().orEmpty().any {
                it.field == "body" && it.label == "正文" && it.index == 1
            })
        assertTrue("标题卡应显示标题命中", resultTexts(titleHit.id).any { it == "标题" })
        assertTrue("正文卡应显示正文第一块命中",
            resultTexts(bodyHit.id).any { it == "正文 第 1 块" })
    }

    @Test
    fun sameWordThreeSortOrdersUsePublishedApiForOneAccount() {
        val token = "A04发布同词" + UUID.randomUUID().toString().take(8)
        val titleHit = seed("notes-qa-alice", token, "title", "标题", at("2026-11-27T08:00:00Z"),
            at("2026-11-30T08:00:00Z"))
        // The unknown edit clock's creation time falls between the two known edit clocks.
        val bodyNullClock = seed("notes-qa-alice", token, "body", "空编辑时钟",
            at("2026-11-29T12:00:00Z"), null)
        val bodyEdited = seed("notes-qa-alice", token, "body", "后编辑",
            at("2026-11-10T08:00:00Z"), at("2026-11-29T08:00:00Z"))

        login("notes-qa-alice")
        openSearch()
        val before = searchCalls().size
        submit(token)
        val first = awaitSearch(before, "首查没有返回真实服务结果") {
            it.optString("q") == token && it.optInt("status") == 200 &&
                it.optString("page") == "1" && it.optString("sort") == "relevance"
        }
        awaitResults(setOf(titleHit.id, bodyNullClock.id, bodyEdited.id))
        assertTrue("搜索必须携带真实服务认证", first.optBoolean("authenticated"))
        assertEquals("首查必须使用笔记域", "note", first.optString("scope"))
        assertEquals("首查总数", 3, first.optInt("totalCount"))
        assertEquals("首查结果身份", setOf(titleHit.id, bodyNullClock.id, bodyEdited.id),
            first.itemIds().toSet())
        assertPublishedContract(first)
        assertTrue("标题命中必须有标题位置",
            first.item(titleHit.id)?.locations().orEmpty().any {
                it.field == "title" && it.label == "标题"
            })
        assertTrue("正文命中必须有第一块正文位置",
            first.item(bodyNullClock.id)?.locations().orEmpty().any {
                it.field == "body" && it.label == "正文" && it.index == 1
            })
        assertTrue("正文空编辑时钟的 updatedAt 必须是 null",
            checkNotNull(first.item(bodyNullClock.id)).isNull("updatedAt"))
        assertFalse("正文已编辑项必须带回 updatedAt",
            checkNotNull(first.item(bodyEdited.id)).isNull("updatedAt"))
        assertTrue("标题卡应显示标题命中", resultTexts(titleHit.id).any { it == "标题" })
        assertTrue("正文卡应显示正文第一块命中",
            resultTexts(bodyNullClock.id).any { it == "正文 第 1 块" })

        var changed = searchCalls().size
        click("note-fulltext-sort-RecentCreated")
        click("note-fulltext-search-submit")
        val created = awaitSearch(changed, "最近创建没有返回服务端行序") {
            it.optString("sort") == "recent_created" && it.optInt("status") == 200
        }
        val creationOrder = listOf(bodyNullClock.id, titleHit.id, bodyEdited.id)
        assertEquals("最近创建排序必须由 API 返回", creationOrder, created.itemIds())
        awaitResults(creationOrder)
        assertPublishedContract(created)

        changed = searchCalls().size
        click("note-fulltext-sort-RecentEdited")
        click("note-fulltext-search-submit")
        val edited = awaitSearch(changed, "最近编辑没有返回服务端行序") {
            it.optString("sort") == "recent_edited" && it.optInt("status") == 200
        }
        val editOrder = listOf(titleHit.id, bodyNullClock.id, bodyEdited.id)
        assertEquals("最近编辑排序应按空编辑时钟的创建值比较", editOrder, edited.itemIds())
        assertTrue("回落后的结果仍应返回空编辑时间", checkNotNull(edited.item(bodyNullClock.id)).isNull("updatedAt"))
        awaitResults(editOrder)
        assertPublishedContract(edited)
    }

    @Test
    fun anotherAccountNeverReceivesTheFirstAccountsSearchResult() {
        val token = "A04发布隔离" + UUID.randomUUID().toString().take(8)
        val alice = seed("notes-qa-alice", token, "body", "甲", at("2026-11-20T08:00:00Z"),
            at("2026-11-20T08:00:00Z"))
        val bob = seed("notes-qa-bob", token, "body", "乙", at("2026-11-20T08:00:00Z"),
            at("2026-11-20T08:00:00Z"))

        login("notes-qa-alice")
        openSearch()
        var before = searchCalls().size
        submit(token)
        val aliceCall = awaitSearch(before, "甲账号没有返回自己的命中") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        awaitResults(setOf(alice.id))
        assertTrue("甲搜索必须经过真实认证", aliceCall.optBoolean("authenticated"))
        assertEquals("甲账号只能收到甲的笔记", listOf(alice.id), aliceCall.itemIds())
        assertFalse("甲账号不得收到乙的笔记", aliceCall.itemIds().contains(bob.id))
        assertPublishedContract(aliceCall)

        login("notes-qa-bob")
        compose.waitUntil(20_000) { resultIds().isEmpty() }
        openSearch()
        before = searchCalls().size
        submit(token)
        val bobCall = awaitSearch(before, "乙账号没有返回自己的命中") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        awaitResults(setOf(bob.id))
        assertTrue("乙搜索必须经过真实认证", bobCall.optBoolean("authenticated"))
        assertEquals("乙账号只能收到乙的笔记", listOf(bob.id), bobCall.itemIds())
        assertFalse("乙账号不得收到甲的笔记", bobCall.itemIds().contains(alice.id))
        assertPublishedContract(bobCall)
    }

    private fun at(value: String): Long = Instant.parse(value).toEpochMilli()

    private data class Seed(val id: String, val versionId: String)

    private fun seed(
        owner: String,
        token: String,
        kind: String,
        suffix: String,
        createdAtMillis: Long,
        updatedAtMillis: Long?,
    ): Seed {
        val response = qa(
            "search-seed",
            mapOf(
                "owner" to owner,
                "token" to token,
                "kind" to kind,
                "suffix" to suffix,
                "createdAtMillis" to createdAtMillis.toString(),
                "updatedAtMillis" to updatedAtMillis?.toString(),
            ),
        )
        return Seed(response.getString("noteId"), response.getString("versionId"))
    }

    private fun openSearch() {
        compose.onNodeWithTag("pim-nav-notes").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(hasTestTag("notes-fulltext-open")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-fulltext-open").performScrollTo().performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun submit(query: String) {
        compose.onNode(hasTestTag("note-fulltext-search-query") and hasSetTextAction())
            .performScrollTo().performTextReplacement(query)
        click("note-fulltext-search-submit")
    }

    private fun click(tag: String) {
        compose.onNode(hasTestTag(tag) and hasClickAction()).performScrollTo().performClick()
    }

    private fun awaitResults(expected: Set<String>) {
        compose.waitUntil(30_000) { resultIds().toSet() == expected }
    }

    private fun awaitResults(expected: List<String>) {
        compose.waitUntil(30_000) { resultIds() == expected }
    }

    private fun resultIds(): List<String> =
        compose.onAllNodes(SemanticsMatcher("A04 result cards") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("note-fulltext-result-") == true
        }).fetchSemanticsNodes().map {
            it.config[SemanticsProperties.TestTag].removePrefix("note-fulltext-result-")
        }

    private fun resultTexts(noteId: String): List<String> =
        compose.onAllNodes(
            hasAnyAncestor(hasTestTag("note-fulltext-result-$noteId")),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }

    private fun awaitSearch(
        previousCount: Int,
        message: String,
        predicate: (JSONObject) -> Boolean,
    ): JSONObject {
        val deadline = System.currentTimeMillis() + 60_000
        var calls = emptyList<JSONObject>()
        while (System.currentTimeMillis() < deadline) {
            calls = searchCalls().drop(previousCount)
            calls.lastOrNull(predicate)?.let { return it }
            Thread.sleep(100)
        }
        throw AssertionError("$message；最近搜索摘要=${calls.takeLast(4)}")
    }

    private fun searchCalls(): List<JSONObject> {
        val array = summary().optJSONArray("searches") ?: JSONArray()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    private fun summary(): JSONObject = qa("summary")

    private fun JSONObject.itemIds(): List<String> {
        val array = optJSONArray("items") ?: JSONArray()
        return (0 until array.length()).map { array.getJSONObject(it).getString("id") }
    }

    private fun JSONObject.item(id: String): JSONObject? {
        val array = optJSONArray("items") ?: return null
        return (0 until array.length()).map { array.getJSONObject(it) }
            .firstOrNull { it.getString("id") == id }
    }

    private fun JSONObject.locations(): List<Location> {
        val array = optJSONArray("locations") ?: return emptyList()
        return (0 until array.length()).map { index ->
            val location = array.getJSONObject(index)
            Location(
                field = location.optString("field"),
                label = location.optString("label"),
                index = if (location.isNull("index")) null else location.optInt("index"),
            )
        }
    }

    private fun assertPublishedContract(call: JSONObject) {
        assertTrue("已发布契约不得发送 noteFields", call.optString("noteFields").isEmpty())
        assertTrue("已发布契约不得发送 resultSetRevision", call.isNull("requestedRevision"))
        assertTrue("已发布契约不得返回 resultSetRevision", call.isNull("resultSetRevision"))
    }

    private data class Location(val field: String, val label: String, val index: Int?)

    private fun login(username: String) {
        showMain()
        completeServerSetupIfNeeded()
        if (loginGateVisible()) {
            submitLoginGate(username)
            return
        }
        compose.onNodeWithTag("pim-nav-settings").performClick()
        val logouts = compose.onAllNodesWithText("退出登录").fetchSemanticsNodes()
        if (logouts.isNotEmpty()) compose.onNodeWithText("退出登录").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("API 地址"))
            .performScrollTo().performTextReplacement(base)
        Espresso.closeSoftKeyboard()
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("用户名"))
            .performScrollTo().performTextReplacement(username)
        compose.onNode(hasSetTextAction() and hasText("密码"))
            .performScrollTo().performTextReplacement("password123")
        Espresso.closeSoftKeyboard()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("登录") and hasClickAction() and isEnabled())
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("登录", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitUntil(20_000) {
            TokenManager(context).snapshot().ownerName == username
        }
    }

    private fun completeServerSetupIfNeeded() {
        if (compose.onAllNodesWithTag("first-run-server").fetchSemanticsNodes().isEmpty()) {
            if (!loginGateVisible()) return
            val configured = ServerSettingsStore(context, TokenManager(context)).getBaseUrl()
            val expected = PimServerEndpoints.from(base).apiBaseUrl.toString()
            if (configured == expected) return
            compose.onNodeWithTag("login-change-server").performScrollTo().performClick()
            compose.waitUntil(20_000) {
                compose.onAllNodesWithTag("first-run-server").fetchSemanticsNodes().isNotEmpty()
            }
        }
        compose.onNodeWithTag("first-run-server").performTextReplacement(base)
        Espresso.closeSoftKeyboard()
        compose.onNodeWithTag("first-run-connect").performClick()
        compose.waitUntil(30_000) { loginGateVisible() }
    }

    private fun loginGateVisible(): Boolean =
        compose.onAllNodesWithTag("login-username").fetchSemanticsNodes().isNotEmpty()

    private fun submitLoginGate(username: String) {
        compose.onNodeWithTag("login-username").performTextReplacement(username)
        compose.onNodeWithTag("login-password").performTextReplacement("password123")
        Espresso.closeSoftKeyboard()
        compose.onNodeWithTag("login-submit").performClick()
        compose.waitUntil(20_000) {
            TokenManager(context).snapshot().ownerName == username
        }
    }

    private fun showMain() {
        instrumentation.runOnMainSync {
            context.startActivity(
                Intent(context, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                ),
            )
        }
        compose.waitForIdle()
    }

    private fun isolatedServerOnly() {
        val supplied = InstrumentationRegistry.getArguments().getString("nativeNotesQaApi")
        assumeTrue("No isolated A04 search API supplied", supplied != null)
        base = checkNotNull(supplied)
        val target = PimServerEndpoints.from(base)
        require(target.webOrigin.host == "127.0.0.1" && target.webOrigin.port != 5858) {
            "A04 QA must use its own loopback port"
        }
    }

    private fun qa(path: String, params: Map<String, String?> = emptyMap()): JSONObject {
        val builder: HttpUrl.Builder = "${origin()}/__qa/$path".toHttpUrl().newBuilder()
        params.forEach { (key, value) -> if (value != null) builder.addQueryParameter(key, value) }
        val request = Request.Builder().url(builder.build()).get().build()
        return qaClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA $path 失败 HTTP ${response.code}: $body" }
            JSONObject(body)
        }
    }

    private fun qaText(path: String): String {
        val request = Request.Builder().url("${origin()}/__qa/$path".toHttpUrl()).get().build()
        return qaClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA $path 失败 HTTP ${response.code}: $body" }
            body
        }
    }

    private fun origin(): String = PimServerEndpoints.from(base).trustedOrigin
}
