package com.pim.app.notes

import com.pim.core.contract.NoteAsrTaskDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteSearchLandingTest {
    private val noteId = "11111111-1111-4111-8111-111111111111"
    private val firstBlockId = "22222222-2222-4222-8222-222222222222"
    private val photoBlockId = "33333333-3333-4333-8333-333333333333"
    private val hitBlockId = "44444444-4444-4444-8444-444444444444"

    @Test
    fun readingTabMatchesTheConfirmedSearchSourceDestination() {
        assertEquals(NoteReadingTab.Summary, noteReadingTabForSearchField("summary"))
        assertEquals(NoteReadingTab.Summary, noteReadingTabForSearchField("tags"))
        assertEquals(NoteReadingTab.Summary, noteReadingTabForSearchField("title"))
        assertEquals(NoteReadingTab.Overview, noteReadingTabForSearchField("overview"))
        assertEquals(NoteReadingTab.Document, noteReadingTabForSearchField("body"))
        assertEquals(NoteReadingTab.Document, noteReadingTabForSearchField("transcript"))
        assertEquals(NoteReadingTab.Document, noteReadingTabForSearchField(null))
    }

    @Test
    fun bodyIndexIsOneBasedOverEveryBlockAndOnlyMarkdownCanBeLandingTarget() {
        val note = note(
            blocks = listOf(
                markdown(firstBlockId, "第一段没有命中词。"),
                buildJsonObject {
                    put("id", photoBlockId)
                    put("kind", "photo")
                    put("assetId", "55555555-5555-4555-8555-555555555555")
                },
                markdown(hitBlockId, "第三段包含梯度与学习率。"),
            ),
        )

        val found = resolveNoteSearchLanding(
            note,
            NativeNoteSearchTarget(noteId, "学习率", "body", 3),
        )
        assertEquals(NoteSearchLandingStatus.Found, found.status)
        assertEquals(hitBlockId, found.blockId)
        assertEquals(3, found.blockOrdinal)
        assertEquals(listOf("学习率"), found.hitTerms)

        val photo = resolveNoteSearchLanding(
            note,
            NativeNoteSearchTarget(noteId, "学习率", "body", 2),
        )
        assertEquals(NoteSearchLandingStatus.Missing, photo.status)
        assertEquals(2, photo.blockOrdinal)
        assertNull(photo.blockId)
        assertNull(photo.excerpt)

        val stale = resolveNoteSearchLanding(
            note,
            NativeNoteSearchTarget(noteId, "已经删除的词", "body", 3),
        )
        assertEquals(NoteSearchLandingStatus.Missing, stale.status)
        assertNull(stale.excerpt)
    }

    @Test
    fun titleAndDerivedFieldsUseTheCurrentDocumentWithoutInventingABlock() {
        val note = note(
            title = "梯度实验记录",
            blocks = listOf(markdown(firstBlockId, "正文不参与标题命中。")),
            summary = "总结包含学习率。",
            overview = "概览提到梯度下降。",
            tags = listOf("课堂笔记", "学习率"),
        )

        val title = resolveNoteSearchLanding(
            note,
            NativeNoteSearchTarget(noteId, "梯度", "title", null),
        )
        assertEquals(NoteSearchLandingStatus.Found, title.status)
        assertNull(title.blockId)
        assertEquals(listOf("梯度"), title.hitTerms)

        val summary = resolveNoteSearchLanding(
            note,
            NativeNoteSearchTarget(noteId, "学习率", "summary", null),
        )
        assertEquals(NoteSearchLandingStatus.Found, summary.status)
        assertEquals("总结包含学习率。", summary.derivedText)
        assertEquals(listOf("学习率"), summary.hitTerms)

        val overview = resolveNoteSearchLanding(
            note,
            NativeNoteSearchTarget(noteId, "梯度下降", "overview", null),
        )
        assertEquals(NoteSearchLandingStatus.Found, overview.status)
        assertEquals("概览提到梯度下降。", overview.derivedText)

        val tags = resolveNoteSearchLanding(
            note,
            NativeNoteSearchTarget(noteId, "课堂笔记", "tags", null),
        )
        assertEquals(NoteSearchLandingStatus.Found, tags.status)
        assertEquals("课堂笔记、学习率", tags.derivedText)
        assertEquals(listOf("课堂笔记"), tags.hitTerms)
    }

    @Test
    fun nonEditorSourcesRemainElsewhereAndDoNotFabricateLocalText() {
        val note = note(blocks = listOf(markdown(firstBlockId, "正文。")))
        listOf("transcript", "image", "handwriting", "record", "analysis", "unknown").forEach { field ->
            val landing = resolveNoteSearchLanding(
                note,
                NativeNoteSearchTarget(noteId, "命中", field, 2),
            )
            assertEquals("$field must stay outside the editor", NoteSearchLandingStatus.Elsewhere, landing.status)
            assertNull(landing.excerpt)
            assertNull(landing.derivedText)
        }
    }

    @Test
    fun excerptMarksOnlyActualTermsCaseInsensitivelyAndKeepsOriginalText() {
        val text = "前文 Gradient 与 学习率 后文，未包含另一个词。"
        assertTrue(noteSearchTextMatches(text, "gradient 学习率 缺词"))
        assertFalse(noteSearchTextMatches(text, "缺词"))

        val excerpt = noteSearchExcerpt(text, "gradient 学习率 缺词")
        checkNotNull(excerpt)
        assertEquals(text, excerpt.joinToString("") { it.text })
        assertEquals(listOf("Gradient", "学习率"), excerpt.filter { it.hit }.map { it.text })
        assertFalse(excerpt.any { it.hit && it.text == "缺词" })

        assertNull(noteSearchExcerpt("内容已经替换。", "梯度"))
    }

    @Test
    fun transcriptTaskSelectionUsesSameNoteThenServerSnapshotThenLatestUpdate() {
        val otherNoteId = "99999999-9999-4999-8999-999999999999"
        val olderSnapshot = task(noteId = noteId, taskId = "older", updatedAt = 100, hasTask = true)
        val newerReceipt = task(noteId = noteId, taskId = "receipt", updatedAt = 900, hasTask = false)
        val newerSnapshot = task(noteId = noteId, taskId = "newer", updatedAt = 200, hasTask = true)
        val otherNote = task(noteId = otherNoteId, taskId = "other", updatedAt = 1_000, hasTask = true)

        assertEquals(
            newerSnapshot.taskId,
            chooseTranscriptTask(
                listOf(newerReceipt, otherNote, olderSnapshot, newerSnapshot),
                NativeNoteSearchTarget(noteId, "学习率", "transcript", 2),
            )?.taskId,
        )
        assertEquals(
            newerReceipt.taskId,
            chooseTranscriptTask(
                listOf(newerReceipt, otherNote),
                NativeNoteSearchTarget(noteId, "学习率", "transcript", 2),
            )?.taskId,
        )
        assertNull(
            chooseTranscriptTask(
                listOf(newerSnapshot),
                NativeNoteSearchTarget(noteId, "学习率", "body", 1),
            ),
        )
    }

    private fun note(
        blocks: List<JsonObject>,
        title: String = "未命名记录",
        summary: String? = null,
        overview: String? = null,
        tags: List<String>? = null,
    ): NoteDocument {
        val seed = NoteDocument.create()
        val extra = buildMap<String, kotlinx.serialization.json.JsonElement> {
            put("id", JsonPrimitive(noteId))
            put("title", JsonPrimitive(title))
            put("blocks", JsonArray(blocks))
            summary?.let { put("summary", JsonPrimitive(it)) }
            overview?.let { put("overview", JsonPrimitive(it)) }
            tags?.let { values -> put("tags", JsonArray(values.map { JsonPrimitive(it) })) }
        }
        return NoteDocument(JsonObject(seed.source + extra))
    }

    private fun markdown(id: String, text: String) = buildJsonObject {
        put("id", id)
        put("kind", "markdown")
        put("text", text)
    }

    private fun task(
        noteId: String,
        taskId: String,
        updatedAt: Long,
        hasTask: Boolean,
    ) = NoteAsrTaskRecord(
        taskId = taskId,
        versionId = "66666666-6666-4666-8666-666666666666",
        noteId = noteId,
        sourceTitle = "转写任务",
        totalSamples = 16_000,
        serverIdentity = "https://pim.example",
        ownerId = "77777777-7777-4777-8777-777777777777",
        ownerName = "alice",
        expectedUserId = "77777777-7777-4777-8777-777777777777",
        destination = null,
        localPhase = if (hasTask) NoteAsrIntentPhase.Accepted else NoteAsrIntentPhase.Prepared,
        task = if (hasTask) taskDto(noteId, taskId) else null,
        createdAtMillis = updatedAt,
        updatedAtMillis = updatedAt,
    )

    private fun taskDto(noteId: String, taskId: String) = NoteAsrTaskDto(
        completedSamples = 16_000,
        completedSegments = 1,
        createdAt = "2026-12-01T00:00:00Z",
        failedSegments = 0,
        inputSha256 = "input",
        language = "auto",
        manifestSha256 = "manifest",
        noteId = noteId,
        phase = "Succeeded",
        revision = "1",
        sampleRate = 16_000,
        stopRequested = false,
        taskId = taskId,
        totalSamples = 16_000,
        totalSegments = 1,
        updatedAt = "2026-12-01T00:00:01Z",
        versionId = "66666666-6666-4666-8666-666666666666",
    )
}
