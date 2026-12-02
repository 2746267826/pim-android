package com.pim.app.notes

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.rule.GrantPermissionRule
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.recording.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import com.pim.app.RequiresDevice

class NativeNotesDocumentTest {
    private val compose = createAndroidComposeRule<NativeNotesActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(GrantPermissionRule.grant(*(
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.RECORD_AUDIO)
    ))).around(compose)
    private val model get() = compose.activity.model
    private fun note(): NoteDocument = model.notes.state.value.documents.getValue(model.selectedId.value!!)
    private fun saved() {
        try {
            compose.waitUntil(15_000) { model.notes.state.value.savedRevisions[note().id] == note().revision }
        } catch (failure: Throwable) {
            val state = model.notes.state.value
            val document = runCatching { note() }.getOrNull()
            throw AssertionError(
                "note did not reach its saved revision; actual revision=${document?.revision}" +
                    " | savedRevision=${document?.let { state.savedRevisions[it.id] }}" +
                    " | errors=${document?.let { it.id in state.errors }}" +
                    " | saveProblem=${document?.let { state.saveProblems[it.id] }}" +
                    " | message=${model.message.value} | busy=${model.busy.value}",
                failure,
            )
        }
    }

    @After fun finishOnlyThisTestRecording() {
        model.recordings.state.value.session?.takeIf { it.active }?.let {
            RecordingController.finish(compose.activity, it.id)
            compose.waitUntil(10_000) { !model.recordings.state.value.active }
        }
    }

    @RequiresDevice
    @Test fun caretInsertionRealTouchInkResizeAndReopenPreserveEditableSource() {
        create()
        val text = "# Session\n\nbefore\nafter"
        edit(text, text.indexOf("after"))
        assertFalse(model.recordings.state.value.active)
        compose.onNodeWithTag("note-insert-menu").performClick()
        compose.onNodeWithTag("note-insert-ink").performClick()
        val inkId = note().blocks.single { it.string("kind") == "ink" }.string("id")
        assertEquals("# Session\n\nbefore\n", note().blocks[0].string("text"))
        assertEquals("after", note().blocks[2].string("text"))
        openMaterial(inkId)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("note-material-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("ink-draw-$inkId").performScrollTo().performClick()
        compose.onNodeWithTag("ink-canvas-$inkId").performTouchInput {
            down(Offset(30f, 30f)); moveTo(Offset(160f, 100f), 100); up()
        }
        compose.waitUntil(5000) { inkOf(note().blocks[1]).strokes.isNotEmpty() }
        val strokes = inkOf(note().blocks[1]).strokes
        compose.onNodeWithTag("ink-resize-$inkId").performScrollTo().performTouchInput {
            down(center); moveBy(Offset(90f, 120f), 100); up()
        }
        compose.waitUntil(5000) { inkOf(note().blocks[1]).height > 240f }
        val resized = inkOf(note().blocks[1])
        assertTrue(resized.width > 320f)
        assertEquals(strokes, resized.strokes)
        compose.onNodeWithText("关闭材料").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("note-material-sheet").fetchSemanticsNodes().isEmpty() }
        saved()
        val snapshot = note()
        assertEquals(snapshot, NoteFileStore(File(compose.activity.noBackupFilesDir, "notes")).read(snapshot.id))
        compose.activityRule.scenario.recreate()
        compose.waitUntil(5000) { model.selectedId.value == snapshot.id }
        assertEquals(snapshot, note())
        compose.onNodeWithTag("note-preview").performClick()
        awaitPreview("编辑笔记")
        compose.onNodeWithTag("note-preview").performClick()
        awaitPreview("预览笔记")
        assertEquals(snapshot, note())
        compose.onNodeWithContentDescription("返回记录列表").performClick()
        compose.waitUntil(5000) { model.selectedId.value == null }
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-${snapshot.id}"))
        compose.onNodeWithTag("note-open-${snapshot.id}").performScrollTo().performClick()
        assertEquals(snapshot, note())
    }

    @Test fun imageResultImportsRealBytesAtSavedAnchorAndFailedImageDoesNotAddBlock() {
        create()
        edit("beforeafter", 6)
        val sourceId = note().blocks.single().string("id")
        val bytes = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output); bitmap.recycle()
        }.toByteArray()
        compose.runOnUiThread {
            model.prepareMaterial(note().id, NoteInsertion(sourceId, 6))
            model.importPhoto({ ByteArrayInputStream(bytes) })
        }
        compose.waitUntil(10_000) { !model.busy.value && note().blocks.size == 3 }
        assertEquals("before", note().blocks[0].string("text"))
        assertEquals("after", note().blocks[2].string("text"))
        val photo = note().blocks[1]
        val file = model.notes.photoFile(note().id, photo.string("assetId"))
        assertArrayEquals(bytes, file.readBytes())
        assertNotNull(NoteFileStore.photoPreview(file))
        openMaterial(photo.string("id"))
        awaitOrFail("the inserted photo material sheet must open from the rich document", 10_000) {
            compose.onAllNodesWithTag("note-material-sheet").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("照片材料").assertIsDisplayed()
        compose.onNodeWithText("关闭材料").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("note-material-sheet").fetchSemanticsNodes().isEmpty() }
        saved()
        val before = note()
        compose.runOnUiThread {
            model.prepareMaterial(note().id, NoteInsertion(sourceId, 0))
            model.importPhoto({ ByteArrayInputStream("invalid".toByteArray()) })
        }
        compose.waitUntil(10_000) { !model.busy.value && model.message.value?.contains("导入失败") == true }
        assertEquals(before, note())
        assertTrue(file.exists())
    }

    @Test fun oneContinuousEditorEditsBothSidesOfNativeMaterialWithoutChangingIt() {
        create()
        closeSoftKeyboard()
        compose.runOnUiThread {
            model.notes.update(note().id) {
                it.withBlocks(listOf(markdownBlock("前段"), inkBlock(320f), markdownBlock("后段")))
            }
        }
        saved()
        compose.onNodeWithTag("note-document").performScrollToIndex(2)
        compose.waitUntil(15_000) { webOrNull() != null }
        compose.waitUntil(15_000) { eval("Boolean(document.querySelector('.tiptap'))") == "true" }
        assertEquals("continuous editor must expose one Tiptap document, two Markdown regions and the sandwiched material", "true", eval(
            "document.querySelectorAll('.tiptap').length===1 && document.querySelectorAll('.pim-region').length===2 && Boolean(document.querySelector('[data-pim-material]'))"
        ))
        val material = note().blocks[1]
        eval("""
            const region=document.querySelectorAll('.pim-region')[1];
            const range=document.createRange(); range.selectNodeContents(region.querySelector('p')); range.collapse(false);
            const selection=window.getSelection(); selection.removeAllRanges(); selection.addRange(range);
            document.querySelector('.tiptap').focus();
            document.execCommand('insertText', false, '。追加'); true
        """.trimIndent())
        compose.waitUntil(10_000) { note().blocks[2].string("text").contains("追加") }
        assertEquals("the Markdown region before the material must not change", "前段", note().blocks[0].string("text"))
        assertEquals("the sandwiched material must remain byte-identical at index 1", material, note().blocks[1])
        saved()
        val persisted = NoteFileStore(File(compose.activity.noBackupFilesDir, "notes")).read(note().id)
        assertEquals("saved note must read back by the same note id with the same block order", note(), persisted)
    }

    @Test fun crossMaterialReplacementUndoAndPersistedReadBackKeepBodyAndMaterialIdentity() {
        create()
        closeSoftKeyboard()
        compose.runOnUiThread {
            model.notes.update(note().id) {
                it.withBlocks(listOf(markdownBlock("前段"), inkBlock(320f), markdownBlock("后段"))).nextRevision()
            }
        }
        saved()
        val original = note()
        val firstId = original.blocks[0].string("id")
        val inkId = original.blocks[1].string("id")
        val lastId = original.blocks[2].string("id")
        val material = original.blocks[1]
        val materialPreview = File(compose.activity.noBackupFilesDir, "notes/${original.id}/${NoteFileStore.inkPath(material)}")
        val materialBytes = materialPreview.readBytes()
        compose.onNodeWithTag("note-document").performScrollToIndex(2)
        compose.waitUntil(15_000) { webOrNull() != null }
        compose.waitUntil(15_000) { eval("Boolean(document.querySelector('.tiptap'))") == "true" }

        eval("""
            const regions=document.querySelectorAll('.pim-region');
            const first=regions[0].querySelector('p').firstChild;
            const last=regions[1].querySelector('p').firstChild;
            const range=document.createRange();
            range.setStart(first, 0);
            range.setEnd(last, last.textContent.length);
            const selection=window.getSelection(); selection.removeAllRanges(); selection.addRange(range);
            document.querySelector('.tiptap').focus();
            document.execCommand('insertText', false, '替换后'); true
        """.trimIndent())
        awaitOrFail("replacement across the sandwiched ink card must reach the native document", 10_000) {
            note().blocks.size == 1
        }
        assertEquals("the replacement must actually change the body", "替换后", note().blocks[0].string("text"))
        assertEquals("the surviving Markdown region keeps the first region identity", firstId, note().blocks[0].string("id"))
        assertFalse("the sandwiched material must leave the body", note().blocks.any { it.string("id") == inkId })

        eval("window.PimEditor.command('undo'); true")
        awaitOrFail("undo must restore the ink card and the trailing Markdown region", 10_000) {
            note().blocks.size == 3
        }
        assertEquals("undo restores the original block order", listOf(firstId, inkId, lastId),
            note().blocks.map { it.string("id") })
        assertEquals("undo restores the first region text", "前段", note().blocks[0].string("text"))
        assertEquals("undo restores the material byte-identical at its original position", material, note().blocks[1])
        assertArrayEquals("undo restores the same material preview bytes", materialBytes, materialPreview.readBytes())
        assertEquals("undo restores the last region text", "后段", note().blocks[2].string("text"))

        saved()
        val persisted = NoteFileStore(File(compose.activity.noBackupFilesDir, "notes")).read(note().id)
        assertEquals("the same note id must read back the replaced-then-undone document", note(), persisted)
        assertEquals(material, persisted.blocks[1])
    }

    @Test fun oneDamagedInkCardKeepsWholeNoteOpenEditableAndRetryUnlocksTheSameCard() {
        create()
        closeSoftKeyboard()
        val validInk = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(20f, 30f))))))
        val damagedInk = withInk(inkBlock(480f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(40f, 50f))))))
        compose.runOnUiThread {
            model.notes.update(note().id) {
                it.withBlocks(listOf(markdownBlock("其他正文仍可编辑"), validInk, damagedInk, markdownBlock("末段"))).nextRevision()
            }
        }
        saved()
        val noteId = note().id
        val damagedId = damagedInk.string("id")
        val root = File(compose.activity.noBackupFilesDir, "notes")
        val store = NoteFileStore(root)
        val damagedPreview = File(root, "$noteId/${NoteFileStore.inkPath(damagedInk)}")
        val oldPreviewBytes = damagedPreview.readBytes()
        val corruptedBlock = JsonObject(damagedInk + ("ink" to JsonPrimitive("broken")))
        val corrupted = note().withBlocks(note().blocks.map { if (it.string("id") == damagedId) corruptedBlock else it })
        File(root, "$noteId/note.json").writeText(corrupted.source.toString())
        runBlocking { model.notes.reload() }
        compose.waitUntil(10_000) {
            model.notes.state.value.documents[noteId]?.blocks?.firstOrNull { it.string("id") == damagedId }
                ?.get("ink") is JsonPrimitive
        }

        compose.onNodeWithContentDescription("返回记录列表").performClick()
        compose.waitUntil(5_000) { model.selectedId.value == null }
        compose.onNodeWithTag("note-open-$noteId").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { model.selectedId.value == noteId }
        compose.onNodeWithTag("note-document").performScrollToIndex(2)
        compose.waitUntil(15_000) { eval("Boolean(document.querySelector('.tiptap'))") == "true" }
        openMaterial(damagedId)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("ink-recovery-$damagedId").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("ink-recovered-image-$damagedId").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("ink-recovery-message-$damagedId").assertExists()
        compose.onNodeWithTag("ink-retry-$damagedId").assertIsEnabled()
        compose.onNodeWithText("关闭材料").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("note-material-sheet").fetchSemanticsNodes().isEmpty() }

        edit("其他正文已写入", 0)
        saved()
        val afterEdit = store.readRecoverable(noteId)
        assertEquals("其他正文已写入", afterEdit.blocks[0].string("text"))
        assertEquals("the damaged card's source JSON must remain untouched", corruptedBlock, afterEdit.blocks[2])
        assertArrayEquals("the old same-card image must remain available", oldPreviewBytes, damagedPreview.readBytes())

        val repaired = store.readRecoverable(noteId).withBlocks(
            store.readRecoverable(noteId).blocks.map { if (it.string("id") == damagedId) damagedInk else it },
        )
        File(root, "$noteId/note.json").writeText(repaired.source.toString())
        openMaterial(damagedId)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("ink-recovery-$damagedId").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("ink-retry-$damagedId").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            runCatching { inkOf(model.notes.state.value.documents.getValue(noteId).blocks[2]) }.isSuccess
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("ink-card-$damagedId").fetchSemanticsNodes().isNotEmpty()
        }
        saved()
        val unlocked = store.read(noteId)
        assertEquals("retry must keep the same card identity", damagedId, unlocked.blocks[2].string("id"))
        assertEquals("retry restores the same readable card bytes", damagedInk, unlocked.blocks[2])
        assertTrue(File(root, "$noteId/${NoteFileStore.inkPath(unlocked.blocks[2])}").isFile)
        compose.onNodeWithText("关闭材料").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("note-material-sheet").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun twoDamagedInkCardsKeepTheirSizesOrderAndSameCardRetryInRichBody() {
        create()
        closeSoftKeyboard()
        val first = withInk(
            inkBlock(180f),
            InkData(width = 180f, height = 240f, strokes = listOf(InkStroke(listOf(InkPoint(20f, 30f))))),
        )
        val second = withInk(
            inkBlock(600f),
            InkData(width = 600f, height = 300f, strokes = listOf(InkStroke(listOf(InkPoint(40f, 60f))))),
        )
        val firstMarkdown = markdownBlock("前段")
        val middleMarkdown = markdownBlock("中段")
        val lastMarkdown = markdownBlock("末段")
        compose.runOnUiThread {
            model.notes.update(note().id) {
                it.withBlocks(listOf(firstMarkdown, first, middleMarkdown, second, lastMarkdown))
                    .nextRevision()
            }
        }
        saved()
        val noteId = note().id
        val root = File(compose.activity.noBackupFilesDir, "notes")
        val store = NoteFileStore(root)
        val firstId = first.string("id")
        val secondId = second.string("id")
        val brokenFirst = JsonObject(first + ("ink" to buildJsonObject {
            put("width", 180f)
            put("height", 240f)
            put("strokes", JsonPrimitive("broken"))
        }))
        val brokenSecond = JsonObject(second + ("ink" to buildJsonObject {
            put("width", 600f)
            put("height", 300f)
            put("strokes", JsonPrimitive("broken"))
        }))
        File(root, "$noteId/assets").listFiles().orEmpty().forEach { file -> check(file.delete()) }
        val corrupted = note().withBlocks(
            note().blocks.map {
                when (it.string("id")) {
                    firstId -> brokenFirst
                    secondId -> brokenSecond
                    else -> it
                }
            },
        )
        File(root, "$noteId/note.json").writeText(corrupted.source.toString())
        runBlocking { model.notes.reload() }
        compose.waitUntil(10_000) {
            model.notes.state.value.documents[noteId]?.blocks?.firstOrNull { it.string("id") == secondId }
                ?.get("ink") is JsonObject
        }

        compose.onNodeWithContentDescription("返回记录列表").performClick()
        compose.waitUntil(5_000) { model.selectedId.value == null }
        compose.onNodeWithTag("note-open-$noteId").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { model.selectedId.value == noteId }
        compose.onNodeWithTag("note-document").performScrollToIndex(2)
        compose.waitUntil(15_000) { eval("Boolean(document.querySelector('.tiptap'))") == "true" }
        compose.waitUntil(10_000) {
            eval("document.querySelectorAll('[data-pim-material]').length").toIntOrNull() == 2
        }

        val beforeRepair = richMaterialBoxes()
        assertEquals(
            "the rich body must keep both unavailable cards in their original order; actual=$beforeRepair",
            listOf(firstId, secondId),
            beforeRepair.map { it.id },
        )
        assertEquals(
            "the first placeholder must declare its persisted 180x240 geometry; actual=$beforeRepair",
            180f,
            beforeRepair[0].declaredWidth ?: -1f,
            0.5f,
        )
        assertEquals(
            "the second placeholder must declare its persisted 600x300 geometry; actual=$beforeRepair",
            600f,
            beforeRepair[1].declaredWidth ?: -1f,
            0.5f,
        )
        assertTrue(
            "the two damaged cards must not collapse to one generic placeholder width; actual=$beforeRepair",
            beforeRepair[0].previewWidth < beforeRepair[1].previewWidth,
        )
        assertTrue(
            "the rich document must keep the first placeholder before the second; actual=$beforeRepair",
            beforeRepair[0].top < beforeRepair[1].top,
        )
        assertTrue(
            "the portrait card must stay taller than the landscape card; actual=$beforeRepair",
            beforeRepair[0].previewHeight > beforeRepair[1].previewHeight,
        )
        assertTrue(
            "the first placeholder must keep a 180:240 aspect ratio; actual=$beforeRepair",
            kotlin.math.abs(beforeRepair[0].previewWidth / beforeRepair[0].previewHeight - 0.75f) < 0.02f,
        )
        assertTrue(
            "the second placeholder must keep a 600:300 aspect ratio; actual=$beforeRepair",
            kotlin.math.abs(beforeRepair[1].previewWidth / beforeRepair[1].previewHeight - 2f) < 0.02f,
        )
        assertFalse("an unavailable card must not show a stale preview", beforeRepair.any { it.hasPreview })

        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithTag("note-source-toggle").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("note-source-document").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("ink-placeholder-$firstId").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag("ink-placeholder-$secondId").fetchSemanticsNodes().isNotEmpty()
        }
        val sourceFirst = compose.onNodeWithTag("ink-placeholder-$firstId").getUnclippedBoundsInRoot()
        val sourceSecond = compose.onNodeWithTag("ink-placeholder-$secondId").getUnclippedBoundsInRoot()
        assertEquals(
            "source mode must reuse the 180x240 placeholder size; actual=$sourceFirst",
            180f, (sourceFirst.right - sourceFirst.left).value, 1f,
        )
        assertEquals(
            "source mode must reuse the 240 dp placeholder height; actual=$sourceFirst",
            240f, (sourceFirst.bottom - sourceFirst.top).value, 1f,
        )
        assertTrue(
            "source mode must keep the portrait card taller than the landscape card; first=$sourceFirst second=$sourceSecond",
            (sourceFirst.bottom - sourceFirst.top) > (sourceSecond.bottom - sourceSecond.top),
        )
        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithTag("note-source-toggle").performClick()
        compose.waitUntil(15_000) { eval("Boolean(document.querySelector('.tiptap'))") == "true" }

        val repaired = corrupted.withBlocks(
            corrupted.blocks.map { if (it.string("id") == firstId) first else it },
        )
        File(root, "$noteId/note.json").writeText(repaired.source.toString())
        openMaterial(firstId)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("ink-recovery-$firstId").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("ink-placeholder-$firstId").fetchSemanticsNodes().isNotEmpty()
        }
        val sheetPlaceholder = compose.onNodeWithTag("ink-placeholder-$firstId").getUnclippedBoundsInRoot()
        assertEquals(
            "the material panel must reuse the same 180x240 placeholder size; actual=$sheetPlaceholder",
            180f, (sheetPlaceholder.right - sheetPlaceholder.left).value, 1f,
        )
        assertEquals(
            "the material panel must keep the 240 dp card height; actual=$sheetPlaceholder",
            240f, (sheetPlaceholder.bottom - sheetPlaceholder.top).value, 1f,
        )
        compose.onNodeWithTag("ink-retry-$firstId").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("ink-card-$firstId").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("关闭材料").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("note-material-sheet").fetchSemanticsNodes().isEmpty() }
        saved()
        compose.waitUntil(10_000) {
            val boxes = richMaterialBoxes()
            boxes.size == 2 && boxes[0].hasPreview && !boxes[1].hasPreview
        }
        val afterRepair = richMaterialBoxes()
        assertEquals("retry must unlock only the repaired card in place", listOf(firstId, secondId), afterRepair.map { it.id })
        assertTrue("the repaired card must show its regenerated preview; actual=$afterRepair", afterRepair[0].hasPreview)
        assertFalse("the other unavailable card must keep its placeholder; actual=$afterRepair", afterRepair[1].hasPreview)

        val persisted = store.readRecoverable(noteId)
        assertEquals(
            "retry must preserve the body order; actual=" + persisted.blocks.joinToString { "${it.string("kind")}:${it.string("id")}" },
            listOf(firstMarkdown.string("id"), firstId, middleMarkdown.string("id"), secondId, lastMarkdown.string("id")),
            persisted.blocks.map { it.string("id") },
        )
        assertEquals("retry must persist the same repaired card bytes", first, persisted.blocks[1])
        assertEquals("retry must leave the other damaged card untouched", brokenSecond, persisted.blocks[3])
        assertTrue(
            "retry must regenerate a readable preview for the same card id",
            File(root, "$noteId/${NoteFileStore.inkPath(persisted.blocks[1])}").isFile,
        )
    }

    @Test fun retryInterleavedWithUncommittedRichBodyKeepsBothAcrossBackAndReopen() {
        create()
        closeSoftKeyboard()
        val first = markdownBlock("前段")
        val target = withInk(
            inkBlock(320f),
            InkData(width = 320f, height = 240f, strokes = listOf(InkStroke(listOf(InkPoint(30f, 40f))))),
        )
        val middle = markdownBlock("中段")
        val other = withInk(
            inkBlock(200f),
            InkData(width = 200f, height = 160f, strokes = listOf(InkStroke(listOf(InkPoint(10f, 20f))))),
        )
        val tail = markdownBlock("末段")
        compose.runOnUiThread {
            model.notes.update(note().id) {
                it.withBlocks(listOf(first, target, middle, other, tail)).nextRevision()
            }
        }
        saved()
        val noteId = note().id
        val root = File(compose.activity.noBackupFilesDir, "notes")
        val store = NoteFileStore(root)
        val targetId = target.string("id")
        val otherId = other.string("id")
        val brokenTarget = JsonObject(target + ("ink" to buildJsonObject {
            put("width", 320f)
            put("height", 240f)
            put("strokes", JsonPrimitive("broken"))
        }))
        val corrupted = note().withBlocks(note().blocks.map {
            if (it.string("id") == targetId) brokenTarget else it
        })
        File(root, "$noteId/note.json").writeText(corrupted.source.toString())
        runBlocking { model.notes.reload() }
        compose.waitUntil(10_000) {
            model.notes.state.value.documents[noteId]?.blocks?.firstOrNull { it.string("id") == targetId }
                ?.get("ink") is JsonObject
        }
        val targetPreview = File(root, "$noteId/${NoteFileStore.inkPath(target)}")
        val otherPreview = File(root, "$noteId/${NoteFileStore.inkPath(other)}")
        val targetBytes = targetPreview.readBytes()
        val otherBytes = otherPreview.readBytes()
        val repairedSource = corrupted.withBlocks(corrupted.blocks.map {
            if (it.string("id") == targetId) target else it
        })
        File(root, "$noteId/note.json").writeText(repairedSource.source.toString())

        compose.onNodeWithTag("note-document").performScrollToIndex(2)
        compose.waitUntil(15_000) { eval("Boolean(document.querySelector('.tiptap'))") == "true" }
        openMaterial(targetId)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("ink-recovery-$targetId").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("ink-retry-$targetId").assertIsEnabled()

        val latestRead = CountDownLatch(1)
        val resume = CountDownLatch(1)
        model.notes.afterInkRetryLatestRead = {
            if (latestRead.count > 0) {
                latestRead.countDown()
                check(resume.await(20, TimeUnit.SECONDS)) { "Timed out waiting to resume the B01 retry" }
            }
        }
        try {
            compose.onNodeWithTag("ink-retry-$targetId").performScrollTo().performClick()
            assertTrue(
                "retry must reach the post-latest-read window before the body edit; actual=" +
                    "message=${model.message.value} busy=${model.busy.value}",
                latestRead.await(20, TimeUnit.SECONDS),
            )
            val revisionBeforeEdit = note().revision
            compose.onNodeWithText("关闭材料").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("note-material-sheet").fetchSemanticsNodes().isEmpty()
            }
            compose.waitUntil(15_000) { eval("Boolean(document.querySelector('.tiptap'))") == "true" }
            eval("""
                const region=document.querySelectorAll('.pim-region')[0];
                const target=region.querySelector('p') || region;
                const range=document.createRange(); range.selectNodeContents(target); range.collapse(false);
                const selection=window.getSelection(); selection.removeAllRanges(); selection.addRange(range);
                document.querySelector('.tiptap').focus();
                document.execCommand('insertText', false, '（读取后输入）'); true
            """.trimIndent())
            compose.waitUntil(10_000) { note().blocks[0].string("text").contains("读取后输入") }
            val edited = note()
            assertTrue(
                "the rich edit must publish a newer revision than the retry snapshot; " +
                    "before=$revisionBeforeEdit after=${edited.revision}",
                edited.revision > revisionBeforeEdit,
            )
            assertEquals(
                "the rich edit must remain unsaved while the retry is paused; " +
                    "revision=${edited.revision} saved=${model.notes.state.value.savedRevisions[noteId]}",
                edited.revision,
                note().revision,
            )
            assertNotEquals(
                "the rich edit must not already be checkpointed before the retry resumes",
                edited.revision,
                model.notes.state.value.savedRevisions[noteId],
            )

            val newerRevision = note().revision
            assertTrue("the newer body must not lose its revision before resume", newerRevision >= edited.revision)
            resume.countDown()
            awaitOrFail("retry must merge the same-card repair into the newer rich body", 20_000) {
                val current = note()
                runCatching { inkOf(current.blocks[1]) }.isSuccess && current.revision > newerRevision
            }
            val merged = note()
            assertEquals("the same note id must remain selected", noteId, merged.id)
            assertEquals(
                "the rich body must keep the post-read input; actual=" + merged.blocks[0].string("text"),
                "前段（读取后输入）",
                merged.blocks[0].string("text"),
            )
            assertEquals("the repaired card must keep its block id", targetId, merged.blocks[1].string("id"))
            assertEquals("the repaired card must use the disk source", target, merged.blocks[1])
            assertEquals("the middle Markdown must keep its identity", middle.string("id"), merged.blocks[2].string("id"))
            assertEquals("the unrelated card must keep identity and bytes", other, merged.blocks[3])
            assertEquals("the tail must keep its identity", tail.string("id"), merged.blocks[4].string("id"))
            assertEquals("the merge must publish one revision over the rich edit", newerRevision + 1, merged.revision)

            saved()
            val persisted = store.read(noteId)
            assertEquals("persisted body", "前段（读取后输入）", persisted.blocks[0].string("text"))
            assertEquals("persisted repaired card", target, persisted.blocks[1])
            assertEquals("persisted unrelated card", other, persisted.blocks[3])
            assertArrayEquals("the repaired card preview bytes must stay readable", targetBytes, targetPreview.readBytes())
            assertArrayEquals("the unrelated preview must stay byte-identical", otherBytes, otherPreview.readBytes())

            compose.onNodeWithContentDescription("返回记录列表").performClick()
            compose.waitUntil(5_000) { model.selectedId.value == null }
            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
            compose.onNodeWithTag("note-open-$noteId").performScrollTo().performClick()
            compose.waitUntil(5_000) { model.selectedId.value == noteId }
            assertEquals("reopening the same note must read back the merged document", persisted, note())
            assertEquals("reopening must keep the same repaired card", targetId, note().blocks[1].string("id"))
            assertTrue(
                "reopening must keep the repaired card preview",
                File(root, "$noteId/${NoteFileStore.inkPath(target)}").isFile,
            )
            assertEquals("reopening must keep the unrelated card", otherId, note().blocks[3].string("id"))
        } finally {
            model.notes.afterInkRetryLatestRead = null
            resume.countDown()
        }
    }

    @RequiresDevice
    @Test fun realRecordingRemainsOwnedByOriginalNoteDuringEditingNavigationAndRecreation() {
        create(); saved()
        val firstId = note().id
        compose.onNodeWithTag("note-title").performTextReplacement("原录音笔记")
        closeSoftKeyboard(); saved()
        compose.onNodeWithTag("note-start-recording").performClick()
        compose.waitUntil(10_000) { model.recordings.state.value.active && (model.recordings.state.value.session?.samples ?: 0) > 0 }
        val sessionId = model.recordings.state.value.session!!.id
        assertEquals(firstId, model.recordings.state.value.session!!.noteId)
        edit("# Edited during capture", 5)
        saved()
        val samples = model.recordings.state.value.session!!.samples
        compose.activityRule.scenario.recreate()
        compose.waitUntil(5000) { model.selectedId.value == firstId }
        SystemClock.sleep(300)
        assertTrue(model.recordings.state.value.session!!.samples > samples)
        compose.onNodeWithContentDescription("返回记录列表").performClick()
        create(); saved()
        val otherId = note().id
        assertNotEquals(firstId, otherId)
        assertEquals(firstId, model.recordings.state.value.session!!.noteId)
        compose.onNodeWithTag("note-start-recording").assertIsEnabled().assertTextContains("原录音笔记", substring = true)
        compose.onNodeWithTag("note-start-recording").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("recording-conflict-open").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("《原录音笔记》仍在录音", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("recording-conflict-continue").performClick()
        assertEquals(sessionId, model.recordings.state.value.session!!.id)
        assertFalse(model.recordings.state.value.preparing)
        compose.onNodeWithTag("note-start-recording").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("recording-conflict-open").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("recording-conflict-open").performClick()
        compose.waitUntil(5_000) { model.selectedId.value == firstId }
        val manager = compose.activity.getSystemService(android.app.NotificationManager::class.java)
        val notification = manager.activeNotifications.single { it.id == RecordingNotifications.ID }.notification
        notification.contentIntent.send()
        compose.waitUntil(5000) { model.selectedId.value == firstId }
        finishNote()
        compose.waitUntil(10_000) { !model.recordings.state.value.active && !model.busy.value }
        saved()
        assertEquals(RecordingPhase.Completed, model.recordings.state.value.session!!.phase)
        assertEquals(firstId, model.recordings.state.value.session!!.noteId)
        assertTrue(note().source.containsKey("endedAtMillis"))
        assertTrue(model.notes.state.value.documents.containsKey(otherId))
    }

    @RequiresDevice
    @Test fun emulatedSystemCameraCaptureAndCancellationCoexistWithRealRecording() {
        create(); closeSoftKeyboard(); saved()
        val id = note().id
        compose.onNodeWithTag("note-start-recording").performClick()
        compose.waitUntil(10_000) { model.recordings.state.value.active && (model.recordings.state.value.session?.samples ?: 0) > 0 }
        val before = model.recordings.state.value.session!!.samples
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val oldFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        try {
            compose.onNodeWithTag("note-insert-menu").performClick()
            compose.onNodeWithText("拍照").performClick()
            cameraNode("shutter_button").performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            cameraNode("done_button").performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            compose.waitUntil(20_000) { !model.busy.value && note().blocks.any { it.string("kind") == "photo" } }
            val photo = note().blocks.single { it.string("kind") == "photo" }
            val file = model.notes.photoFile(id, photo.string("assetId"))
            assertTrue(file.length() > 0)
            assertNotNull(NoteFileStore.photoPreview(file))
            assertTrue(model.recordings.state.value.active)
            assertEquals(id, model.recordings.state.value.session!!.noteId)
            assertTrue(model.recordings.state.value.session!!.samples > before)
            saved()
            val count = note().blocks.size
            compose.onNodeWithTag("note-insert-menu").performClick()
            compose.onNodeWithText("拍照").performClick()
            cameraNode("shutter_button")
            assertTrue(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            compose.waitUntil(10_000) { model.message.value?.contains("拍照已取消") == true }
            assertEquals(count, note().blocks.size)
            finishNote()
            compose.waitUntil(10_000) { !model.recordings.state.value.active && !model.busy.value }
            saved()
            assertEquals(RecordingPhase.Completed, model.recordings.state.value.session!!.phase)
        } finally { automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags } }
    }

    private fun cameraNode(id: String): android.view.accessibility.AccessibilityNodeInfo {
        val end = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < end) {
            val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
            val node = root?.findAccessibilityNodeInfosByViewId("com.android.camera2:id/$id")?.firstOrNull { it.isEnabled && it.isVisibleToUser }
            if (node != null) return node
            SystemClock.sleep(100)
        }
        error("Dedicated emulator camera control not found: $id")
    }

    private data class RichMaterialBox(
        val id: String,
        val previewWidth: Float,
        val previewHeight: Float,
        val top: Float,
        val hasPreview: Boolean,
        val declaredWidth: Float?,
    )

    private fun richMaterialBoxes(): List<RichMaterialBox> =
        evalText("""
            [...document.querySelectorAll('[data-pim-material]')].map(card => {
              const rect=card.querySelector('.pim-material-preview').getBoundingClientRect();
              return [
                card.getAttribute('data-pim-material'),
                rect.width,
                rect.height,
                rect.top,
                card.classList.contains('has-preview') ? '1' : '0',
                card.getAttribute('data-pim-material-width') ?? ''
              ].join('|')
            }).join(';')
        """.trimIndent()).split(';').filter { it.isNotEmpty() }.map { row ->
            val fields = row.split('|')
            RichMaterialBox(
                id = fields[0],
                previewWidth = fields[1].toFloat(),
                previewHeight = fields[2].toFloat(),
                top = fields[3].toFloat(),
                hasPreview = fields[4] == "1",
                declaredWidth = fields[5].toFloatOrNull(),
            )
        }

    private fun awaitPreview(description: String) {
        try {
            compose.waitUntil(5000) { compose.onAllNodes(hasTestTag("note-preview") and hasContentDescription(description) and isEnabled()).fetchSemanticsNodes().size == 1 }
        } catch (failure: Throwable) {
            println("Preview transition failed: busy=${model.busy.value}, message=${model.message.value}, finishing=${compose.activity.isFinishing}")
            println(compose.onRoot(useUnmergedTree = true).printToString().take(24_000))
            val folder = File(compose.activity.getExternalFilesDir(null), "native-note-upload-qa").apply { mkdirs() }
            InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { bitmap ->
                File(folder, "document-preview-failure.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            throw failure
        }
    }

    private fun create() {
        compose.waitUntil(10_000) { model.notes.state.value.loaded }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5000) { model.selectedId.value != null }
        compose.onNodeWithTag("note-title").performTextReplacement("Isolated synthetic lesson")
    }

    private fun edit(text: String, offset: Int) {
        compose.onNodeWithTag("note-document").performScrollToIndex(2)
        compose.waitUntil(15_000) { webOrNull() != null }
        compose.waitUntil(15_000) { eval("Boolean(document.querySelector('.tiptap'))") == "true" }
        val block = note().blocks.first { it.string("kind") == "markdown" }
        compose.runOnUiThread {
            model.notes.update(note().id) { doc ->
                doc.replaceBlock(block.string("id")) { JsonObject(it + ("text" to JsonPrimitive(text))) }
            }
        }
        compose.waitUntil(10_000) { note().blocks.first { it.string("kind") == "markdown" }.string("text") == text }
        compose.waitUntil(10_000) { eval("Boolean(document.querySelector('.tiptap'))") == "true" }
        eval("""
            const region=document.querySelector('.pim-region');
            const walker=document.createTreeWalker(region, NodeFilter.SHOW_TEXT);
            let remaining=$offset, node;
            while(node=walker.nextNode()) {
              if(remaining<=node.textContent.length) {
                const range=document.createRange(); range.setStart(node, remaining); range.collapse(true);
                const selection=window.getSelection(); selection.removeAllRanges(); selection.addRange(range); break;
              }
              remaining-=node.textContent.length;
            }
            document.querySelector('.tiptap').focus(); true
        """.trimIndent())
        compose.waitForIdle(); closeSoftKeyboard(); compose.waitForIdle()
    }
    private fun openMaterial(id: String) {
        compose.waitUntil(10_000) { eval("Boolean(document.querySelector('[data-pim-material=\"$id\"]'))") == "true" }
        eval("document.querySelector('[data-pim-material=\"$id\"]').dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true}));true")
        compose.waitForIdle()
    }
    private fun awaitOrFail(what: String, timeoutMillis: Long, condition: () -> Boolean) {
        try {
            compose.waitUntil(timeoutMillis, condition)
        } catch (failure: Throwable) {
            val actual = runCatching {
                val document = note()
                "blocks=" + document.blocks.joinToString { "${it.string("kind")}:${it.string("id")}" } +
                    " | texts=" + document.blocks.filter { it.string("kind") == "markdown" }
                        .joinToString(" || ") { it.string("text") } +
                    " | revision=${document.revision} saved=${model.notes.state.value.savedRevisions[document.id]}" +
                    " | message=${model.message.value} | busy=${model.busy.value} | selected=${model.selectedId.value}" +
                    " | richEditor=${webOrNull() != null}"
            }.getOrElse { "state unavailable: $it" }
            throw AssertionError("$what; actual $actual", failure)
        }
    }
    private fun webOrNull(): OfflineMarkdownView? {
        var result: OfflineMarkdownView? = null
        compose.runOnUiThread {
            result = descendants(compose.activity.window.decorView).filterIsInstance<OfflineMarkdownView>().firstOrNull()
        }
        return result
    }
    private fun eval(script: String): String {
        var result = ""
        val done = CountDownLatch(1)
        compose.runOnUiThread {
            val editor = webOrNull()
            if (editor == null) done.countDown() else editor.evaluateJavascript(script) { result = it; done.countDown() }
        }
        check(done.await(10, TimeUnit.SECONDS)) { "Editor WebView did not respond" }
        return result
    }
    private fun evalText(script: String): String = NoteJson.parseToJsonElement(eval(script)).jsonPrimitive.content
    private fun finishNote() {
        compose.onNodeWithTag("note-finish").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("note-confirm-finish").performClick()
        compose.waitUntil(15_000) { model.completion.value != null && !model.busy.value }
        compose.onNodeWithTag("note-continue-editing").performClick()
    }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
