package com.pim.app.notes

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import java.util.UUID
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A04-08/A04-09 已发布服务的同笔记更新与阅读返回取证。
 *
 * 旧版与新版都由隔离 Test API 的正式材料上传发布；冻结包按各自 versionId
 * 读回并核对输入/清单摘要。阅读期间高亮是否随新版撤销是产品待办：本类保留
 * 用户可见断言和实际失败，不把“返回后刷新”冒充“阅读期间实时更新”。
 */
class A04SearchReadingUpdateIsolatedAcceptanceTest : A04IsolatedSearchTestBase() {
    @Test
    fun sameNoteNewVersionKeepsIdentityAndRefreshesResultAfterReading() {
        val token = newToken("A04更新")
        val createdAt = at("2026-11-25T08:00:00Z")
        val oldTitle = "A04更新 旧版标题"
        val oldBody = "旧版正文包含 $token。"
        val old = seed(
            "notes-qa-carol", token, "body", "旧版", createdAt, createdAt + 60_000L,
            title = oldTitle, body = oldBody,
        )

        login("notes-qa-carol")
        openSearch()
        val before = searchCalls().size
        submit(token)
        val first = awaitSearch(before, "同笔记旧版没有返回真实结果") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        awaitResults(setOf(old.noteId))
        assertTrue("旧版搜索必须真实认证", first.optBoolean("authenticated"))
        assertEquals("旧版正文来源", listOf("正文"), first.item(old.noteId)!!.matchedFields())

        val editor = openResult(old.noteId)
        awaitTag("note-search-hit-block-${old.blockId}")
        assertEquals("阅读页必须先显示服务旧版标题", oldTitle,
            editor.model.notes.state.value.documents.getValue(old.noteId).title)
        assertEquals("阅读页必须先显示服务旧版正文", oldBody,
            editor.model.notes.state.value.documents.getValue(old.noteId)
                .blocks.single().getValue("text").jsonPrimitive.content)

        val newTitle = "A04更新 新版标题"
        val newBody = "新版正文包含 $token。"
        val updated = seed(
            "notes-qa-carol", token, "none", "新版", createdAt, createdAt + 120_000L,
            noteId = old.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = old.versionId,
            revision = 2L,
            title = newTitle,
            body = newBody,
        )
        assertNotEquals("同笔记更新必须使用新的材料版本", old.versionId, updated.versionId)
        assertEquals("同笔记更新必须递增修订", 2L, updated.revision)
        assertFrozenVersion(old, 1L, false, oldTitle, oldBody)
        assertFrozenVersion(updated, 2L, true, newTitle, newBody, expectedBaseVersionId = old.versionId)

        // A04-08：新版发布前/发布后，阅读页保留当前打开的旧内容；返回后搜索结果重判为新版。
        assertEquals("新版发布后阅读上下文不应被本机伪造替换", oldTitle,
            editor.model.notes.state.value.documents.getValue(old.noteId).title)
        awaitTag("note-search-hit-block-${old.blockId}")

        val beforeReturn = searchCalls().size
        backToSearch()
        val refreshed = awaitSearch(beforeReturn, "返回后没有重新读取同笔记最新版本") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        compose.waitUntil(30_000) {
            resultTexts(old.noteId).any { it.contains("新版标题") }
        }
        awaitResults(setOf(old.noteId))
        assertTrue("返回后结果卡必须显示新版标题", resultTexts(old.noteId).any { it.contains("新版标题") })
        assertFalse("返回后结果卡不得继续显示旧版标题", resultTexts(old.noteId).any { it.contains("旧版标题") })
        assertEquals("同一笔记更新后仍只保留一个结果身份",
            listOf(old.noteId), resultIds())
        assertEquals("返回后的服务结果必须仍命中正文", listOf("正文"),
            refreshed.item(old.noteId)!!.matchedFields())
        assertTrue("同笔记更新后结果行必须仍可见",
            compose.onAllNodes(hasTestTag("note-fulltext-result-${old.noteId}") and hasClickAction())
                .fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun readingHighlightIsWithdrawnWhenThePublishedRevisionStopsMatching() {
        val token = newToken("A04撤销")
        val createdAt = at("2026-11-26T08:00:00Z")
        val old = seed(
            "notes-qa-carol", token, "body", "撤销旧版", createdAt, createdAt,
            title = "A04撤销 旧版标题", body = "旧版正文包含 $token。",
        )

        login("notes-qa-carol")
        openSearch()
        submit(token)
        awaitResults(setOf(old.noteId))
        val editor = openResult(old.noteId)
        awaitTag("note-search-hit-block-${old.blockId}")
        assertTrue("打开旧版后应先存在正文命中高亮",
            tagsWithPrefix("note-search-hit-block-").isNotEmpty())

        val newTitle = "A04撤销 新版标题"
        val newBody = "新版正文已经移除目标词。"
        val updated = seed(
            "notes-qa-carol", token, "none", "撤销新版", createdAt, createdAt + 120_000L,
            noteId = old.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = old.versionId,
            revision = 2L,
            title = newTitle,
            body = newBody,
        )
        assertFrozenVersion(old, 1L, false, old.title, old.body)
        assertFrozenVersion(updated, 2L, true, newTitle, newBody, expectedBaseVersionId = old.versionId)
        awaitServiceTotal(token, 0)

        val deadline = System.currentTimeMillis() + 15_000
        var highlights = tagsWithPrefix("note-search-hit-block-")
        while (System.currentTimeMillis() < deadline && highlights.isNotEmpty()) {
            Thread.sleep(250)
            highlights = tagsWithPrefix("note-search-hit-block-")
        }
        val stillReading = awaitResumedActivity(NativeNotesActivity::class.java)
        val document = stillReading.model.notes.state.value.documents[old.noteId]
        assertNotNull("阅读页必须仍打开同一笔记才能判断实时高亮", document)
        assertTrue(
            "服务端新版已撤销命中，阅读页应在阅读期间撤销旧高亮；" +
                "实际高亮=$highlights，阅读标题=${document?.title}，正文=${document?.blocks}",
            highlights.isEmpty(),
        )
    }

    @Test
    fun returningAfterPublishedChangeRefreshesBothLoadedPagesAndDropsTheOldHit() {
        val token = newToken("A04分页")
        val fillerBase = at("2026-02-01T08:00:00Z")
        val fillers = (1..20).map { index ->
            seed(
                "notes-qa-carol", token, "body", "分页$index",
                fillerBase + index.toLong() * 86_400_000L, fillerBase + index.toLong() * 86_400_000L,
            )
        }
        val oldHit = seed(
            "notes-qa-carol", token, "body", "旧命中",
            at("2026-01-01T08:00:00Z"), at("2026-01-01T08:00:00Z"),
            title = "A04分页 旧命中标题", body = "旧分页正文包含 $token。",
        )

        login("notes-qa-carol")
        openSearch()
        submit(token, sortTag = "note-fulltext-sort-RecentCreated")
        val firstPage = fillers.reversed().map { it.noteId }
        awaitResults(firstPage)
        click("note-fulltext-search-more")
        awaitResults(firstPage + oldHit.noteId)

        openResult(oldHit.noteId)
        awaitTag("note-search-hit-block-${oldHit.blockId}")

        seed(
            "notes-qa-carol", token, "none", "旧命中新版",
            at("2026-01-01T08:00:00Z"), at("2026-01-01T08:00:00Z") + 120_000L,
            noteId = oldHit.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = oldHit.versionId,
            revision = 2L,
            title = "A04分页 旧命中新版标题",
            body = "新版正文已经移除目标词。",
        )
        val newHit = seed(
            "notes-qa-carol", token, "body", "新命中",
            at("2026-03-01T08:00:00Z"), at("2026-03-01T08:00:00Z"),
            title = "A04分页 新命中标题", body = "新分页正文包含 $token。",
        )

        val beforeReturn = searchCalls().size
        backToSearch()
        awaitSearch(beforeReturn, "返回后没有读回两页最新结果") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        val expected = listOf(newHit.noteId) + fillers.reversed().map { it.noteId }
        awaitResults(expected)
        assertEquals("返回后必须保留两页并换入新命中", expected, resultIds())
        assertFalse("旧命中退出后不得残留", resultIds().contains(oldHit.noteId))
        assertEquals("新命中只能出现一次", 1, resultIds().count { it == newHit.noteId })
        assertEquals("分页结果身份不得重复或丢失", 20,
            fillers.count { resultIds().contains(it.noteId) })
        compose.waitUntil(20_000) { focusedQueryMatches(token) }
        assertTrue("原命中退出后应聚焦仍保留的查询词", focusedQueryMatches(token))

        val returnedPages = searchCalls().drop(beforeReturn)
            .filter { it.optString("q") == token }
            .map { it.optString("page") }
            .toSet()
        assertEquals("返回后必须重读已加载的两页", setOf("1", "2"), returnedPages)
    }

    private fun awaitServiceTotal(token: String, expected: Int) {
        val deadline = System.currentTimeMillis() + 30_000
        var actual = -1
        while (System.currentTimeMillis() < deadline) {
            val data = apiGet(
                "search",
                mapOf(
                    "q" to token,
                    "scope" to "note",
                    "match" to "all",
                    "sort" to "relevance",
                    "page" to "1",
                    "pageSize" to "20",
                ),
            )
            actual = data.optInt("totalCount", -1)
            if (actual == expected) return
            Thread.sleep(250)
        }
        throw AssertionError("服务端搜索总数未变为 $expected，实际 $actual；$token")
    }
}
