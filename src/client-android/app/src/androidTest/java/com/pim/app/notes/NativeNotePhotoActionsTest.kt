package com.pim.app.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso.closeSoftKeyboard
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class NativeNotePhotoActionsTest {
    @get:Rule val compose = createAndroidComposeRule<NativeNotesActivity>()
    private val model get() = compose.activity.model
    private fun note(): NoteDocument = model.notes.state.value.documents.getValue(model.selectedId.value!!)
    private fun saved() = compose.waitUntil(15_000) { model.notes.state.value.savedRevisions[note().id] == note().revision }

    @Test fun syntheticImageKeepsInsertionAnchorOriginalBytesBlockIdentityAndReopens() {
        create()
        edit("beforeafter", 6)
        val bytes = syntheticPhoto()
        val sourceId = note().blocks.single().string("id")
        compose.runOnUiThread {
            model.prepareMaterial(note().id, NoteInsertion(sourceId, 6))
            model.importPhoto({ ByteArrayInputStream(bytes) })
        }
        compose.waitUntil(10_000) { !model.busy.value && note().blocks.size == 3 }
        assertEquals("before", note().blocks[0].string("text"))
        assertEquals("after", note().blocks[2].string("text"))
        val photo = note().blocks[1]
        assertTrue(validNoteId(photo.string("id")))
        assertTrue(validNoteId(photo.string("assetId")))
        assertNotEquals(photo.string("id"), photo.string("assetId"))
        assertEquals(materialDigest(bytes.inputStream()), photo.string("sha256"))
        val file = model.notes.photoFile(note().id, photo.string("assetId"))
        assertArrayEquals(bytes, file.readBytes())

        compose.onNodeWithTag("note-insert-menu").performClick()
        compose.onNodeWithText("拍照").assertIsDisplayed()
        compose.onNodeWithText("从相册选择").assertIsDisplayed()
        compose.onNodeWithTag("note-insert-photo").assertIsDisplayed()
        compose.onNodeWithTag("note-title").performClick()

        saved()
        val snapshot = note()
        compose.activityRule.scenario.recreate()
        compose.waitUntil(10_000) {
            model.notes.state.value.loaded && model.selectedId.value == snapshot.id
        }
        assertEquals(snapshot, note())
        assertEquals(photo.string("id"), note().blocks[1].string("id"))
        assertArrayEquals(bytes, model.notes.photoFile(note().id, photo.string("assetId")).readBytes())

        val count = note().blocks.size
        compose.runOnUiThread {
            model.prepareMaterial(note().id, NoteInsertion(note().blocks.first().string("id"), 0))
            model.cancelMaterial()
            model.importPhoto({ ByteArrayInputStream(bytes) })
        }
        compose.waitForIdle()
        assertEquals(count, note().blocks.size)
    }

    @Test fun longPressViewEditDeleteUndoKeepsOriginalAndPersistsDerivedRecipe() {
        create()
        val originalBytes = syntheticPhoto()
        val photo = importPhoto(originalBytes)
        val photoId = photo.string("id")
        val assetId = photo.string("assetId")
        val originalFile = model.notes.photoFile(note().id, assetId)
        val originalIndex = note().blocks.indexOfFirst { it.string("id") == photoId }
        saved()

        openPhotoMenu(photoId)
        val photoTopBeforeViewer = compose.onNodeWithTag("note-photo-$photoId")
            .fetchSemanticsNode().boundsInRoot.top
        compose.onNodeWithTag("photo-view-$photoId").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("photo-viewer").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("photo-viewer-close").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("photo-viewer").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(originalIndex, note().blocks.indexOfFirst { it.string("id") == photoId })
        assertEquals(
            photoTopBeforeViewer,
            compose.onNodeWithTag("note-photo-$photoId").fetchSemanticsNode().boundsInRoot.top,
            1f,
        )

        openPhotoMenu(photoId)
        compose.onNodeWithTag("photo-edit-$photoId").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().size == 1
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("photo-editor-image").fetchSemanticsNodes().size == 1
        }
        compose.waitForIdle()
        val bounds = compose.onNodeWithTag("photo-editor-canvas").fetchSemanticsNode().boundsInRoot
        val imageScale = minOf(bounds.width / 100f, bounds.height / 80f)
        val imageWidth = 100f * imageScale
        val imageHeight = 80f * imageScale
        val imageLeft = (bounds.width - imageWidth) / 2f
        val imageTop = (bounds.height - imageHeight) / 2f
        val canvasDescription = "canvas=${bounds.width}x${bounds.height}, image=${imageWidth}x$imageHeight"
        val density = compose.activity.resources.displayMetrics.density
        compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
            down(Offset(imageLeft + imageWidth - 4f, imageTop + imageHeight - 4f))
            // detectDragGestures reports the position after touch slop is crossed. Cross it with one
            // 10dp horizontal move so that position stays inside the 22dp corner handle.
            moveBy(Offset(-10f * density, 0f), 30)
            moveBy(Offset(-imageWidth * 0.3f, -imageHeight * 0.3f), 120)
            up()
        }
        compose.waitForIdle()
        compose.onNodeWithTag("photo-edit-draw").performClick()
        compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
            down(center)
            moveBy(Offset(70f, 50f), 120)
            up()
        }
        compose.onNodeWithTag("photo-edit-save").performClick()
        compose.waitUntil(10_000) {
            !model.busy.value && note().blocks.firstOrNull { it.string("id") == photoId }
                ?.let { PhotoEdit.parse(it) } != null
        }
        val editedBlock = note().blocks.single { it.string("id") == photoId }
        val edit = requireNotNull(PhotoEdit.parse(editedBlock))
        assertNotEquals(canvasDescription, PhotoCrop.Full, edit.crop)
        assertTrue(edit.strokes.isNotEmpty())
        assertArrayEquals(originalBytes, originalFile.readBytes())
        val derived = model.notes.photoDisplayFile(note().id, editedBlock)
        assertNotEquals(originalFile.path, derived.path)
        val derivedBitmap = android.graphics.BitmapFactory.decodeFile(derived.path)
        assertNotNull(derivedBitmap)
        assertTrue(derivedBitmap!!.width < 100)
        derivedBitmap.recycle()

        saved()
        val snapshot = note()
        compose.activityRule.scenario.recreate()
        compose.waitUntil(10_000) {
            model.notes.state.value.loaded && model.selectedId.value == snapshot.id
        }
        assertEquals(snapshot, note())
        assertEquals(edit, PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))

        openPhotoMenu(photoId)
        compose.onNodeWithTag("photo-delete-$photoId").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("photo-delete-confirm").performClick()
        compose.waitUntil(10_000) { note().blocks.none { it.string("id") == photoId } }
        assertTrue(originalFile.isFile)
        compose.onNodeWithTag("note-document")
            .performScrollToNode(hasTestTag("photo-delete-undo-action"))
        compose.onNodeWithTag("photo-delete-undo-action").performClick()
        compose.waitUntil(10_000) { note().blocks.any { it.string("id") == photoId } }
        assertEquals(assetId, note().blocks.single { it.string("id") == photoId }.string("assetId"))
        assertArrayEquals(originalBytes, originalFile.readBytes())
    }

    @Test fun copyAndCutPasteKeepOneMaterialSourceWithIndependentBlockIdentity() {
        create()
        val originalBytes = syntheticPhoto()
        val photo = importPhoto(originalBytes)
        val originalId = photo.string("id")
        val assetId = photo.string("assetId")
        saved()

        openPhotoMenu(originalId)
        compose.onNodeWithTag("photo-copy-$originalId").performClick()
        compose.onNodeWithTag("note-insert-menu").performClick()
        compose.onNodeWithTag("note-insert-photo-paste").performClick()
        compose.waitUntil(10_000) { note().blocks.count { it.string("kind") == "photo" } == 2 }
        val copied = note().blocks.filter { it.string("kind") == "photo" }
        assertEquals(2, copied.map { it.string("id") }.distinct().size)
        assertTrue(copied.all { it.string("assetId") == assetId })
        assertTrue(copied.all { it.string("sha256") == photo.string("sha256") })
        saved()

        openPhotoMenu(originalId)
        compose.onNodeWithTag("photo-cut-$originalId").performClick()
        compose.onNodeWithTag("note-insert-menu").performClick()
        compose.onNodeWithTag("note-insert-photo-paste").performClick()
        compose.waitUntil(10_000) {
            val photos = note().blocks.filter { it.string("kind") == "photo" }
            photos.size == 2 && photos.none { it.string("id") == originalId }
        }
        assertEquals(2, note().blocks.count { it.string("kind") == "photo" })
        assertTrue(note().blocks.filter { it.string("kind") == "photo" }
            .all { it.string("assetId") == assetId && it.string("sha256") == photo.string("sha256") })
        saved()
        val file = model.notes.photoFile(note().id, assetId)
        assertArrayEquals(originalBytes, file.readBytes())
    }

    private fun create() {
        compose.waitUntil(15_000) { model.notes.state.value.loaded && model.materials.state.value.loaded }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { model.selectedId.value != null }
        compose.onNodeWithTag("note-title").performTextReplacement("Synthetic photo actions")
        compose.waitForIdle()
        closeSoftKeyboard()
    }

    private fun edit(text: String, offset: Int) {
        val markdownId = note().blocks.first { it.string("kind") == "markdown" }.string("id")
        val mode = "markdown-mode-$markdownId"
        if (compose.onAllNodes(hasTestTag(mode) and hasText("Markdown 源码")).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag(mode).performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag(mode) and hasText("富文本")).fetchSemanticsNodes().isNotEmpty()
            }
        }
        compose.runOnUiThread {
            val editor = descendants(compose.activity.window.decorView)
                .filterIsInstance<MarkdownEditText>().first()
            editor.requestFocus()
            editor.setText(text)
            editor.setSelection(offset)
        }
        compose.waitForIdle()
        closeSoftKeyboard()
        compose.waitForIdle()
    }

    private fun importPhoto(bytes: ByteArray): kotlinx.serialization.json.JsonObject {
        val markdown = note().blocks.last { it.string("kind") == "markdown" }
        compose.runOnUiThread {
            model.prepareMaterial(note().id, NoteInsertion(markdown.string("id"), markdown.string("text").length))
            model.importPhoto({ ByteArrayInputStream(bytes) })
        }
        compose.waitUntil(10_000) {
            !model.busy.value && note().blocks.any { it.string("kind") == "photo" }
        }
        return note().blocks.first { it.string("kind") == "photo" }
    }

    private fun openPhotoMenu(id: String) {
        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("note-photo-$id"))
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("note-photo-$id").fetchSemanticsNodes().isNotEmpty()
        }
        val photo = compose.onNodeWithTag("note-photo-$id").performScrollTo()
        // Invoke the same long-click semantics action that TalkBack and a finger long press use.
        // Raw touch injection is unreliable on this emulator when a focusable popup opens mid-gesture.
        photo.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        photo.performSemanticsAction(SemanticsActions.OnLongClick)
        try {
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("photo-view-$id").fetchSemanticsNodes().isNotEmpty()
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("照片长按菜单未打开：$id\n" + compose.onRoot().printToString(), failure)
        }
    }

    private fun syntheticPhoto(): ByteArray {
        val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLUE)
        canvas.drawRect(0f, 0f, 50f, 80f, Paint().apply { color = Color.RED })
        return ByteArrayOutputStream().also { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
        }.toByteArray()
    }

    private fun descendants(view: android.view.View): List<android.view.View> =
        listOf(view) + if (view is android.view.ViewGroup) {
            (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        } else emptyList()
}
