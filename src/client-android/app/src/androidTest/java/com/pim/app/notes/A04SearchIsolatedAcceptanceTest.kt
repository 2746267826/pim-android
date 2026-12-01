package com.pim.app.notes

import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelected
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
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * A04 正式页面 + 固定 Test API 的真实检索取证。
 *
 * 与 [A02A04AcceptanceRedTest] 的合成 HTTP 用例分开：这里不启动 MockWebServer，
 * 所有命中、排序、分页和 409 都由固定 API 的 `/api/v1/search` 产生。宿主仅负责
 * 用生产的 NoteMaterialUploadStore 造数、放行回环测试 API，并记录请求/响应摘要。
 * 图片、手写和冲突来源不在本版候选内，未在此伪造。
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
    private var editor: NativeNotesActivity? = null
    private val notesRoot get() = File(context.noBackupFilesDir, "notes")
    private val deps get() = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)

    @After
    fun closeOwnEditor() {
        editor?.let { activity -> instrumentation.runOnMainSync { activity.finish() } }
        editor = null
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

    @Test
    fun realSearchReturnsSameWordIdentityThroughAuthenticatedRequest() {
        val token = "A04首链" + UUID.randomUUID().toString().take(8)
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
        assertEquals("首链路必须带回两条真实命中", setOf(titleHit.id, bodyHit.id), call.itemIds().toSet())
        assertTrue("标题命中必须带标题位置",
            call.item(titleHit.id)?.locations().orEmpty().any { it.field == "title" && it.label == "标题" })
        assertTrue("正文命中必须带正文位置",
            call.item(bodyHit.id)?.locations().orEmpty().any {
                it.field == "body" && it.label == "正文" && it.index == 1
            })
        assertEquals("首链路结果总数", 2, call.optInt("totalCount"))
        assertTrue("首链路必须带回结果集合修订", REVISION.matches(call.revision().orEmpty()))
        assertTrue("标题卡应显示标题命中", resultTexts(titleHit.id).any { it == "标题" })
        assertTrue("正文卡应显示正文第一块命中", resultTexts(bodyHit.id).any { it == "正文 第 1 块" })
    }

    @Test
    fun titleBodyHitsAndTwoSortOrdersUseRealApiForOneAccount() {
        val token = "A04同词" + UUID.randomUUID().toString().take(8)
        val titleHit = seed("notes-qa-alice", token, "title", "标题", at("2026-11-30T08:00:00Z"),
            at("2026-11-30T08:00:00Z"))
        val bodyNullClock = seed("notes-qa-alice", token, "body", "空编辑时钟",
            at("2026-11-20T08:00:00Z"), null)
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
        assertTrue("搜索必须携带真实服务认证，实际调用：${first}", first.optBoolean("authenticated"))
        assertEquals("首查必须使用笔记域", "note", first.optString("scope"))
        assertEquals("默认必须请求全部内容范围", ALL_FIELDS, first.optString("noteFields"))
        assertEquals("首查总数", 3, first.optInt("totalCount"))
        assertEquals("首查结果身份", setOf(titleHit.id, bodyNullClock.id, bodyEdited.id), first.itemIds().toSet())
        assertTrue("标题命中必须有标题位置",
            first.item(titleHit.id)?.locations().orEmpty().any { it.field == "title" && it.label == "标题" })
        assertTrue("正文命中必须有第一块正文位置",
            first.item(bodyNullClock.id)?.locations().orEmpty().any {
                it.field == "body" && it.label == "正文" && it.index == 1
            })
        assertTrue("正文空编辑时钟的 updatedAt 必须是 null",
            checkNotNull(first.item(bodyNullClock.id)).isNull("updatedAt"))
        assertFalse("正文已编辑项必须带回 updatedAt",
            checkNotNull(first.item(bodyEdited.id)).isNull("updatedAt"))
        assertTrue("结果必须带回 resultSetRevision", REVISION.matches(first.revision().orEmpty()))
        assertTrue("标题卡应显示标题命中：${resultTexts(titleHit.id)}",
            resultTexts(titleHit.id).any { it == "标题" })
        assertTrue("正文卡应显示正文第一块命中：${resultTexts(bodyNullClock.id)}",
            resultTexts(bodyNullClock.id).any { it == "正文 第 1 块" })

        // 同一关键词切换最近创建：按服务端 createdAt 返回标题、空时钟、已编辑。
        var changed = searchCalls().size
        click("note-fulltext-sort-RecentCreated")
        click("note-fulltext-search-submit")
        val created = awaitSearch(changed, "最近创建没有返回服务端行序") {
            it.optString("sort") == "recent_created" && it.optInt("status") == 200
        }
        awaitResults(listOf(titleHit.id, bodyNullClock.id, bodyEdited.id))
        assertEquals("最近创建排序必须由 API 返回", listOf(titleHit.id, bodyNullClock.id, bodyEdited.id),
            created.itemIds())

        // 最近编辑：空编辑时钟回落到 createdAt，已编辑项应排到它前面。
        changed = searchCalls().size
        click("note-fulltext-sort-RecentEdited")
        click("note-fulltext-search-submit")
        val edited = awaitSearch(changed, "最近编辑没有返回服务端行序") {
            it.optString("sort") == "recent_edited" && it.optInt("status") == 200
        }
        awaitResults(listOf(titleHit.id, bodyEdited.id, bodyNullClock.id))
        assertEquals("最近编辑排序必须由 API 返回", listOf(titleHit.id, bodyEdited.id, bodyNullClock.id),
            edited.itemIds())
        assertTrue("最近编辑必须带回空时钟结果", edited.item(bodyNullClock.id) != null)

        // 范围筛选：取消标题后只让正文命中，取消正文后只让标题命中。
        changed = searchCalls().size
        click("note-fulltext-scope-Title")
        val bodyOnly = awaitSearch(changed, "取消标题范围没有重查") {
            it.optString("noteFields") == BODY_FIELDS && it.optInt("status") == 200
        }
        awaitResults(setOf(bodyNullClock.id, bodyEdited.id))
        assertEquals("取消标题后结果应只剩正文命中", setOf(bodyNullClock.id, bodyEdited.id),
            bodyOnly.itemIds().toSet())
        assertFalse("取消标题后不得返回标题命中", bodyOnly.itemIds().contains(titleHit.id))

        changed = searchCalls().size
        click("note-fulltext-scope-Title")
        click("note-fulltext-scope-Body")
        val titleOnly = awaitSearch(changed, "取消正文范围没有重查") {
            it.optString("noteFields") == TITLE_FIELDS && it.optInt("status") == 200
        }
        awaitResults(setOf(titleHit.id))
        assertEquals("取消正文后结果应只剩标题命中", setOf(titleHit.id), titleOnly.itemIds().toSet())
    }

    @Test
    fun revisedPageRestartsAtOneAndReturnsToTheOpenedResult() {
        val token = "A04续页" + UUID.randomUUID().toString().take(8)
        val hostIds = (1..20).map { index ->
            seed("notes-qa-alice", token, "body", "P%02d".format(index),
                at("2026-11-20T00:00:00Z") + index * 60_000L,
                at("2026-11-20T00:00:00Z") + index * 60_000L)
        }
        val localId = UUID.randomUUID().toString()
        val localTitle = "本机第二页 $token"
        val localDocument = createLocalNote(
            id = localId, title = localTitle, body = "本机正文包含 $token。",
            createdMillis = at("2026-11-01T08:00:00Z"),
        )
        login("notes-qa-alice")
        uploadLocal(localDocument)

        openSearch()
        val before = searchCalls().size
        submit(token)
        awaitSearch(before, "分页首查没有完成") {
            it.optString("sort") == "relevance" && it.optString("page") == "1" &&
                it.optInt("status") == 200
        }
        val beforeSort = searchCalls().size
        click("note-fulltext-sort-RecentCreated")
        click("note-fulltext-search-submit")
        val pageOne = awaitSearch(beforeSort, "排序首查没有返回分页首页") {
            it.optString("sort") == "recent_created" && it.optString("page") == "1" &&
                it.optInt("status") == 200 && it.optInt("totalCount") == 21
        }
        awaitResults(hostIds.map { it.id }.toSet())
        val firstRevision = pageOne.revision()
        assertTrue("首页必须带回结果集合 R1", REVISION.matches(firstRevision.orEmpty()))

        // 页间新增同一关键词的笔记，使旧 revision 在续第 2 页时失效。
        val mutation = seed("notes-qa-alice", token, "body", "页间新增",
            at("2026-11-20T00:00:00Z") + 21 * 60_000L,
            at("2026-11-20T00:00:00Z") + 21 * 60_000L)
        val beforeLoadMore = searchCalls().size
        click("note-fulltext-search-more")
        val rejected = awaitSearch(beforeLoadMore, "页间变化没有返回 409") {
            it.optString("page") == "2" && it.optInt("status") == 409
        }
        assertEquals("续页必须携带首页 R1", firstRevision, rejected.optional("requestedRevision"))
        assertEquals("服务端必须返回集合变化错误码", 40901, rejected.optInt("errorCode"))
        awaitText("从第一页重新搜索")
        assertTrue("失败时首页结果必须保留", resultIds().containsAll(hostIds.map { it.id }))

        val details = openErrorDetails()
        assertTrue("失败详情应显示 HTTP 409：$details", details.any { it.contains("HTTP 409") })
        assertTrue("失败详情应显示错误码 40901：$details", details.any { it.contains("错误码 40901") })
        rejected.optional("correlationId")?.let { correlation ->
            assertTrue("失败详情应显示服务端关联编号 $correlation：$details",
                details.any { it.contains("服务端关联编号 $correlation") })
        }
        val diagnosticId = details.firstOrNull { it.startsWith("本机诊断编号 ") }
            ?.removePrefix("本机诊断编号 ")
        assertNotNull("失败详情必须显示本机诊断编号：$details", diagnosticId)
        assertFailureDiagnosticLog(diagnosticId!!, token)

        val beforeRetry = searchCalls().size
        click("note-fulltext-search-retry")
        val restarted = awaitSearch(beforeRetry, "重开没有从第 1 页发起") {
            it.optString("page") == "1" && it.optInt("status") == 200
        }
        assertNull("重开首页不得携带旧 revision", restarted.optional("requestedRevision"))
        val secondRevision = restarted.revision()
        assertTrue("重开首页必须带回新 revision", REVISION.matches(secondRevision.orEmpty()))
        assertNotEquals("页间变化后 revision 必须改变", firstRevision, secondRevision)
        assertRetryDiagnosticLog(diagnosticId, token)
        compose.waitUntil(30_000) { resultIds().size == 20 && localId !in resultIds() }
        assertTrue("重开后仍应能继续加载第 2 页",
            compose.onAllNodes(hasTestTag("note-fulltext-search-more")).fetchSemanticsNodes().isNotEmpty())

        val beforeSecondPage = searchCalls().size
        click("note-fulltext-search-more")
        val secondPage = awaitSearch(beforeSecondPage, "重开后第 2 页仍未加载") {
            it.optString("page") == "2" && it.optInt("status") == 200
        }
        assertEquals("第 2 页必须沿用重开后的结果修订", secondRevision,
            secondPage.optional("requestedRevision"))
        awaitResults(hostIds.map { it.id }.toSet() + localId + mutation.id)
        assertTrue("重开后应加载全部 22 篇",
            compose.onAllNodes(hasText("已加载 22 / 22 篇", substring = true)).fetchSemanticsNodes().isNotEmpty())

        val target = compose.onAllNodes(hasTestTag("note-fulltext-result-$localId") and hasClickAction())[0]
        target.performScrollTo().assertIsDisplayed()
        val topBefore = resultTop(localId)
        assertNotNull("打开前应能定位第二页本机结果", topBefore)
        target.performClick()
        editor = awaitResumedActivity(NativeNotesActivity::class.java)
        assertEquals("第二页结果必须打开同一本机笔记", localId, editor!!.intent.data?.lastPathSegment)
        assertEquals("导航必须携带查询词", token, editor!!.intent.getStringExtra("native_note_search_query"))
        assertEquals("导航必须携带正文命中", "body", editor!!.intent.getStringExtra("native_note_search_field"))
        assertEquals("导航必须携带第一块", 1, editor!!.intent.getIntExtra("native_note_search_index", -1))
        val countBeforeBack = searchCalls().size

        Espresso.pressBack()
        awaitResumedActivity(MainActivity::class.java)
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("返回后查询词必须保留", 1,
            compose.onAllNodes(hasTestTag("note-fulltext-search-query") and hasText(token))
                .fetchSemanticsNodes().size)
        assertTrue("返回后最近创建排序必须保留",
            compose.onAllNodes(hasTestTag("note-fulltext-sort-RecentCreated") and isSelected())
                .fetchSemanticsNodes().isNotEmpty())
        assertTrue("返回后第二页结果必须保留",
            compose.onAllNodes(hasTestTag("note-fulltext-result-$localId")).fetchSemanticsNodes().isNotEmpty())
        assertTrue("返回后已加载总数必须保留",
            compose.onAllNodes(hasText("已加载 22 / 22 篇", substring = true)).fetchSemanticsNodes().isNotEmpty())
        val topAfter = resultTop(localId)
        assertNotNull("返回后第二页本机结果应仍在", topAfter)
        assertTrue("返回应保留浏览位置: before=$topBefore after=$topAfter",
            kotlin.math.abs(topAfter!! - topBefore!!) <= 24f)
        assertEquals("返回不得重新发起搜索", countBeforeBack, searchCalls().size)
    }

    @Test
    fun anotherAccountNeverReceivesTheFirstAccountsSearchResult() {
        val token = "A04隔离" + UUID.randomUUID().toString().take(8)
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
        assertEquals("甲账号只能收到甲的笔记", listOf(alice.id), aliceCall.itemIds())
        assertFalse("甲账号不得收到乙的笔记", aliceCall.itemIds().contains(bob.id))

        login("notes-qa-bob")
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isEmpty()
        }
        openSearch()
        before = searchCalls().size
        submit(token)
        val bobCall = awaitSearch(before, "乙账号没有返回自己的命中") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        awaitResults(setOf(bob.id))
        assertEquals("乙账号只能收到乙的笔记", listOf(bob.id), bobCall.itemIds())
        assertFalse("乙账号不得收到甲的笔记", bobCall.itemIds().contains(alice.id))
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

    private fun createLocalNote(
        id: String,
        title: String,
        body: String,
        createdMillis: Long,
    ): NoteDocument {
        val seed = NoteDocument.create()
        val document = seed.copy(
            source = JsonObject(
                seed.source + mapOf(
                    "id" to JsonPrimitive(id),
                    "title" to JsonPrimitive(title),
                    "createdAtMillis" to JsonPrimitive(createdMillis),
                    "lastEditedAtMillis" to JsonPrimitive(createdMillis),
                    "blocks" to JsonArray(listOf(markdownBlock(body))),
                ),
            ),
        )
        document.validate()
        NoteFileStore(notesRoot).save(document)
        runBlocking { deps.notes().reload() }
        compose.waitUntil(20_000) {
            deps.notes().state.value.documents[id]?.revision == document.revision
        }
        return document
    }

    private fun uploadLocal(document: NoteDocument) {
        val versionId = runBlocking { deps.materials().freeze(document, emptyList()) }
        compose.waitUntil(60_000) {
            deps.materials().state.value.entries.any {
                it.id == versionId && it.phase == NoteMaterialPhase.Ready
            }
        }
        val target = checkNotNull(deps.uploads().target()) { "登录后没有可用的隔离上传目标" }
        val jobId = runBlocking { deps.uploads().submit(versionId, target) }
        compose.waitUntil(120_000) {
            NoteUploadStore.at(context.noBackupFilesDir).jobs().any {
                it.id == jobId && it.phase == NoteUploadPhase.Uploaded
            }
        }
    }

    private fun openSearch() {
        compose.onNodeWithTag("pim-nav-notes").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty() &&
                deps.notes().state.value.loaded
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

    private fun awaitText(text: String) {
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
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

    private fun resultTop(noteId: String): Float? =
        compose.onAllNodes(hasTestTag("note-fulltext-result-$noteId"))
            .fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.top

    private fun openErrorDetails(): List<String> {
        compose.onNode(hasTestTag("note-fulltext-search-error-details")).performScrollTo().performClick()
        val reference = hasTestTag("note-fulltext-search-error-reference")
        return compose.onAllNodes(hasAnyAncestor(reference), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            }
    }

    private fun diagnosticRows(diagnosticId: String): List<JSONObject> {
        return File(context.filesDir, "logs").listFiles().orEmpty()
            .filter { it.isFile && it.extension == "jsonl" }
            .flatMap { file -> file.useLines { lines -> lines.filter { diagnosticId in it }.toList() } }
            .map(::JSONObject)
    }

    private fun assertFailureDiagnosticLog(diagnosticId: String, query: String) {
        val rows = diagnosticRows(diagnosticId)
        assertTrue("日志应包含搜索失败记录：$rows",
            rows.any { it.getString("tag") == NoteSearchRepository.SEARCH_FAILURE_LOG })
        assertFalse("搜索失败日志不得写入查询词", rows.any { query in it.toString() })
    }

    private fun assertRetryDiagnosticLog(diagnosticId: String, query: String) {
        val rows = File(context.filesDir, "logs").listFiles().orEmpty()
            .filter { it.isFile && it.extension == "jsonl" }
            .flatMap { file -> file.useLines { lines -> lines.filter { diagnosticId in it }.toList() } }
            .map(::JSONObject)
        assertTrue("日志应包含重试记录：$rows",
            rows.any { it.getString("tag") == NoteSearchRepository.SEARCH_RETRY_LOG })
        assertFalse("搜索重试日志不得写入查询词", rows.any { query in it.toString() })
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

    private fun JSONObject.revision(): String? = optional("resultSetRevision")

    private fun JSONObject.optional(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

    private data class Location(val field: String, val label: String, val index: Int?)

    private fun login(username: String) {
        showMain()
        compose.onNodeWithTag("pim-nav-settings").performClick()
        val logouts = compose.onAllNodesWithText("退出登录").fetchSemanticsNodes()
        if (logouts.isNotEmpty()) compose.onNodeWithText("退出登录").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("API 地址"))
            .performScrollTo().performTextReplacement(base)
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("用户名"))
            .performScrollTo().performTextReplacement(username)
        compose.onNode(hasSetTextAction() and hasText("密码"))
            .performScrollTo().performTextReplacement("password123")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("登录") and hasClickAction() and isEnabled())
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("登录", useUnmergedTree = true).performScrollTo().performClick()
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

    private fun <T : android.app.Activity> awaitResumedActivity(type: Class<T>): T {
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
        throw AssertionError("未等到 ${type.simpleName} 进入 RESUMED")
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

    private companion object {
        const val ALL_FIELDS = "title,body,transcript,summary,overview,tags"
        const val BODY_FIELDS = "body,transcript,summary,overview,tags"
        const val TITLE_FIELDS = "title,transcript,summary,overview,tags"
        val REVISION = Regex("[0-9a-fA-F]{64}")
    }
}
