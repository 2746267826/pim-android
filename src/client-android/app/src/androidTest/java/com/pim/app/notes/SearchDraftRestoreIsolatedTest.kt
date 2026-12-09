package com.pim.app.notes

import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.espresso.Espresso
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import java.io.IOException
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchDraftRestoreIsolatedTest : IsolatedSearchActivityFixture() {
    @Test
    fun committedEditorBodySurvivesFailedCheckpointAndSearchRestoreOfAnotherNote() {
        val stamp = at("2026-12-02T08:00:00Z")
        val word = UUID.randomUUID().toString().take(8)
        val first = seed("notes-qa-alice", word + "甲", "body", "编辑稿", stamp, stamp)
        val second = seed("notes-qa-alice", word + "乙", "body", "另一篇", stamp, stamp)
        login("notes-qa-alice")
        openSearch()
        submit(word + "甲")
        awaitResults(setOf(first.id))
        click("note-fulltext-result-" + first.id)
        val editor = awaitEditor(first.id)
        val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        val prior = store.read(first.id)
        val body = "编辑页已提交但未可靠落盘 " + word
        val mode = hasTestTag("markdown-mode-" + first.blockId)
        compose.onNodeWithTag("note-document").performScrollToNode(mode)
        if (compose.onAllNodes(mode and hasText("Markdown 源码")).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNode(mode).performScrollTo().performClick()
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(mode and hasText("富文本")).fetchSemanticsNodes().isNotEmpty()
        }
        notes.checkpointGateForTest = { id -> if (id == first.id) throw IOException("isolated checkpoint failure") }
        try {
            compose.runOnUiThread {
                val input = descendants(editor.window.decorView).filterIsInstance<MarkdownEditText>().single()
                input.requestFocus()
                input.setText(body)
                input.setSelection(body.length)
            }
            Espresso.closeSoftKeyboard()
            leaveEditor()
            compose.waitUntil(15_000) { first.id in notes.state.value.errors }
            val pending = notes.state.value
            val draft = pending.documents.getValue(first.id)
            val history = pending.editHistory.getValue(first.id)
            assertTrue(history.canUndo)
            assertTrue(draft.revision > prior.revision)
            assertEquals(prior.revision, pending.savedRevisions[first.id])
            assertEquals(prior.source, store.read(first.id).source)
            assertEquals(body, draft.blocks.single().string("text"))

            submit(word + "乙")
            awaitResults(setOf(second.id))
            click("note-fulltext-result-" + second.id)
            awaitEditor(second.id)
            assertEquals(second.blockId, store.read(second.id).blocks.single().string("id"))
            val merged = notes.state.value
            assertEquals(draft.source, merged.documents.getValue(first.id).source)
            assertEquals(history, merged.editHistory[first.id])
            assertEquals(prior.revision, merged.savedRevisions[first.id])
            assertTrue(first.id in merged.errors && merged.saveProblems[first.id] == pending.saveProblems[first.id])
            leaveEditor()
            openLocalRow(first.id)
            notes.checkpointGateForTest = null
            val retry = hasText("重试本地保存") and hasClickAction()
            compose.onNodeWithTag("note-document").performScrollToNode(retry)
            compose.onNode(retry).performClick()
            compose.waitUntil(20_000) {
                notes.state.value.savedRevisions[first.id] == draft.revision && first.id !in notes.state.value.errors
            }
            assertEquals(draft.source, store.read(first.id).source)
            leaveEditor()
            openLocalRow(first.id)
            assertEquals(draft.source, notes.state.value.documents.getValue(first.id).source)
            assertEquals(history, notes.state.value.editHistory[first.id])
            assertFalse(first.id in notes.state.value.saveProblems)
        } finally {
            notes.checkpointGateForTest = null
        }
    }

    @Test
    fun serverOrdinalCannotHighlightANewLocalBlockContainingTheSameKeyword() {
        val stamp = at("2026-12-02T08:00:00Z")
        val term = "索引来源" + UUID.randomUUID().toString().take(8)
        val hit = seed("notes-qa-alice", term, "body", "原稿", stamp, stamp)
        login("notes-qa-alice")
        openSearch()
        submit(term)
        awaitResults(setOf(hit.id))
        click("note-fulltext-result-" + hit.id)
        awaitEditor(hit.id)
        val returnedAfter = searchCalls().size
        leaveEditor()
        awaitSearch(returnedAfter, "返回后必须完成服务端复查") { it.optString("q") == term }
        val notesModel = model
        compose.waitUntil(15_000) { !notesModel.noteSearchState.value.loading && resultIds() == listOf(hit.id) }
        val original = notes.state.value.documents.getValue(hit.id)
        assertEquals(hit.blockId, original.blocks.single().string("id"))
        val inserted = markdownBlock(term + " 是另一个本机段落")
        notes.checkpointGateForTest = { id -> if (id == hit.id) throw IOException("isolated local revision") }
        try {
            compose.runOnUiThread { notes.update(hit.id) { it.withBlocks(listOf(inserted) + it.blocks) } }
            val current = notes.state.value.documents.getValue(hit.id)
            click("note-fulltext-result-" + hit.id)
            awaitEditor(hit.id)
            val wrong = hasTestTag("note-search-hit-block-" + inserted.string("id"))
            val right = hasTestTag("note-search-hit-block-" + hit.blockId)
            compose.waitUntil(15_000) {
                compose.onAllNodes(wrong or right or hasTestTag("note-search-target-body"), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue("服务端的序号不得标记内容不同的本机段落",
                compose.onAllNodes(wrong, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            val uncertain = hasText("核对", substring = true) or hasText("更新", substring = true)
            assertTrue("必须定位原块或说明此位置待核对",
                compose.onAllNodes(right or uncertain, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            assertEquals(current.source, notes.state.value.documents.getValue(hit.id).source)
            assertEquals(original.revision, notes.state.value.savedRevisions[hit.id])
        } finally {
            notes.checkpointGateForTest = null
        }
    }

    private fun leaveEditor() {
        compose.onNode(hasContentDescription("返回记录列表") and hasClickAction()).performClick()
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openLocalRow(id: String) {
        val row = hasTestTag("note-open-" + id)
        compose.onNodeWithTag("notes-library").performScrollToNode(row)
        compose.onNode(row).performClick()
        awaitEditor(id)
    }

    private fun awaitEditor(id: String): NativeNotesActivity {
        var current: NativeNotesActivity? = null
        compose.waitUntil(20_000) {
            instrumentation.runOnMainSync {
                current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<NativeNotesActivity>().singleOrNull { it.model.selectedId.value == id }
            }
            current != null
        }
        return checkNotNull(current)
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }
}
