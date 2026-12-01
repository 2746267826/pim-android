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
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.math.abs
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
 * A04-11 已发布契约的真实 Test API 搜索失败取证。
 *
 * 业务失败由固定 API 内一次性、账号与关键词限定的临时 provider 产生，仍经过正式
 * [com.pim.core.contract.SearchGroupFailure] 与 X-Correlation-Id；第二页 503、
 * 首次超时和不可解析响应由隔离回环代理单独产生。两类来源在宿主摘要中分开记录。
 * 查询词和凭据不得进入新增本机诊断。
 */
class A04SearchFailureIsolatedAcceptanceTest {
    private val compose = createAndroidComposeRule<MainActivity>()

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

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext.applicationContext
    private val qaClient = OkHttpClient()
    private val archivedLogKeys = mutableSetOf<String>()
    private lateinit var base: String

    @Test
    fun noteDomainBusinessFailureRetriesInPlaceAndKeepsTheDiagnostic() {
        val query = newToken("A04业务故障")
        val titleHit = seed("notes-qa-alice", query, "title", "业务标题", at("2026-11-30T08:00:00Z"))
        val bodyHit = seed("notes-qa-alice", query, "body", "业务正文", at("2026-11-20T08:00:00Z"))

        login("notes-qa-alice")
        openSearch()
        val before = searchCalls().size
        val receipt = armSearchFault("business-error", query, page = 1)
        submit(query)

        awaitText("测试环境笔记搜索暂时不可用", 45_000)
        awaitTag("note-fulltext-search-error-details")
        val details = errorDetails()
        assertEquals("业务故障必须带真实服务关联号",
            "50301", details.single { it.startsWith("错误码 ") }.removePrefix("错误码 "))
        val correlation = details.single { it.startsWith("服务端关联编号 ") }
            .removePrefix("服务端关联编号 ")
        val diagnosticId = diagnosticId(details)

        val failedCall = awaitSearch(before, "业务失败没有到达真实 SearchEndpoints") {
            it.optString("q") == query && it.optString("page") == "1" && it.optInt("status") == 200
        }
        assertTrue("业务失败请求必须真实登录", failedCall.optBoolean("authenticated"))
        assertEquals("业务失败必须请求笔记域", "note", failedCall.optString("scope"))
        val groupFailure = checkNotNull(failedCall.optJSONObject("groupFailure")) {
            "真实搜索响应没有记录笔记域 failure；实际=$failedCall"
        }
        assertEquals("50301", groupFailure.getString("code"))
        assertTrue("真实业务失败应可重试", groupFailure.getBoolean("retryable"))
        assertEquals("RunDomainAsync 与服务响应关联号必须一致",
            correlation, groupFailure.getString("correlationId"))
        assertEquals("服务响应头与 group failure 关联号必须一致",
            correlation, failedCall.getString("correlationId"))
        assertEquals("actual-test-api-run-domain", groupFailure.getString("source"))

        val businessAttempt = awaitFaultRow("businessAttempts", receipt.getString("id"))
        assertEquals("actual-test-api-search-provider", businessAttempt.getString("source"))
        assertEquals("50301", businessAttempt.getString("code"))
        val serviceLog = awaitServiceLog(correlation)
        assertTrue("服务日志必须由真实 RunDomainAsync 记录：$serviceLog",
            serviceLog.getString("message").contains("Search domain") &&
                serviceLog.getString("message").contains("failed with domain error 50301"))
        assertTrue("服务日志必须带关联号：$serviceLog",
            serviceLog.getString("message").contains(correlation))
        assertTrue("服务日志必须保留真实领域异常：$serviceLog",
            serviceLog.optString("exceptionType").contains("DomainException"))
        assertFalse("新增故障摘要不得复制查询词", summary().getJSONObject("searchFaults").toString().contains(query))

        assertFailureLog(diagnosticId, query, reason = "business", page = 1,
            errorCode = "50301", correlationId = correlation)

        val retryBefore = searchCalls().size
        click("note-fulltext-search-retry")
        awaitResults(setOf(titleHit.id, bodyHit.id))
        val retryCall = awaitSearch(retryBefore, "业务失败后原位重试没有成功") {
            it.optString("q") == query && it.optString("page") == "1" && it.optInt("status") == 200 &&
                it.optJSONObject("groupFailure") == null
        }
        assertTrue("重试必须继续使用真实认证", retryCall.optBoolean("authenticated"))
        assertEquals("重试仍应请求第一页", "1", retryCall.optString("page"))
        assertPublishedContract(retryCall)
        awaitRetryLog(diagnosticId, page = 1)
        assertFailureLog(diagnosticId, query, reason = "business", page = 1,
            errorCode = "50301", correlationId = correlation)
        assertTrue("失败后重试成功不得清空原失败记录", relatedLogRows(diagnosticId).any {
            it.getString("tag") == NoteSearchRepository.SEARCH_FAILURE_LOG
        })
    }

    @Test
    fun nextPageProxy503KeepsLoadedHitsAndRetriesOnlyTheFailedPage() {
        val query = newToken("A04后页503")
        val seeded = (1..21).map { index ->
            seed(
                "notes-qa-alice",
                query,
                "body",
                "后页$index",
                at("2026-01-01T08:00:00Z").plus(index.toLong() * 3_600_000L),
            )
        }

        login("notes-qa-alice")
        openSearch()
        val before = searchCalls().size
        submit(query)
        val first = awaitSearch(before, "第一页没有返回真实服务结果") {
            it.optString("q") == query && it.optString("page") == "1" && it.optInt("status") == 200
        }
        val firstPageIds = first.itemIds()
        assertEquals("第一页应为 20 条", 20, firstPageIds.size)
        assertEquals("第一页不应有重复身份", firstPageIds.distinct().size, firstPageIds.size)
        awaitResults(firstPageIds.toSet())
        assertEquals("UI 第一页身份和行序必须来自真实服务响应", firstPageIds, resultIds())
        assertTrue("第一条真实搜索必须认证", first.optBoolean("authenticated"))
        assertEquals("真实第一页响应总命中数", 21, first.optInt("totalCount"))
        assertPublishedContract(first)

        val missing = seeded.map { it.id }.toSet() - firstPageIds.toSet()
        assertEquals("应恰有一条命中落在第二页", 1, missing.size)
        val secondPageId = missing.single()
        assertTrue("第二页请求前不得显示第二页命中",
            compose.onAllNodes(hasTestTag("note-fulltext-result-$secondPageId")).fetchSemanticsNodes().isEmpty())

        val more = compose.onNodeWithTag("note-fulltext-search-more")
        more.performScrollTo()
        val topBeforeFailure = compose.onNodeWithTag("note-fulltext-result-${firstPageIds.last()}")
            .fetchSemanticsNode().boundsInRoot.top

        val receipt = armSearchFault("proxy-503", query, page = 2)
        more.performClick()
        awaitText("服务暂不可用（503）", 45_000)
        awaitTag("note-fulltext-search-retry")
        assertEquals("续页失败必须保留第一页身份及行序", firstPageIds, resultIds())
        val topAfterFailure = compose.onNodeWithTag("note-fulltext-result-${firstPageIds.last()}")
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue("续页失败必须保留当前浏览位置：before=$topBeforeFailure after=$topAfterFailure",
            abs(topAfterFailure - topBeforeFailure) <= 2f)
        assertTrue("续页失败不得凭空显示第二页命中",
            compose.onAllNodes(hasTestTag("note-fulltext-result-$secondPageId")).fetchSemanticsNodes().isEmpty())
        assertTrue("续页失败应保留已加载计数",
            compose.onAllNodes(hasText("已加载 20 / 21 篇", substring = true)).fetchSemanticsNodes().isNotEmpty())

        val details = errorDetails()
        assertTrue("续页 HTTP 失败必须显示状态", details.contains("HTTP 503"))
        val correlation = details.single { it.startsWith("服务端关联编号 ") }
            .removePrefix("服务端关联编号 ")
        val diagnosticId = diagnosticId(details)
        val proxyAttempt = awaitFaultRow("proxyAttempts", receipt.getString("id"))
        assertEquals("isolated-loopback-proxy", proxyAttempt.getString("source"))
        assertEquals("第二页", 2, proxyAttempt.getInt("page"))
        assertTrue("代理故障请求应携带真实登录", proxyAttempt.getBoolean("authenticated"))
        assertEquals("代理故障关联号", correlation, proxyAttempt.getString("correlationId"))
        assertEquals("代理故障不应伪造成真实服务请求", before + 1, searchCalls().size)
        assertFalse("新增代理摘要不得复制查询词",
            summary().getJSONObject("searchFaults").toString().contains(query))
        assertFailureLog(diagnosticId, query, reason = "http", page = 2,
            httpStatus = 503, correlationId = correlation)

        val retryBefore = searchCalls().size
        click("note-fulltext-search-retry")
        compose.waitUntil(60_000) {
            resultIds().size == 21 &&
                compose.onAllNodes(hasTestTag("note-fulltext-result-$secondPageId")).fetchSemanticsNodes().isNotEmpty()
        }
        val retryCall = awaitSearch(retryBefore, "第二页重试没有走真实服务") {
            it.optString("q") == query && it.optString("page") == "2" && it.optInt("status") == 200
        }
        assertTrue("第二页重试必须认证", retryCall.optBoolean("authenticated"))
        assertEquals("第二页真实响应应只有一条", listOf(secondPageId), retryCall.itemIds())
        assertEquals("第二页响应总命中数", 21, retryCall.optInt("totalCount"))
        assertPublishedContract(retryCall)
        assertEquals("重试只补第二页，不重发首页", before + 2, searchCalls().size)
        assertEquals("重试后已有身份必须仍按原序在前", firstPageIds, resultIds().dropLast(1))
        assertEquals("第二页命中不得重复", 21, resultIds().distinct().size)
        assertEquals("第二页命中只出现一次", 1,
            compose.onAllNodes(hasTestTag("note-fulltext-result-$secondPageId")).fetchSemanticsNodes().size)
        assertTrue("重试后应显示完整已加载计数",
            compose.onAllNodes(hasText("已加载 21 / 21 篇", substring = true)).fetchSemanticsNodes().isNotEmpty())
        awaitRetryLog(diagnosticId, page = 2)
    }

    @Test
    fun firstPageNoResponseRecordsTimeoutAndRetriesWithoutSensitiveData() {
        val query = newToken("A04首次超时")
        val hit = seed("notes-qa-alice", query, "body", "超时", at("2026-10-01T08:00:00Z"))

        login("notes-qa-alice")
        openSearch()
        val callsBefore = searchCalls().size
        val receipt = armSearchFault("proxy-timeout", query, page = 1)
        submit(query)
        awaitText("查询超时，未收到服务器响应", 100_000)
        awaitTag("note-fulltext-search-retry", 10_000)
        val details = errorDetails()
        val diagnosticId = diagnosticId(details)
        assertFalse("未收到业务响应时不应伪造 HTTP 状态", details.any { it.startsWith("HTTP ") })
        assertFalse("未收到业务响应时不应伪造服务关联号", details.any { it.startsWith("服务端关联编号 ") })
        val proxyAttempt = awaitFaultRow("proxyAttempts", receipt.getString("id"))
        assertEquals("isolated-loopback-proxy", proxyAttempt.getString("source"))
        assertEquals("第一页", 1, proxyAttempt.getInt("page"))
        assertTrue("超时代理应看到真实登录请求", proxyAttempt.getBoolean("authenticated"))
        assertEquals("首次无响应发生时不应有真实搜索响应摘要", callsBefore, searchCalls().size)
        assertFailureLog(diagnosticId, query, reason = "timeout", page = 1)

        val retryBefore = searchCalls().size
        click("note-fulltext-search-retry")
        awaitResults(setOf(hit.id))
        val retryCall = awaitSearch(retryBefore, "首次超时后重试没有走真实服务") {
            it.optString("q") == query && it.optString("page") == "1" && it.optInt("status") == 200
        }
        assertTrue("超时重试必须真实认证", retryCall.optBoolean("authenticated"))
        assertEquals("超时重试仍请求第一页", "1", retryCall.optString("page"))
        awaitRetryLog(diagnosticId, page = 1)
    }

    @Test
    fun firstPageUnparseableResponseRecordsParseDiagnosticAndRetries() {
        val query = newToken("A04解析失败")
        val hit = seed("notes-qa-alice", query, "body", "解析", at("2026-09-01T08:00:00Z"))

        login("notes-qa-alice")
        openSearch()
        val callsBefore = searchCalls().size
        val receipt = armSearchFault("proxy-garbage", query, page = 1)
        submit(query)
        awaitText("搜索响应无法解析，请重试", 45_000)
        awaitTag("note-fulltext-search-retry")
        val details = errorDetails()
        val diagnosticId = diagnosticId(details)
        assertFalse("解析失败时服务未给出可用响应", details.any { it.startsWith("HTTP ") })
        val proxyAttempt = awaitFaultRow("proxyAttempts", receipt.getString("id"))
        assertEquals("isolated-loopback-proxy", proxyAttempt.getString("source"))
        assertEquals("第一页", 1, proxyAttempt.getInt("page"))
        assertTrue("解析失败请求也必须先经过真实登录", proxyAttempt.getBoolean("authenticated"))
        assertEquals("解析失败发生时不应有真实搜索响应摘要", callsBefore, searchCalls().size)
        assertFailureLog(diagnosticId, query, reason = "parse", page = 1)

        val retryBefore = searchCalls().size
        click("note-fulltext-search-retry")
        awaitResults(setOf(hit.id))
        val retryCall = awaitSearch(retryBefore, "解析失败后重试没有走真实服务") {
            it.optString("q") == query && it.optString("page") == "1" && it.optInt("status") == 200
        }
        assertTrue("解析失败重试必须真实认证", retryCall.optBoolean("authenticated"))
        awaitRetryLog(diagnosticId, page = 1)
    }

    private fun newToken(prefix: String): String =
        prefix + UUID.randomUUID().toString().take(8)

    private fun at(value: String): Long = Instant.parse(value).toEpochMilli()

    private data class Seed(val id: String, val versionId: String)

    private fun seed(
        owner: String,
        token: String,
        kind: String,
        suffix: String,
        createdAtMillis: Long,
        updatedAtMillis: Long? = createdAtMillis,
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

    private fun armSearchFault(kind: String, query: String, page: Int): JSONObject =
        qa(
            "search-fault",
            mapOf(
                "kind" to kind,
                "owner" to "notes-qa-alice",
                "query" to query,
                "page" to page.toString(),
                "count" to "1",
            ),
        )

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

    private fun awaitTag(tag: String, timeoutMillis: Long = 30_000) {
        compose.waitUntil(timeoutMillis) {
            compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitText(text: String, timeoutMillis: Long) {
        compose.waitUntil(timeoutMillis) {
            compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitResults(expected: Set<String>) {
        compose.waitUntil(60_000) { resultIds().toSet() == expected }
    }

    private fun resultIds(): List<String> =
        compose.onAllNodes(SemanticsMatcher("A04 failure result cards") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("note-fulltext-result-") == true
        }).fetchSemanticsNodes().map {
            it.config[SemanticsProperties.TestTag].removePrefix("note-fulltext-result-")
        }

    private fun errorDetails(): List<String> {
        compose.onNodeWithTag("note-fulltext-search-error-details").performScrollTo().performClick()
        compose.waitForIdle()
        return compose.onAllNodes(
            hasAnyAncestor(hasTestTag("note-fulltext-search-error-reference")),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }
    }

    private fun diagnosticId(details: List<String>): String =
        details.single { it.startsWith("本机诊断编号 ") }.removePrefix("本机诊断编号 ")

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

    private fun awaitFaultRow(arrayName: String, faultId: String): JSONObject {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            faultRows(arrayName).firstOrNull { it.optString("faultId") == faultId }?.let { return it }
            Thread.sleep(100)
        }
        throw AssertionError("宿主没有记录 $arrayName/$faultId：${summary()}")
    }

    private fun faultRows(arrayName: String): List<JSONObject> {
        val root = summary().optJSONObject("searchFaults") ?: return emptyList()
        val array = root.optJSONArray(arrayName) ?: return emptyList()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    private fun awaitServiceLog(correlationId: String): JSONObject {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            faultRows("serviceLogs").firstOrNull {
                it.optString("message").contains(correlationId)
            }?.let { return it }
            Thread.sleep(100)
        }
        throw AssertionError("宿主没有记录关联号 $correlationId 的真实服务日志：${summary()}")
    }

    private fun JSONObject.itemIds(): List<String> {
        val array = optJSONArray("items") ?: JSONArray()
        return (0 until array.length()).map { array.getJSONObject(it).getString("id") }
    }

    private fun assertPublishedContract(call: JSONObject) {
        assertTrue("已发布契约不得发送 noteFields", call.optString("noteFields").isEmpty())
        assertTrue("已发布契约不得发送 resultSetRevision", call.isNull("requestedRevision"))
        assertTrue("已发布契约不得返回 resultSetRevision", call.isNull("resultSetRevision"))
    }

    private fun assertFailureLog(
        diagnosticId: String,
        query: String,
        reason: String,
        page: Int,
        errorCode: String? = null,
        httpStatus: Int? = null,
        correlationId: String? = null,
    ) {
        val failure = awaitRelatedTag(diagnosticId, NoteSearchRepository.SEARCH_FAILURE_LOG)
        val details = failure.getJSONObject("details")
        assertEquals(diagnosticId, details.getString("diagnosticId"))
        assertEquals(if (page == 1) "first_page" else "next_page", details.getString("phase"))
        assertEquals(page, details.getInt("page"))
        assertEquals(reason, details.getString("reason"))
        assertEquals(errorCode, details.stringOrNull("errorCode"))
        assertEquals(correlationId, details.stringOrNull("correlationId"))
        if (httpStatus == null) {
            assertTrue("没有 HTTP 响应时状态应为 null", details.isNull("httpStatus"))
        } else {
            assertEquals(httpStatus, details.getInt("httpStatus"))
        }
        val raw = relatedLogText(diagnosticId)
        assertFalse("新增诊断不得包含查询词", raw.contains(query))
        assertFalse("新增诊断不得包含凭据", raw.contains("password123"))
        assertFalse("新增诊断不得包含 Authorization", raw.contains("Bearer "))
        archiveDeviceLog(failure)
    }

    private fun awaitRetryLog(diagnosticId: String, page: Int) {
        val retry = awaitRelatedTag(diagnosticId, NoteSearchRepository.SEARCH_RETRY_LOG)
        val details = retry.getJSONObject("details")
        assertEquals(diagnosticId, details.getString("retryOf"))
        assertEquals(page, details.getInt("page"))
        archiveDeviceLog(retry)
    }

    private fun archiveDeviceLog(row: JSONObject) {
        val raw = row.toString()
        if (!archivedLogKeys.add(raw)) return
        val request = Request.Builder()
            .url("${origin()}/__qa/device-log".toHttpUrl())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()
        qaClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "QA device-log 失败 HTTP ${response.code}: $body" }
        }
    }

    private fun awaitRelatedTag(diagnosticId: String, tag: String): JSONObject {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            relatedLogRows(diagnosticId).firstOrNull { it.optString("tag") == tag }?.let { return it }
            Thread.sleep(100)
        }
        throw AssertionError("本机日志没有 $tag/$diagnosticId")
    }

    private fun relatedLogRows(diagnosticId: String): List<JSONObject> {
        val dir = File(context.filesDir, "logs")
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "jsonl" }
            .flatMap { file ->
                file.useLines { lines ->
                    lines.filter { diagnosticId in it }.mapNotNull {
                        runCatching { JSONObject(it) }.getOrNull()
                    }.toList()
                }
            }
    }

    private fun relatedLogText(diagnosticId: String): String {
        val dir = File(context.filesDir, "logs")
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "jsonl" }
            .flatMap { file -> file.useLines { lines -> lines.filter { diagnosticId in it }.toList() } }
            .joinToString("\n")
    }

    private fun JSONObject.stringOrNull(name: String): String? =
        if (isNull(name)) null else optString(name)

    private fun login(username: String) {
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
