package com.pim.app.notes

import android.app.Activity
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
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.core.auth.TokenManager
import com.pim.core.settings.PimServerEndpoints
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * A04 已发布契约隔离取证共享层。
 *
 * 所有造数只经隔离 Test API 的正式材料上传链路；仪器断言只看正式入口、
 * 服务返回和原生阅读页。失败时保留实际搜索摘要与可见文本，不把本机预置
 * 状态当成服务器有效产出。
 */
abstract class A04IsolatedSearchTestBase {
    protected val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            isolatedServerOnly()
            qaText("reset")
        }

        override fun after() {
            runCatching { qaText("reset") }
        }
    }).around(compose)

    protected val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    protected val context get() = compose.activity.applicationContext
    protected val qaClient = OkHttpClient()
    protected lateinit var base: String

    protected data class SeedBlock(val id: String, val text: String)

    protected data class Seed(
        val noteId: String,
        val versionId: String,
        val blockId: String,
        val blocks: List<SeedBlock>,
        val baseVersionId: String?,
        val revision: Long,
        val title: String,
        val body: String,
        val summary: String?,
        val overview: String?,
        val tags: List<String>,
        val inputSha256: String,
        val noteSha256: String,
        val manifestSha256: String,
    )

    protected fun at(value: String): Long = Instant.parse(value).toEpochMilli()

    protected fun seed(
        owner: String,
        token: String,
        kind: String,
        suffix: String,
        createdAtMillis: Long,
        updatedAtMillis: Long?,
        noteId: String? = null,
        versionId: String? = null,
        baseVersionId: String? = null,
        revision: Long = 1,
        title: String? = null,
        body: String? = null,
        summary: String? = null,
        overview: String? = null,
        tags: List<String>? = null,
        blocks: List<SeedBlock>? = null,
    ): Seed {
        val response = qa(
            "search-seed",
            buildMap {
                put("owner", owner)
                put("token", token)
                put("kind", kind)
                put("suffix", suffix)
                put("createdAtMillis", createdAtMillis.toString())
                put("updatedAtMillis", updatedAtMillis?.toString())
                put("noteId", noteId)
                put("versionId", versionId)
                put("baseVersionId", baseVersionId)
                put("revision", revision.toString())
                put("title", title)
                put("body", body)
                put("summary", summary)
                put("overview", overview)
                put("tags", tags?.joinToString(","))
                put("blocks", blocks?.let { values ->
                    JSONArray(values.map { block ->
                        JSONObject(mapOf("id" to block.id, "kind" to "markdown", "text" to block.text))
                    }).toString()
                })
            },
        )
        val seededBlocks = blocks ?: listOf(
            SeedBlock(response.getString("blockId"), response.getString("body")),
        )
        return Seed(
            noteId = response.getString("noteId"),
            versionId = response.getString("versionId"),
            blockId = seededBlocks.first().id,
            blocks = seededBlocks,
            baseVersionId = if (response.isNull("baseVersionId")) null
            else response.optString("baseVersionId").takeIf { it.isNotEmpty() },
            revision = response.getLong("revision"),
            title = response.getString("title"),
            body = response.getString("body"),
            summary = if (response.isNull("summary")) null
            else response.optString("summary").takeIf { it.isNotEmpty() },
            overview = if (response.isNull("overview")) null
            else response.optString("overview").takeIf { it.isNotEmpty() },
            tags = response.optJSONArray("tags").toStringList(),
            inputSha256 = response.getString("inputSha256"),
            noteSha256 = response.getString("noteSha256"),
            manifestSha256 = response.getString("manifestSha256"),
        )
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

    protected fun submit(query: String, sortTag: String? = null, matchTag: String? = null) {
        if (matchTag != null) click(matchTag)
        if (sortTag != null) click(sortTag)
        compose.onNode(hasTestTag("note-fulltext-search-query") and hasSetTextAction())
            .performScrollTo().performTextReplacement(query)
        click("note-fulltext-search-submit")
    }

    protected fun click(tag: String) {
        compose.onNode(hasTestTag(tag) and hasClickAction()).performScrollTo().performClick()
    }

    protected fun awaitResults(expected: Set<String>) {
        compose.waitUntil(60_000) { resultIds().toSet() == expected }
    }

    protected fun awaitResults(expected: List<String>) {
        compose.waitUntil(60_000) { resultIds() == expected }
    }

    protected fun awaitTag(tag: String, timeoutMillis: Long = 30_000) {
        compose.waitUntil(timeoutMillis) {
            compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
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

    protected fun textsUnderTag(tag: String): List<String> =
        compose.onAllNodes(
            hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag)),
            useUnmergedTree = true,
        )
            .fetchSemanticsNodes().flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    listOfNotNull(node.config.getOrNull(SemanticsProperties.EditableText)?.text)
            }.distinct()

    protected fun tagsWithPrefix(prefix: String): List<String> =
        compose.onAllNodes(SemanticsMatcher("A04 tags $prefix") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
        }, useUnmergedTree = true).fetchSemanticsNodes().mapNotNull {
            it.config.getOrNull(SemanticsProperties.TestTag)
        }

    /**
     * LazyColumn keeps an unplaced composition node for items it has evicted from the
     * viewport. Only placed nodes can be drawn, so user-visible absence must use this view
     * instead of treating the retained semantics cache as a still-visible highlight.
     */
    protected fun placedTagsWithPrefix(prefix: String): List<String> =
        compose.onAllNodes(SemanticsMatcher("A04 placed tags $prefix") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
        }, useUnmergedTree = true).fetchSemanticsNodes().filter {
            it.layoutInfo.isPlaced
        }.mapNotNull {
            it.config.getOrNull(SemanticsProperties.TestTag)
        }

    protected fun focusedQueryMatches(query: String): Boolean =
        compose.onAllNodes(
            hasTestTag("note-fulltext-search-query") and hasSetTextAction() and isFocused() and hasText(query),
        ).fetchSemanticsNodes().isNotEmpty()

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

    protected fun searchCalls(): List<JSONObject> {
        val array = summary().optJSONArray("searches") ?: JSONArray()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    protected fun summary(): JSONObject = qa("summary")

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

    protected fun JSONObject.matchedFields(): List<String> {
        val array = optJSONArray("matchedFields") ?: return emptyList()
        return (0 until array.length()).map { array.getString(it) }
    }

    protected data class Location(val field: String, val label: String, val index: Int?)

    protected fun assertPublishedContract(call: JSONObject) {
        assertTrue("已发布契约不得发送 noteFields", call.optString("noteFields").isEmpty())
        assertTrue("已发布契约不得发送 resultSetRevision", call.isNull("requestedRevision"))
        assertTrue("已发布契约不得返回 resultSetRevision", call.isNull("resultSetRevision"))
    }

    protected fun login(username: String) {
        showMain()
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

    protected fun openResult(noteId: String): NativeNotesActivity {
        val card = hasTestTag("note-fulltext-result-$noteId") and hasClickAction()
        compose.waitUntil(30_000) {
            compose.onAllNodes(card).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(card)[0].performScrollTo().performClick()
        val editor = awaitResumedActivity(NativeNotesActivity::class.java)
        compose.waitUntil(30_000) {
            editor.model.notes.state.value.documents[noteId] != null
        }
        return editor
    }

    protected fun backToSearch() {
        Espresso.pressBack()
        awaitResumedActivity(MainActivity::class.java)
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    protected fun <T : Activity> awaitResumedActivity(type: Class<T>): T {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            var found: T? = null
            instrumentation.runOnMainSync {
                found = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance(type)
                    .firstOrNull()
            }
            if (found != null) return checkNotNull(found)
            Thread.sleep(100)
        }
        throw AssertionError("未等到 ${type.simpleName} 进入 RESUMED；当前可见：${visibleTexts()}")
    }

    protected fun visibleTexts(): List<String> =
        compose.onAllNodes(SemanticsMatcher("visible text") { true })
            .fetchSemanticsNodes().flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            }.distinct().take(80)

    protected fun fetchVersion(versionId: String): JSONObject {
        return apiGet("native-notes/versions/$versionId")
    }

    protected fun apiGet(path: String, params: Map<String, String> = emptyMap()): JSONObject {
        val token = TokenManager(context).snapshot().tokens?.accessToken
            ?: throw AssertionError("缺少真实登录令牌，不能读取正式服务")
        val builder = "${base.trimEnd('/')}/$path".toHttpUrl().newBuilder()
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        val request = Request.Builder().url(builder.build())
            .header("Authorization", "Bearer $token")
            .get().build()
        return qaClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "读取 $path 失败 HTTP ${response.code}: $body" }
            val root = JSONObject(body)
            check(root.optInt("code") == 0) { "读取 $path 失败：$body" }
            root.getJSONObject("data")
        }
    }

    protected fun assertFrozenVersion(
        seed: Seed,
        expectedRevision: Long,
        expectedCurrent: Boolean,
        expectedTitle: String,
        expectedBody: String,
        expectedBaseVersionId: String? = null,
    ) {
        val version = fetchVersion(seed.versionId)
        val upload = version.getJSONObject("upload")
        assertEquals("冻结包版本身份", seed.versionId, upload.getString("versionId"))
        assertEquals("冻结包笔记身份", seed.noteId, upload.getString("noteId"))
        assertEquals("冻结包基础版本",
            expectedBaseVersionId,
            if (upload.isNull("baseVersionId")) null else upload.getString("baseVersionId"))
        assertEquals("冻结包当前版本标记", expectedCurrent, upload.getBoolean("isCurrent"))
        assertEquals("冻结包阶段", "Uploaded", upload.getString("phase"))
        val inputJson = version.getString("inputJson")
        val manifestJson = version.getString("manifestJson")
        val manifest = JSONObject(manifestJson)
        assertEquals("冻结包清单版本身份", seed.versionId, manifest.getString("versionId"))
        assertEquals("冻结包清单笔记身份", seed.noteId, manifest.getString("noteId"))
        assertEquals("冻结包清单修订", expectedRevision, manifest.getLong("revision"))
        assertEquals("冻结包输入摘要", sha256(inputJson), manifest.getString("inputSha256"))
        assertEquals("造数回执输入摘要", seed.inputSha256, manifest.getString("inputSha256"))
        assertEquals("冻结包清单摘要", sha256(manifestJson), seed.manifestSha256)
        val note = JSONObject(inputJson).getJSONObject("note")
        assertEquals("冻结包标题", expectedTitle, note.getString("title"))
        assertEquals("冻结包正文",
            expectedBody, seed.blocks.joinToString("\n\n") { it.text })
        val frozenBlocks = note.getJSONArray("blocks")
        assertEquals("冻结包正文块数", seed.blocks.size, frozenBlocks.length())
        seed.blocks.forEachIndexed { index, block ->
            val frozen = frozenBlocks.getJSONObject(index)
            assertEquals("冻结包块身份[$index]", block.id, frozen.getString("id"))
            assertEquals("冻结包块正文[$index]", block.text, frozen.getString("text"))
            assertEquals("冻结包块类型[$index]", "markdown", frozen.getString("kind"))
        }
        val files = manifest.getJSONArray("files")
        val noteFile = (0 until files.length())
            .map { files.getJSONObject(it) }
            .single { it.getString("path") == "note.json" }
        assertEquals("冻结包 note.json 摘要", seed.noteSha256, noteFile.getString("sha256"))
    }

    protected fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    protected fun newToken(prefix: String): String = prefix + UUID.randomUUID().toString().take(8)

    protected fun isolatedServerOnly() {
        val supplied = InstrumentationRegistry.getArguments().getString("nativeNotesQaApi")
        assumeTrue("No isolated A04 search API supplied", supplied != null)
        base = checkNotNull(supplied)
        val target = PimServerEndpoints.from(base)
        require(target.webOrigin.host == "127.0.0.1" && target.webOrigin.port != 5858) {
            "A04 QA must use its own loopback port"
        }
    }

    protected fun qa(path: String, params: Map<String, String?> = emptyMap()): JSONObject {
        val builder: HttpUrl.Builder = "${origin()}/__qa/$path".toHttpUrl().newBuilder()
        params.forEach { (key, value) -> if (value != null) builder.addQueryParameter(key, value) }
        val request = Request.Builder().url(builder.build()).get().build()
        return qaClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA $path 失败 HTTP ${response.code}: $body" }
            JSONObject(body)
        }
    }

    protected fun qaText(path: String): String {
        val request = Request.Builder().url("${origin()}/__qa/$path".toHttpUrl()).get().build()
        return qaClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA $path 失败 HTTP ${response.code}: $body" }
            body
        }
    }

    protected fun origin(): String = PimServerEndpoints.from(base).trustedOrigin

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { index -> optString(index).takeIf { it.isNotEmpty() } }
    }

    @After
    fun leaveReadingActivity() {
        var reading: NativeNotesActivity? = null
        instrumentation.runOnMainSync {
            reading = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance(NativeNotesActivity::class.java)
                .firstOrNull()
        }
        reading?.let { activity ->
            instrumentation.runOnMainSync { activity.finish() }
            compose.waitForIdle()
        }
        runCatching { showMain() }
    }
}
