package com.pim.app.search

import com.pim.app.ui.shell.EmbedRequestAllowlist
import com.pim.app.ui.shell.EmbedRequestDecision
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q08 Important 3: task/calendar host pages may only cause native,
 * token-bearing GETs for the reviewed same-origin operations.
 */
class Q08HostRequestAllowlistTest {

    private val origin = "https://pim.example"

    @Test
    fun `reviewed task and calendar operations are proxied for host documents`() {
        val operations = listOf(
            "/api/v1/auth/me",
            "/api/v1/calendar/calendars",
            "/api/v1/calendar/task-books",
            "/api/v1/calendar/tasks?from=2026-12-01&to=2026-12-31",
            "/api/v1/calendar/tasks/t1",
            "/api/v1/calendar/tasks/t1/segments",
            "/api/v1/calendar/tasks/t1/timer",
            "/api/v1/calendar/events?from=2026-12-01",
            "/api/v1/calendar/events/e1",
            "/api/v1/calendar/layers",
        )

        for (mainDocumentPath in listOf("/tasks", "/calendar")) {
            for (operation in operations) {
                val decision = decide(operation, mainDocumentPath = mainDocumentPath)
                assertTrue(
                    "$operation from $mainDocumentPath must be proxied, was $decision",
                    decision is EmbedRequestDecision.Proxy,
                )
            }
        }
    }

    @Test
    fun `host documents cannot proxy writes other origins unknown paths or nested ids`() {
        val skipped = listOf(
            decide("/api/v1/calendar/tasks/t1", method = "POST"),
            decide("/api/v1/calendar/tasks/t1", rawUrl = "https://evil.example/api/v1/calendar/tasks/t1"),
            decide("/api/v1/calendar/tasks/t1/notes"),
            decide("/api/v1/calendar/events/e1/attendees"),
            decide("/api/v1/search"),
            decide("/api/v1/calendar/tasks/t1", mainDocumentPath = "/today"),
            decide("/api/v1/calendar/tasks/t1", referer = "$origin/somewhere"),
        )

        skipped.forEach { decision ->
            assertTrue("expected Skip, was $decision", decision is EmbedRequestDecision.Skip)
        }
    }

    @Test
    fun `legacy documents cannot proxy new host operations`() {
        val hostOperations = listOf(
            "/api/v1/auth/me",
            "/api/v1/calendar/calendars",
            "/api/v1/calendar/calendars?kind=calendar",
            "/api/v1/calendar/task-books",
            "/api/v1/calendar/tasks",
            "/api/v1/calendar/tasks?inbox=true",
            "/api/v1/calendar/tasks/t1",
            "/api/v1/calendar/tasks/t1/segments",
            "/api/v1/calendar/tasks/t1/timer",
            "/api/v1/calendar/events",
            "/api/v1/calendar/events?start=2026-12-01T00:00:00Z&end=2026-12-31T00:00:00Z",
            "/api/v1/calendar/events/e1",
            "/api/v1/calendar/layers?start=2026-12-01T00:00:00Z&end=2026-12-31T00:00:00Z",
        )
        for (doc in listOf("/embed/android/today", "/embed/android/tracks")) {
            for (operation in hostOperations) {
                val decision = decide(operation, mainDocumentPath = doc, referer = "$origin$doc")
                assertTrue(
                    "$operation from legacy $doc must be Skip, was $decision",
                    decision is EmbedRequestDecision.Skip,
                )
            }
        }
    }

    @Test
    fun `host documents cannot proxy legacy today operations`() {
        val legacyOperations = listOf(
            "/api/v1/mobile/location/analytics/overview",
            "/api/v1/mobile/location/analytics/tracks",
            "/api/v1/mobile/summary?date=2026-10-11",
        )
        for (doc in listOf("/tasks", "/calendar")) {
            for (operation in legacyOperations) {
                val decision = decide(operation, mainDocumentPath = doc, referer = "$origin$doc")
                assertTrue(
                    "$operation from host $doc must be Skip, was $decision",
                    decision is EmbedRequestDecision.Skip,
                )
            }
        }
    }

    @Test
    fun `referer and main document mismatch is skipped`() {
        // Legacy referer with host main document.
        assertTrue(
            decide(
                "/api/v1/calendar/tasks/t1",
                mainDocumentPath = "/tasks",
                referer = "$origin/embed/android/today",
            ) is EmbedRequestDecision.Skip,
        )
        // Host referer with legacy main document.
        assertTrue(
            decide(
                "/api/v1/mobile/summary?date=2026-10-11",
                mainDocumentPath = "/embed/android/today",
                referer = "$origin/tasks?task=t1",
            ) is EmbedRequestDecision.Skip,
        )
        // Host referer differing from host main document.
        assertTrue(
            decide(
                "/api/v1/calendar/events/e1",
                mainDocumentPath = "/calendar",
                referer = "$origin/tasks?task=t1",
            ) is EmbedRequestDecision.Skip,
        )
        // Legacy documents differing from each other.
        assertTrue(
            decide(
                "/api/v1/mobile/summary?date=2026-10-11",
                mainDocumentPath = "/embed/android/tracks",
                referer = "$origin/embed/android/today",
            ) is EmbedRequestDecision.Skip,
        )
    }

    @Test
    fun `host operations reject extra or malformed query parameters`() {
        val rejected = listOf(
            "/api/v1/auth/me?x=1",
            "/api/v1/calendar/task-books?x=1",
            "/api/v1/calendar/tasks/t1?x=1",
            "/api/v1/calendar/events/e1?x=1",
            "/api/v1/calendar/tasks/t1/segments?x=1",
            "/api/v1/calendar/tasks/t1/timer?x=1",
            "/api/v1/calendar/calendars?kind=bogus",
            "/api/v1/calendar/calendars?kind=calendar&kind=task",
            "/api/v1/calendar/calendars?x=1",
            "/api/v1/calendar/tasks?from=2026-12-01&to=2026-12-31",
            "/api/v1/calendar/tasks?inbox=yes",
            "/api/v1/calendar/tasks?page=abc",
            "/api/v1/calendar/tasks?pageSize=0",
            "/api/v1/calendar/tasks?unknown=1",
            "/api/v1/calendar/events?start=2026-12-01",
            "/api/v1/calendar/events?start=2026-12-01T00:00:00Z&end=2026-12-31T00:00:00Z&page=abc",
            "/api/v1/calendar/events?start=2026-12-01T00:00:00Z&end=2026-12-31T00:00:00Z&unknown=1",
            "/api/v1/calendar/layers?start=2026-12-01T00:00:00Z",
            "/api/v1/calendar/layers?start=2026-12-01T00:00:00Z&end=2026-12-31T00:00:00Z&unknown=1",
        )
        for (operation in rejected) {
            val decision = decide(operation)
            assertTrue(
                "$operation must be Skip, was $decision",
                decision is EmbedRequestDecision.Skip,
            )
        }
    }

    @Test
    fun `host operations require well formed path ids`() {
        val rejected = listOf(
            "/api/v1/calendar/tasks/batch-delete",
            "/api/v1/calendar/events/batch-delete",
            "/api/v1/calendar/tasks/batch%2Ddelete",
            "/api/v1/calendar/tasks/t1%2Fsegments",
            "/api/v1/calendar/tasks//segments",
            "/api/v1/calendar/tasks/t1/segments/extra",
            "/api/v1/calendar/tasks/t1/timer/extra",
            "/api/v1/calendar/events/e1/extra",
        )
        for (operation in rejected) {
            val decision = decide(operation)
            assertTrue(
                "$operation must be Skip, was $decision",
                decision is EmbedRequestDecision.Skip,
            )
        }
    }

    @Test
    fun `tasks path id cannot be a reserved action word even when encoded`() {
        val decision = decide("/api/v1/calendar/tasks/%62%61%74%63%68%2D%64%65%6C%65%74%65")
        assertTrue(
            "percent-encoded batch-delete must be Skip, was $decision",
            decision is EmbedRequestDecision.Skip,
        )
    }

    private fun decide(
        path: String,
        method: String = "GET",
        rawUrl: String? = null,
        mainDocumentPath: String = "/tasks",
        referer: String = "$origin/tasks?task=t1",
    ): EmbedRequestDecision = EmbedRequestAllowlist.decide(
        isForMainFrame = false,
        method = method,
        rawUrl = rawUrl ?: "$origin$path",
        requestHeaders = mapOf("Referer" to listOf(referer)),
        trustedOrigin = origin,
        mainDocumentPath = mainDocumentPath,
    )
}
