package com.pim.app.notes

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A04-01/A04-04 已发布服务的来源取证。
 *
 * summary/overview/tags 不是客户端伪造字段：三者由隔离 Test API 的正式材料上传
 * 写入 note JSON，服务端 NoteSearchProvider 按同一快照解析；仪器从正式搜索入口
 * 核对返回字段、结果卡来源和原生阅读页的当前版本卡片。
 */
class A04SearchSourcesIsolatedAcceptanceTest : A04IsolatedSearchTestBase() {
    @Test
    fun summarySourceOpensSummaryTabAndRestoresSearchContext() {
        assertTabLanding(
            kind = "summary",
            expectedTab = "summary",
            targetTag = "note-reading-summary-hit",
        )
    }

    @Test
    fun overviewSourceOpensOverviewTabAndRestoresSearchContext() {
        assertTabLanding(
            kind = "overview",
            expectedTab = "overview",
            targetTag = "note-reading-overview-hit",
        )
    }

    @Test
    fun tagsSourceOpensSummaryTabHighlightsHeaderTagsAndRestoresSearchContext() {
        assertTabLanding(
            kind = "tags",
            expectedTab = "summary",
            targetTag = "note-search-hit-tags",
        )
    }

    @Test
    fun titleSourceOpensSummaryTabHighlightsHeaderTitleAndRestoresSearchContext() {
        assertTabLanding(
            kind = "title",
            expectedTab = "summary",
            targetTag = "note-search-hit-title",
        )
    }

    @Test
    fun publishedSearchReturnsSummaryOverviewAndTagsAsIndependentSources() {
        val token = newToken("A04来源")
        val summarySeed = seed(
            "notes-qa-carol", token, "summary", "总结",
            at("2026-11-24T08:00:00Z"), at("2026-11-24T08:00:00Z"),
        )
        val overviewSeed = seed(
            "notes-qa-carol", token, "overview", "概览",
            at("2026-11-23T08:00:00Z"), at("2026-11-23T08:00:00Z"),
        )
        val tagsSeed = seed(
            "notes-qa-carol", token, "tags", "标签",
            at("2026-11-22T08:00:00Z"), at("2026-11-22T08:00:00Z"),
        )

        login("notes-qa-carol")
        openSearch()
        val before = searchCalls().size
        submit(token)
        val call = awaitSearch(before, "摘要/概览/标签没有返回真实服务结果") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        awaitResults(setOf(summarySeed.noteId, overviewSeed.noteId, tagsSeed.noteId))
        assertTrue("来源搜索必须经过真实认证", call.optBoolean("authenticated"))
        assertEquals("来源搜索必须请求笔记域", "note", call.optString("scope"))
        assertEquals("三类来源必须各返回一条独立笔记", 3, call.optInt("totalCount"))
        assertPublishedContract(call)

        assertSource(call, summarySeed, "summary", "总结")
        assertSource(call, overviewSeed, "overview", "概览")
        assertSource(call, tagsSeed, "tags", "标签")

        assertTrue("总结结果卡应显示来源", resultTexts(summarySeed.noteId).any { it == "总结" })
        assertTrue("概览结果卡应显示来源", resultTexts(overviewSeed.noteId).any { it == "概览" })
        assertTrue("标签结果卡应显示来源", resultTexts(tagsSeed.noteId).any { it == "标签" })

        assertNativeSource(summarySeed, "summary", "总结", token)
        assertNativeSource(overviewSeed, "overview", "概览", token)
        assertNativeSource(tagsSeed, "tags", "标签", token)

        val seeds = summary().optJSONArray("seeds") ?: error("隔离宿主没有记录来源造数")
        val recorded = (0 until seeds.length()).map { seeds.getJSONObject(it) }
        listOf(summarySeed, overviewSeed, tagsSeed).forEach { seed ->
            val row = recorded.singleOrNull { it.optString("noteId") == seed.noteId }
            assertNotNull("宿主摘要必须记录 ${seed.noteId} 的真实上传", row)
            assertEquals("宿主摘要版本身份", seed.versionId, row!!.getString("versionId"))
            assertEquals("宿主摘要输入摘要", seed.inputSha256, row.getString("inputSha256"))
        }
    }

    private fun assertSource(call: org.json.JSONObject, seed: Seed, field: String, label: String) {
        val item = call.item(seed.noteId)
        assertNotNull("服务结果缺少 $field 来源", item)
        assertEquals("$field 必须只命中自己的来源", listOf(label), item!!.matchedFields())
        val location = item.locations().singleOrNull()
        assertNotNull("$field 必须返回字段位置", location)
        assertEquals("$field 机器字段", field, location!!.field)
        assertEquals("$field 展示标签", label, location.label)
        assertEquals("$field 不应伪造块序号", null, location.index)
    }

    private fun assertNativeSource(seed: Seed, field: String, label: String, token: String) {
        openResult(seed.noteId)
        if (field == "tags") {
            awaitTag("note-search-hit-tags")
            val tags = textsUnderTag("note-search-hit-tags")
            assertTrue("总结页头部必须显示命中的$label：$tags", tags.any { it.contains(token) })
        } else {
            awaitTag("note-search-derived-$field")
            val cardText = textsUnderTag("note-search-derived-$field")
            assertTrue("阅读页必须显示当前版本的$label：$cardText", cardText.any { it.contains(label) })
            val excerpt = textsUnderTag("note-search-excerpt-$field")
            assertTrue("阅读页必须显示服务当前快照的$label 摘录：$excerpt", excerpt.any { it.contains(token) })
        }
        assertFalse("阅读页不得伪造正文块高亮", tagsWithPrefix("note-search-hit-block-").isNotEmpty())
        backToSearch()
        compose.waitUntil(30_000) {
            compose.onAllNodes(
                hasTestTag("note-fulltext-result-${seed.noteId}") and hasClickAction(),
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * A04-04 的页面级判据：必须命中真实页签和目标节点，且返回后搜索条件、已加载行序
     * 与刚点击的命中都还在。目标笔记刻意放在最近创建排序的最后，以证明返回时仍能
     * 定位到原结果，而不是只看笔记页是否打开。
     */
    private fun assertTabLanding(kind: String, expectedTab: String, targetTag: String) {
        val token = newToken("A04页签$kind")
        val longText = (1..14).joinToString("\n") { line ->
            "第${line}行与目标词无关的当前版本内容。"
        } + "\n最后一行包含 $token。"
        val target = seed(
            "notes-qa-carol", token, kind, "目标",
            at("2026-11-20T08:00:00Z"), at("2026-11-20T08:00:00Z"),
            summary = longText.takeIf { kind == "summary" },
            overview = longText.takeIf { kind == "overview" },
        )
        val fillers = (1..7).map { index ->
            seed(
                "notes-qa-carol", token, "body", "填充$index",
                at("2026-11-${20 + index}T08:00:00Z"), at("2026-11-${20 + index}T08:00:00Z"),
            )
        }
        val expectedOrder = fillers.reversed().map { it.noteId } + target.noteId

        login("notes-qa-carol")
        openSearch()
        val before = searchCalls().size
        submit(
            token,
            matchTag = "note-fulltext-match-Any",
            sortTag = "note-fulltext-sort-RecentCreated",
        )
        val call = awaitSearch(before, "$kind 来源没有返回真实服务结果") {
            it.optString("q") == token && it.optInt("status") == 200 &&
                it.optString("sort") == "recent_created"
        }
        awaitResults(expectedOrder)
        assertTrue("来源搜索必须经过真实认证", call.optBoolean("authenticated"))
        assertEquals("来源搜索必须限定笔记范围", "note", call.optString("scope"))
        assertEquals("返回前应使用任一包含匹配", "any", call.optString("match"))
        assertEquals("最近创建排序必须由服务端返回", expectedOrder, resultIds())

        openResult(target.noteId)
        compose.waitUntil(30_000) {
            compose.onAllNodes(
                hasTestTag("note-reading-tab-$expectedTab") and isSelected(),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "总结/概览/标签命中必须选中目标页签，实际可见：${visibleTexts()}",
            compose.onAllNodes(hasTestTag("note-reading-tab-$expectedTab") and isSelected())
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "命中不能只打开笔记而默认停在正文页签",
            compose.onAllNodes(hasTestTag("note-reading-tab-document") and isSelected())
                .fetchSemanticsNodes().isEmpty(),
        )
        awaitTag(targetTag)
        compose.onNodeWithTag(targetTag, useUnmergedTree = true).assertIsDisplayed()
        assertTrue(
            "目标节点必须显示真实命中的当前版本内容：${textsUnderTag(targetTag)}",
            textsUnderTag(targetTag).any { it.contains(token) },
        )
        val highlightTag = when (kind) {
            "summary" -> "note-search-excerpt-summary"
            "overview" -> "note-search-excerpt-overview"
            else -> targetTag
        }
        awaitTag(highlightTag)
        compose.onNodeWithTag(highlightTag, useUnmergedTree = true).assertIsDisplayed()
        assertTrue(
            "高亮节点本身必须在可视区显示真实命中文本：${textsUnderTag(highlightTag)}",
            textsUnderTag(highlightTag).any { it.contains(token) },
        )

        backToSearch()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(hasTestTag("note-fulltext-search-query") and hasText(token))
                    .fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "返回后必须保留查询词",
            compose.onAllNodes(hasTestTag("note-fulltext-search-query") and hasText(token))
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回后必须保留笔记搜索范围",
            compose.onAllNodes(hasTestTag("note-fulltext-scope-note"), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回后必须保留任一包含匹配方式",
            compose.onAllNodes(hasTestTag("note-fulltext-match-Any") and isSelected())
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回后必须保留最近创建排序",
            compose.onAllNodes(hasTestTag("note-fulltext-sort-RecentCreated") and isSelected())
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回后必须保留已加载结果",
            compose.onAllNodes(hasText("已加载 ${expectedOrder.size} / ${expectedOrder.size} 篇", substring = true))
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertEquals("返回后结果行序不得漂移", expectedOrder, resultIds())
        compose.onNodeWithTag("note-fulltext-result-${target.noteId}", useUnmergedTree = true)
            .assertIsDisplayed()

        openResult(target.noteId)
        compose.waitUntil(30_000) {
            compose.onAllNodes(
                hasTestTag("note-reading-tab-$expectedTab") and isSelected(),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(targetTag, useUnmergedTree = true).assertIsDisplayed()
    }
}
