package com.pim.app.notes

import android.os.SystemClock
import androidx.compose.ui.test.hasTestTag
import com.pim.core.network.BoundUploadSession
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real responses from two independent loopback APIs with one stable synthetic subject. */
class SearchServerSwitchIsolatedTest : IsolatedSearchActivityFixture() {
    private val user = "notes-qa-alice"
    private val timestamp = at("2026-12-02T08:00:00Z")

    @Test
    fun lateSecondPageCannotReplaceTheOtherServersWindow() {
        val second = secondServer()
        val keyword = "双服续页" + UUID.randomUUID().toString().take(8)
        val rows = (1..21).map { seed(user, keyword, "body", "甲服第$it 篇", timestamp, timestamp) }
        val onlyB = seed(user, keyword, "body", "乙服唯一记录", timestamp, timestamp, second)
        login(user)
        val subject = checkNotNull(sessions.snapshot().ownerId)
        openSearch()
        submit(keyword)
        compose.waitUntil(30_000) { resultIds().size == 20 }
        val firstWindow = resultIds()
        assertTrue(rows.map { it.id }.containsAll(firstWindow))

        val before = summary()
        control("hold", "second-page")
        try {
            click("note-fulltext-search-more")
            awaitCounter("heldReads", before.getInt("heldReads") + 1)
            login(user, second, switchServer = true)
            assertSameSubjectOnOtherServer(subject, second)
            openSearch()
            compose.waitUntil(15_000) { resultIds().isEmpty() }
            assertTrue("换服不能向新服务续读旧页", searchCalls(second).none { it.optString("q") == keyword })
            submit(keyword)
            awaitResults(setOf(onlyB.id))
        } finally {
            control("release")
        }
        awaitCounter("completedWindows", before.getInt("completedWindows") + 1)
        compose.waitForIdle()
        assertEquals(listOf(onlyB.id), resultIds())
        val state = model.noteSearchState.value
        assertEquals(1, state.page)
        assertEquals(1, state.totalCount)
        assertNull(model.searchTarget.value)
        // A validated real page on A reached our hold. A client-side cancellation may suppress its final response log.
        assertEquals(before.getInt("heldReads") + 1, summary().getInt("heldReads"))
        assertTrue(searchCalls(second).filter { it.optString("q") == keyword }.all { it.optString("page") == "1" })
        assertTrue(rows.all { !hasLocalCopy(it.id) })
        record("late-page", JSONObject().put("sameSubject", true).put("differentOrigins", true)
            .put("heldPageAt", "A").put("visibleWindow", "B").put("newOriginOldPageRequests", 0)
            .put("oldLocalCopies", 0))
    }

    @Test
    fun changingOnlyServerWhileOpeningAnUncachedHitDoesNotInstallOrOpenTheOldCopy() {
        val second = secondServer()
        val termA = "前服正文" + UUID.randomUUID().toString().take(8)
        val termB = "后服正文" + UUID.randomUUID().toString().take(8)
        val first = seed(user, termA, "body", "甲服版本", timestamp, timestamp)
        val next = seed(user, termB, "body", "乙服版本", timestamp, timestamp, second, noteId = first.id)
        assertTrue("测试须复用同一笔记身份且材料版本不同", first.id == next.id && first.versionId != next.versionId)
        val bindings = NoteSearchBindingStore(context)
        login(user)
        val subject = checkNotNull(sessions.snapshot().ownerId)
        openSearch()
        submit(termA)
        awaitResults(setOf(first.id))

        val a = summary()
        val b = summary(second)
        control("hold", "current-note")
        try {
            openResult(first.id)
            awaitCounter("heldReads", a.getInt("heldReads") + 1)
            login(user, second, switchServer = true)
            assertSameSubjectOnOtherServer(subject, second)
        } finally {
            control("release")
        }
        awaitCounter("completedWindows", a.getInt("completedWindows") + 1)
        val notesModel = model
        compose.waitUntil(15_000) { !notesModel.busy.value }
        assertNull(notesModel.searchTarget.value)
        assertNull(notesModel.selectedId.value)
        assertFalse(hasLocalCopy(first.id))
        assertFalse(bindings.hasMarker(first.id))
        assertFalse(File(context.noBackupFilesDir, "cloud-recording-archives/" + first.id).exists())
        assertEquals(a.getInt("materialReads"), summary().getInt("materialReads"))
        assertEquals(b.getInt("currentReads"), summary(second).getInt("currentReads"))
        assertEquals(b.getInt("materialReads"), summary(second).getInt("materialReads"))

        record("old-cloud-open-discarded", JSONObject().put("sameSubject", true).put("differentOrigins", true)
            .put("heldVersionAt", "A").put("newServerOldReads", 0).put("oldLocalBinding", false)
            .put("oldLocalFile", false).put("oldNavigation", false))
        openSearch()
        submit(termB)
        awaitResults(setOf(next.id))
        openResult(next.id)
        val landed = hasTestTag("note-search-hit-block-" + next.blockId)
        compose.waitUntil(30_000) {
            compose.onAllNodes(landed, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() ||
                (notesModel.message.value != null && !notesModel.busy.value)
        }
        assertTrue("显式打开乙服命中应安装对应正文并定位乙服块；当前提示=" + notesModel.message.value,
            compose.onAllNodes(landed, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        val document = NoteFileStore(File(context.noBackupFilesDir, "notes")).read(next.id)
        assertTrue(document.blocks.any { it.string("id") == next.blockId && it.string("text").contains(termB) })
        assertFalse(document.blocks.any { it.string("text").contains(termA) })
        assertTrue("落盘绑定应是同一甲用户在乙服的身份", bindings.read(next.id) == BoundUploadSession(origin(second), subject))
        assertTrue(summary(second).getInt("currentReads") > b.getInt("currentReads"))
        assertTrue(summary(second).getInt("materialReads") > b.getInt("materialReads"))
        record("cloud-open", JSONObject().put("sameSubject", true).put("differentOrigins", true)
            .put("heldCurrentAt", "A").put("oldMaterialRequests", 0).put("oldNavigation", false)
            .put("oldLocalCopy", false).put("newReadsBeforeExplicitOpen", 0)
            .put("openedAndStoredAfterExplicitOpen", "B").put("localBinding", "B"))
    }

    @Test
    fun failedAppendRetainsRowsAndRetriesOnlyTheMissingPage() {
        val keyword = "续页重试" + UUID.randomUUID().toString().take(8)
        val rows = (1..21).map { seed(user, keyword, "body", "重试$it", timestamp, timestamp) }
        login(user)
        openSearch()
        submit(keyword)
        compose.waitUntil(30_000) { resultIds().size == 20 }
        val before = resultIds()
        val faults = summary().getInt("simulatedFailures")
        control("fail-second-page")
        click("note-fulltext-search-more")
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-retry")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(faults + 1, summary().getInt("simulatedFailures"))
        assertEquals(before, resultIds())
        assertEquals(2, model.noteSearchState.value.retryPage)
        click("note-fulltext-search-retry")
        awaitResults(rows.map { it.id }.toSet())
        assertEquals(21, resultIds().size)
        assertEquals(before, resultIds().take(20))
        assertEquals(listOf("1", "2"), searchCalls().filter { it.optString("q") == keyword }.map { it.optString("page") })
    }

    private fun hasLocalCopy(id: String) = File(context.noBackupFilesDir, "notes/$id").exists()

    private fun assertSameSubjectOnOtherServer(subject: String, other: String) {
        val current = sessions.snapshot()
        assertTrue("实际登录须保持同一合成主键", current.ownerId == subject && current.ownerName == user)
        assertTrue("实际登录须绑定到另一服务", current.serverIdentity == origin(other) && origin(other) != origin())
    }

    private fun control(action: String, key: String? = null) {
        qa("read-window", mapOf("action" to action, "key" to key))
    }

    private fun awaitCounter(name: String, expected: Int) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (summary().getInt(name) >= expected) return
            SystemClock.sleep(75)
        }
        assertEquals("受控服务读取窗口 $name", expected, summary().getInt(name))
    }
}
