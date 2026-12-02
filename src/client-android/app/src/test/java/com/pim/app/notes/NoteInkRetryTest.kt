package com.pim.app.notes

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteInkRetryTest {
    @Test fun retryMergesAnExternalSameCardRepairIntoNewerUnsavedBodyAndCheckpoint() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val notesRoot = File(app.noBackupFilesDir, "notes")
        val repository = NoteRepository(app)
        repository.backgroundSaves = false
        repository.initialize()
        val id = repository.create()
        val first = markdownBlock("正文")
        val repairedInk = withInk(
            inkBlock(480f),
            InkData(width = 480f, height = 320f, strokes = listOf(InkStroke(listOf(InkPoint(24f, 32f))))),
        )
        val otherInk = withInk(
            inkBlock(220f),
            InkData(width = 220f, height = 160f, strokes = listOf(InkStroke(listOf(InkPoint(12f, 16f))))),
        )
        val tail = markdownBlock("末段")
        repository.update(id) {
            it.withBlocks(listOf(first, repairedInk, otherInk, tail))
        }
        val saved = repository.checkpoint(id)
        val store = NoteFileStore(notesRoot)
        val preview = File(notesRoot, "$id/${NoteFileStore.inkPath(repairedInk)}")
        val oldPreviewBytes = preview.readBytes()
        val corruptedBlock = withBrokenStrokes(repairedInk)
        val corrupted = saved.withBlocks(saved.blocks.map {
            if (it.string("id") == repairedInk.string("id")) corruptedBlock else it
        })
        File(notesRoot, "$id/note.json").writeText(corrupted.source.toString())
        repository.reload()
        assertEquals(corruptedBlock, repository.state.value.documents.getValue(id).blocks[1])

        repository.update(id) {
            it.replaceBlock(first.string("id")) { block ->
                withText(block, "未提交正文")
            }
        }
        val unsavedRevision = repository.state.value.documents.getValue(id).revision
        assertEquals(saved.revision + 1, unsavedRevision)
        assertEquals(saved.revision, repository.state.value.savedRevisions[id])

        File(notesRoot, "$id/note.json").writeText(saved.source.toString())
        val diskRead = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val retry = async(Dispatchers.IO) {
            repository.retryInkMaterial(id, repairedInk.string("id")) {
                diskRead.countDown()
                check(resume.await(10, TimeUnit.SECONDS)) { "Timed out waiting to resume retry" }
            }
        }
        assertTrue("retry must read the repaired card from disk before checkpoint", diskRead.await(10, TimeUnit.SECONDS))

        repository.update(id) {
            it.replaceBlock(first.string("id")) { block ->
                withText(block, "交错后正文")
            }
        }
        val checkpointDuringRetry = repository.checkpoint(id)
        assertEquals("the checkpoint must persist the newer interleaved body", "交错后正文", checkpointDuringRetry.blocks[0].string("text"))
        assertEquals("the repaired card must still wait for the same-card retry", corruptedBlock, store.readRecoverable(id).blocks[1])

        resume.countDown()
        retry.await()
        val merged = repository.state.value.documents.getValue(id)
        assertEquals(
            "retry must keep the original block order; actual=" + merged.blocks.joinToString { "${it.string("kind")}:${it.string("id")}" },
            listOf(first.string("id"), repairedInk.string("id"), otherInk.string("id"), tail.string("id")),
            merged.blocks.map { it.string("id") },
        )
        assertEquals("the newer interleaved body must survive the same-card repair", "交错后正文", merged.blocks[0].string("text"))
        assertEquals("the repaired card must use the bytes read from disk", repairedInk, merged.blocks[1])
        assertEquals("an unrelated ink card must keep its identity and bytes", otherInk, merged.blocks[2])
        assertEquals("the trailing Markdown must keep its identity and text", tail, merged.blocks[3])

        repository.checkpoint(id)
        val persisted = store.read(id)
        assertEquals("the final disk read must expose the interleaved body", "交错后正文", persisted.blocks[0].string("text"))
        assertEquals("the final disk read must expose the repaired same-card bytes", repairedInk, persisted.blocks[1])
        assertEquals("the final disk read must keep the unrelated card", otherInk, persisted.blocks[2])
        assertArrayEquals("the preview bytes for the repaired source must remain readable", oldPreviewBytes, preview.readBytes())
        assertNull(store.inspectInkMaterials(persisted).getValue(repairedInk.string("id")).problem)
    }

    @Test fun retryKeepsABodyPublishedAfterLatestReadAndRepairsOnThatNewerRevision() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val notesRoot = File(app.noBackupFilesDir, "notes")
        val repository = NoteRepository(app)
        repository.backgroundSaves = false
        repository.initialize()
        val id = repository.create()
        val first = markdownBlock("前段")
        val repairedInk = withInk(
            inkBlock(480f),
            InkData(width = 480f, height = 320f, strokes = listOf(InkStroke(listOf(InkPoint(24f, 32f))))),
        )
        val otherInk = withInk(
            inkBlock(220f),
            InkData(width = 220f, height = 160f, strokes = listOf(InkStroke(listOf(InkPoint(12f, 16f))))),
        )
        val tail = markdownBlock("末段")
        repository.update(id) {
            it.withBlocks(listOf(first, repairedInk, otherInk, tail))
        }
        val saved = repository.checkpoint(id)
        val store = NoteFileStore(notesRoot)
        val preview = File(notesRoot, "$id/${NoteFileStore.inkPath(repairedInk)}")
        val oldPreviewBytes = preview.readBytes()
        val corruptedBlock = withBrokenStrokes(repairedInk)
        val corrupted = saved.withBlocks(saved.blocks.map {
            if (it.string("id") == repairedInk.string("id")) corruptedBlock else it
        })
        File(notesRoot, "$id/note.json").writeText(corrupted.source.toString())
        repository.reload()
        assertEquals(corruptedBlock, repository.state.value.documents.getValue(id).blocks[1])

        repository.update(id) {
            it.replaceBlock(first.string("id")) { block ->
                withText(block, "读取前正文")
            }
        }
        val beforeReadRevision = repository.state.value.documents.getValue(id).revision
        assertEquals(saved.revision + 1, beforeReadRevision)

        File(notesRoot, "$id/note.json").writeText(saved.source.toString())
        val latestRead = CountDownLatch(1)
        val resume = CountDownLatch(1)
        repository.afterInkRetryLatestRead = {
            if (latestRead.count > 0) {
                latestRead.countDown()
                check(resume.await(10, TimeUnit.SECONDS)) { "Timed out waiting to resume retry" }
            }
        }
        try {
            val retry = async(Dispatchers.IO) {
                repository.retryInkMaterial(id, repairedInk.string("id"))
            }
            assertTrue("retry must read latest before the interleaved edit", latestRead.await(10, TimeUnit.SECONDS))
            assertEquals(
                "retry must capture the pre-interleave revision; actual=" +
                    repository.state.value.documents.getValue(id).revision,
                beforeReadRevision,
                repository.state.value.documents.getValue(id).revision,
            )

            repository.update(id) {
                it.replaceBlock(first.string("id")) { block ->
                    withText(block, "读取后正文")
                }
            }
            val newerRevision = repository.state.value.documents.getValue(id).revision
            assertEquals(beforeReadRevision + 1, newerRevision)
            resume.countDown()
            retry.await()

            val merged = repository.state.value.documents.getValue(id)
            assertEquals(
                "the body published after the retry snapshot must survive; actual=" +
                    merged.blocks[0].string("text"),
                "读取后正文",
                merged.blocks[0].string("text"),
            )
            assertEquals("the repaired card must use the bytes read from disk", repairedInk, merged.blocks[1])
            assertEquals("an unrelated ink card must keep its identity and bytes", otherInk, merged.blocks[2])
            assertEquals("the trailing Markdown must keep its identity and text", tail, merged.blocks[3])
            assertEquals(
                "the repair must publish exactly one revision over the newer body",
                newerRevision + 1,
                merged.revision,
            )

            repository.checkpoint(id)
            val persisted = store.read(id)
            assertEquals("the final disk read must expose the newer body", "读取后正文", persisted.blocks[0].string("text"))
            assertEquals("the final disk read must expose the repaired bytes", repairedInk, persisted.blocks[1])
            assertEquals("the final disk read must keep the unrelated card", otherInk, persisted.blocks[2])
            assertEquals("the final disk read must keep the tail", tail, persisted.blocks[3])
            assertEquals("the final disk read must keep the merged revision", newerRevision + 1, persisted.revision)
            assertArrayEquals("the preview bytes for the repaired source must remain readable", oldPreviewBytes, preview.readBytes())
            assertNull(store.inspectInkMaterials(persisted).getValue(repairedInk.string("id")).problem)
        } finally {
            repository.afterInkRetryLatestRead = null
            resume.countDown()
        }
    }

    private fun withBrokenStrokes(block: JsonObject) =
        JsonObject(
            block + ("ink" to buildJsonObject {
                put("width", 480f)
                put("height", 320f)
                put("strokes", JsonPrimitive("broken"))
            }),
        )

    private fun withText(block: JsonObject, text: String) =
        JsonObject(block + ("text" to JsonPrimitive(text)))
}
