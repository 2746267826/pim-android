package com.pim.app.notes

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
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
        awaitTag("note-search-derived-$field")
        val cardText = textsUnderTag("note-search-derived-$field")
        assertTrue("阅读页必须显示当前版本的$label：$cardText", cardText.any { it.contains(label) })
        val excerpt = textsUnderTag("note-search-excerpt-$field")
        assertTrue("阅读页必须显示服务当前快照的$label 摘录：$excerpt", excerpt.any { it.contains(token) })
        assertFalse("阅读页不得伪造正文块高亮", tagsWithPrefix("note-search-hit-block-").isNotEmpty())
        backToSearch()
        compose.waitUntil(30_000) {
            compose.onAllNodes(
                hasTestTag("note-fulltext-result-${seed.noteId}") and hasClickAction(),
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
