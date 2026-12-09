package com.pim.app.notes

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class A04SearchIsolatedAcceptanceTest : IsolatedSearchActivityFixture() {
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
        assertNoteFirstPage(call)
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
        assertNoteFirstPage(first)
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
        assertNoteFirstPage(created)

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
        assertNoteFirstPage(edited)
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
        assertNoteFirstPage(aliceCall)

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
        assertNoteFirstPage(bobCall)
    }

    private fun assertNoteFirstPage(call: JSONObject) {
        assertEquals("note", call.getString("scope"))
        assertEquals("1", call.getString("page"))
        assertTrue("首屏应省略结果版本", call.isNull("requestedRevision"))
        assertTrue("纯笔记成功页应返回当前已发布的结果版本",
            !call.isNull("resultSetRevision") && call.getString("resultSetRevision").isNotBlank())
    }
}
