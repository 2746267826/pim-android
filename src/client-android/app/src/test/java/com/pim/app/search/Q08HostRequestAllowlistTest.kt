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
