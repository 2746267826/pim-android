package com.pim.app.notes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import com.pim.core.contract.CreateCalendarRequest
import com.pim.core.contract.CreateEventRequest
import com.pim.core.contract.CreateTaskRequest
import com.pim.core.network.BoundUploadSession
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSearchIsolatedTest : IsolatedSearchActivityFixture() {
    private val user = "notes-qa-alice"

    @Test
    fun publishedApiPaginatesThreeDomainsAndRejectsAPureNoteRevisionForAnotherScope() {
        val keyword = "跨域分页" + UUID.randomUUID().toString().take(8)
        val expected = seedThreeDomains(keyword)
        val binding = BoundUploadSession(origin(), checkNotNull(sessions.snapshot().ownerId))
        val api = clients.noteSearchApiService(binding)
        runBlocking {
            val first = checkNotNull(api.search(keyword, scope = "all", page = 1, pageSize = 2).data)
            val second = checkNotNull(api.search(keyword, scope = "all", page = 2, pageSize = 2).data)
            assertEquals(3, first.totalCount)
            assertEquals(2, first.totalPages)
            assertEquals(2, first.items.size)
            assertEquals(1, second.items.size)
            assertTrue((first.groups + second.groups).all { it.failure == null })
            val hits = first.items + second.items
            assertEquals(expected, hits.associate { it.domain to it.id })
            val grouped = (first.groups + second.groups).flatMap { group ->
                group.items.map { hit -> group.domain to hit.id }
            }
            assertEquals(expected.toList().toSet(), grouped.toSet())
            assertEquals(expected["event"], hits.single { it.domain == "event" }.eventOccurrence?.eventId)
            assertTrue(hits.all { it.fieldLocations.orEmpty().any { loc -> loc.field == "title" } })

            val ts = at("2026-12-01T08:00:00Z")
            val extraNote = seed(user, keyword, "body", "纯笔记兼容对照", ts, ts)
            val notesPage = checkNotNull(api.search(keyword, scope = "notes", page = 1, pageSize = 1).data)
            val revision = checkNotNull(notesPage.resultSetRevision)
            val legacyNext = checkNotNull(api.search(keyword, scope = "notes", page = 2, pageSize = 1).data)
            assertEquals(2, notesPage.totalCount)
            val expectedNotes = setOf(expected.getValue("note"), extraNote.id)
            assertEquals(expectedNotes, setOf(notesPage.items.single().id, legacyNext.items.single().id))
            val (validHttp, validBody) = versionedPage(keyword, "notes", 2, 1, revision)
            assertEquals(200, validHttp)
            assertEquals(0, validBody.getInt("code"))
            val validData = validBody.getJSONObject("data")
            assertEquals(revision, validData.getString("resultSetRevision"))
            assertEquals(legacyNext.items.single().id, validData.getJSONArray("items").getJSONObject(0).getString("id"))

            val firstWithVersion = versionedPage(keyword, "notes", 1, 1, revision)
            val malformed = versionedPage(keyword, "notes", 2, 1, "invalid-version")
            for ((status, body) in listOf(firstWithVersion, malformed)) {
                assertEquals(400, status)
                assertEquals(40001, body.getInt("code"))
            }
            val (status, body) = versionedPage(keyword, "all", 2, 1, revision)
            val code = body.getInt("code")
            assertTrue("a pure-note revision cannot authorize a different result window", code != 0)
            record("published-cross-domain-pages", JSONObject()
                .put("firstCount", first.items.size).put("secondCount", second.items.size)
                .put("allDomains", true).put("pureNoteVersionedAndVersionlessPageMatch", true)
                .put("pureNoteInvalidArgumentsCode", malformed.second.getInt("code"))
                .put("aggregateRevisionPresent", first.resultSetRevision != null)
                .put("foreignScopeRevisionHttp", status).put("foreignScopeRevisionCode", code))
        }
    }

    // Probe the optional argument of the published HTTP contract until WorkspaceApi declares it.
    private fun versionedPage(keyword: String, scope: String, page: Int, pageSize: Int, revision: String): Pair<Int, JSONObject> {
        val url = (origin() + "/api/v1/search").toHttpUrl().newBuilder()
            .addQueryParameter("q", keyword).addQueryParameter("scope", scope)
            .addQueryParameter("page", page.toString()).addQueryParameter("pageSize", pageSize.toString())
            .addQueryParameter("resultSetRevision", revision).build()
        val access = checkNotNull(sessions.getAccessTokenForServer(base))
        val req = Request.Builder().url(url).header("Authorization", "Bearer " + access).build()
        return qaClient.newCall(req).execute().use { it.code to JSONObject(checkNotNull(it.body).string()) }
    }

    @Test
    fun publishedPartialFailurePreservesHealthyGroupsAndTheFailedDomainCanRetryAlone() {
        val keyword = "分组重试" + UUID.randomUUID().toString().take(8)
        val seeded = seedThreeDomains(keyword)
        val bound = BoundUploadSession(origin(), checkNotNull(sessions.snapshot().ownerId))
        val api = clients.noteSearchApiService(bound)
        qa("read-window", mapOf("action" to "fail-event", "key" to keyword))
        runBlocking {
            val partial = api.search(keyword, scope = "all", page = 1, pageSize = 20)
            assertEquals(0, partial.code)
            val data = checkNotNull(partial.data)
            assertEquals(seeded.filterKeys { it != "event" }, data.items.associate { it.domain to it.id })
            val failed = data.groups.single { it.domain == "event" }
            val failure = checkNotNull(failed.failure)
            assertTrue(failed.items.isEmpty() && failure.retryable && failure.correlationId.isNotBlank())
            assertTrue(failure.message.isNotBlank() && failure.code.isNotBlank() && failure.code != "4001")
            data.groups.filter { it.domain != "event" }.forEach { group ->
                assertTrue(group.failure == null)
                assertEquals(seeded[group.domain], group.items.single().id)
            }
            val retry = checkNotNull(api.search(keyword, scope = "event", page = 1, pageSize = 20).data)
            assertEquals("event", retry.scope)
            assertTrue(retry.groups.single().failure == null)
            assertEquals(seeded["event"], retry.items.single().id)
            val calls = searchCalls().filter { it.optString("q") == keyword }
            assertEquals(listOf("all", "event"), calls.map { it.optString("scope") })
            assertTrue(calls.all { it.optInt("status") == 200 })
            record("published-partial-domain", JSONObject().put("http", 200)
                .put("healthyDomains", "note,task").put("retryScope", "event")
                .put("failureCode", failure.code).put("retryable", failure.retryable))
        }
    }

    @Test
    fun globalEntryFindsTheThreeObjectsAndOpensTheirActualDetails() {
        val keyword = "跨域入口" + UUID.randomUUID().toString().take(8)
        val expected = seedThreeDomains(keyword)
        compose.onNodeWithTag("pim-nav-more").performClick()
        val entry = hasText("全局搜索") and hasClickAction()
        compose.waitForIdle()
        val globalEntryAvailable = compose.onAllNodes(entry).fetchSemanticsNodes().size == 1
        if (globalEntryAvailable) {
            compose.onNode(entry).performScrollTo().performClick()
            compose.onNodeWithTag("workspace-search-query").performTextReplacement(keyword)
            click("workspace-search-submit")
        } else {
            // Exercise the shipping search surface too: report the missing objects, not just a missing button.
            openSearch()
            submit(keyword)
        }
        val call = awaitSearch(0, "未收到正式入口的认证查询") {
            it.optString("q") == keyword && it.optBoolean("authenticated")
        }
        val found = call.itemIds().toSet()
        record("global-entry", JSONObject().put("entryAvailable", globalEntryAvailable)
            .put("scope", call.optString("scope")).put("foundDomains", expected.filterValues { it in found }.keys.joinToString(",")))
        assertEquals("正式入口应返回任务、日程和笔记三类对象", expected.values.toSet(), found)
        assertEquals("all", call.optString("scope"))
        assertTrue("跨域查询应能从全局入口进入", globalEntryAvailable)
        for ((domain, label) in listOf("task" to "任务", "event" to "日程")) {
            val card = hasText(keyword + label) and hasClickAction()
            compose.onNode(card).performScrollTo().performClick()
            val detail = hasText(keyword + label + "详情")
            compose.waitUntil(15_000) { compose.onAllNodes(detail).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(detail).performScrollTo().assertIsDisplayed()
            assertTrue(expected.containsKey(domain))
            Espresso.pressBack()
            compose.onNodeWithTag("workspace-search-query").assertTextContains(keyword)
        }
        compose.onNode(hasText(keyword + " 标题命中 笔记") and hasClickAction()).performScrollTo().performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-search-hit-title"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val note = notes.state.value.documents[expected.getValue("note")]
        assertEquals(keyword + " 标题命中 笔记", note?.title)
    }

    @Test
    fun currentSummaryOpensItsOwnHighlightedExcerpt() =
        assertSourceLanding("summary", "note-search-excerpt-summary")

    @Test
    fun currentTranscriptOpensItsOwnAcceptedSegment() =
        assertSourceLanding("transcript", "note-asr-search-excerpt")

    private fun assertSourceLanding(field: String, landingTag: String) {
        login(user)
        val timestamp = at("2026-12-02T08:00:00Z")
        val keyword = "来源" + UUID.randomUUID().toString().take(8)
        val seeded = seed(user, keyword, field, "独立来源", timestamp, timestamp)
        openSearch()
        val before = searchCalls().size
        submit(keyword)
        awaitResults(setOf(seeded.id))
        val response = awaitSearch(before, "同版服务未返回指定来源") { it.optString("q") == keyword }
        val locations = checkNotNull(response.item(seeded.id)).locations()
        assertTrue(locations.any { it.field == field })
        assertFalse(locations.any { it.field == "title" || it.field == "body" })
        record("source-search-" + field, JSONObject().put("singleNoteMatch", true).put("field", field))
        openResult(seeded.id)
        val expected = hasTestTag(landingTag) and hasText(keyword, substring = true)
        if (field == "transcript") {
            val asr = model.asr
            compose.waitUntil(25_000) {
                compose.onAllNodes(expected, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() ||
                    (compose.onAllNodes(hasTestTag("note-asr-search-target")).fetchSemanticsNodes().isNotEmpty() &&
                        !asr.state.value.syncing && asr.state.value.message != null &&
                        asr.state.value.tasks.none { it.noteId == seeded.id })
            }
            val state = asr.state.value
            val task = state.tasks.singleOrNull { it.noteId == seeded.id && it.versionId == seeded.versionId }
            assertTrue("应能读回源任务。任务数=${state.tasks.size}，处理提示=${state.message}", task != null)
        }
        compose.waitUntil(20_000) { compose.onAllNodes(expected, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(expected, useUnmergedTree = true).assertIsDisplayed()
        record("source-landing-" + field, JSONObject().put("correctExcerptVisible", true))
    }

    private fun seedThreeDomains(keyword: String): Map<String, String> {
        val timestamp = at("2026-12-02T08:00:00Z")
        val note = seed(user, keyword, "title", "笔记", timestamp, timestamp)
        login(user)
        val binding = BoundUploadSession(origin(), checkNotNull(sessions.snapshot().ownerId))
        return runBlocking {
            val api = clients.workbenchApiService(binding)
            val calendar = checkNotNull(api.createCalendar(CreateCalendarRequest(name = "隔离日历")).data)
            val task = checkNotNull(api.createTask(CreateTaskRequest(calendarId = calendar.id, title = keyword + "任务",
                description = keyword + "任务详情", priority = 0, status = "NEEDS-ACTION")).data)
            val event = checkNotNull(api.createEvent(CreateEventRequest(calendarId = calendar.id,
                title = keyword + "日程", description = keyword + "日程详情", dtStart = "2026-12-09T08:00:00Z",
                dtEnd = "2026-12-09T09:00:00Z", timeZoneId = "UTC")).data)
            mapOf("note" to note.id, "task" to task.id, "event" to event.id)
        }
    }
}
