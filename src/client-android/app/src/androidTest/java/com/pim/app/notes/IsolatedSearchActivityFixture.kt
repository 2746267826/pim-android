package com.pim.app.notes

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import androidx.lifecycle.ViewModelProvider
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import dagger.hilt.android.EntryPointAccessors
import com.pim.core.settings.PimServerEndpoints
import java.time.Instant
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/** Uses the real app, its Hilt graph, and loopback Test APIs on the CI device. */
abstract class IsolatedSearchActivityFixture {
    protected val compose = createAndroidComposeRule<MainActivity>()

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

    protected val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    protected val context get() = instrumentation.targetContext.applicationContext
    private val deps: SyncDepsEntryPoint get() = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
    protected val notes get() = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java).notes()
    protected val model get() = compose.runOnUiThread { ViewModelProvider(compose.activity)[NotesViewModel::class.java] }
    protected val sessions get() = deps.tokenManager()
    protected val clients get() = deps.apiClientProvider()
    protected val qaClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    protected lateinit var base: String

    protected fun at(value: String): Long = Instant.parse(value).toEpochMilli()

    protected data class Seed(val id: String, val versionId: String, val blockId: String)

    protected fun seed(
        owner: String,
        token: String,
        kind: String,
        suffix: String,
        createdAtMillis: Long,
        updatedAtMillis: Long?,
        server: String = base,
        noteId: String? = null,
    ): Seed {
        val response = qa(
            "search-seed",
            mapOf(
                "owner" to owner,
                "noteId" to noteId,
                "token" to token,
                "kind" to kind,
                "suffix" to suffix,
                "createdAtMillis" to createdAtMillis.toString(),
                "updatedAtMillis" to updatedAtMillis?.toString(),
            ),
            server,
        )
        return Seed(response.getString("noteId"), response.getString("versionId"), response.getString("blockId"))
    }

    protected fun openSearch() {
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

    protected fun submit(query: String) {
        compose.onNode(hasTestTag("note-fulltext-search-query") and hasSetTextAction())
            .performScrollTo().performTextReplacement(query)
        click("note-fulltext-search-submit")
    }

    protected fun click(tag: String) {
        compose.onNode(hasTestTag(tag) and hasClickAction()).performScrollTo().performClick()
    }

    /** The accessibility click activates the visible card even while a transient snackbar overlaps its center. */
    protected fun openResult(id: String) {
        compose.onNode(hasTestTag("note-fulltext-result-" + id) and hasClickAction())
            .performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
    }

    protected fun awaitResults(expected: Set<String>) {
        compose.waitUntil(30_000) { resultIds().toSet() == expected }
    }

    protected fun awaitResults(expected: List<String>) {
        compose.waitUntil(30_000) { resultIds() == expected }
    }

    protected fun resultIds(): List<String> =
        compose.onAllNodes(SemanticsMatcher("A04 result cards") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("note-fulltext-result-") == true
        }).fetchSemanticsNodes().map {
            it.config[SemanticsProperties.TestTag].removePrefix("note-fulltext-result-")
        }

    protected fun resultTexts(noteId: String): List<String> =
        compose.onAllNodes(
            hasAnyAncestor(hasTestTag("note-fulltext-result-$noteId")),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }

    protected fun awaitSearch(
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

    protected fun searchCalls(server: String = base): List<JSONObject> {
        val array = summary(server).optJSONArray("searches") ?: JSONArray()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    protected fun summary(server: String = base): JSONObject = qa("summary", server = server)

    protected fun JSONObject.itemIds(): List<String> {
        val array = optJSONArray("items") ?: JSONArray()
        return (0 until array.length()).map { array.getJSONObject(it).getString("id") }
    }

    protected fun JSONObject.item(id: String): JSONObject? {
        val array = optJSONArray("items") ?: return null
        return (0 until array.length()).map { array.getJSONObject(it) }
            .firstOrNull { it.getString("id") == id }
    }

    protected fun JSONObject.locations(): List<Location> {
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

    protected data class Location(val field: String, val label: String, val index: Int?)

    protected fun login(username: String, server: String = base, switchServer: Boolean = false) {
        showMain()
        compose.onNodeWithTag("pim-nav-settings").performClick()
        val logouts = compose.onAllNodesWithText("退出登录").fetchSemanticsNodes()
        if (!switchServer && logouts.isNotEmpty()) compose.onNodeWithText("退出登录").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("API 地址"))
            .performScrollTo().performTextReplacement(server)
        Espresso.closeSoftKeyboard()
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasSetTextAction() and hasText("用户名")).fetchSemanticsNodes().isNotEmpty()
        }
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
            val session = deps.tokenManager().snapshot()
            session.ownerName == username && session.serverIdentity == origin(server)
        }
    }

    protected fun showMain() {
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
        origin(base)
    }

    protected fun qa(path: String, params: Map<String, String?> = emptyMap(), server: String = base): JSONObject {
        val builder: HttpUrl.Builder = "${origin(server)}/__qa/$path".toHttpUrl().newBuilder()
        params.forEach { (key, value) -> if (value != null) builder.addQueryParameter(key, value) }
        val request = Request.Builder().url(builder.build()).get().build()
        return qaClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA $path 失败 HTTP ${response.code}: $body" }
            JSONObject(body)
        }
    }

    protected fun qaText(path: String, server: String = base): String {
        val request = Request.Builder().url("${origin(server)}/__qa/$path".toHttpUrl()).get().build()
        return qaClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA $path 失败 HTTP ${response.code}: $body" }
            body
        }
    }

    protected fun origin(server: String = base): String {
        val endpoint = PimServerEndpoints.from(server)
        require(endpoint.webOrigin.host == "127.0.0.1" && endpoint.webOrigin.port != 5858) {
            "QA requires a dedicated loopback test server"
        }
        return endpoint.trustedOrigin
    }

    protected fun secondServer(): String {
        val supplied = InstrumentationRegistry.getArguments().getString("secondNotesQaApi")
        assumeTrue("Paired isolated APIs were not supplied", supplied != null)
        val server = checkNotNull(supplied)
        check(origin(server) != origin(base))
        return server
    }

    protected fun record(name: String, observation: JSONObject) {
        val safe = JSONObject().put("case", name).put("observation", observation).toString()
        android.util.Log.i("PimSearchQA", safe)
    }
}
