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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class NativeNotePhotoActionsTest {
    @get:Rule val compose = createAndroidComposeRule<NativeNotesActivity>()
    private val model get() = compose.activity.model
    private data class CropCorner(val name: String, val sx: Float, val sy: Float, val dx: Float, val dy: Float)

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
        assertEquals(
            "The inserted body block must be checkpointed before the photo callback releases its source",
            note().revision,
            model.notes.state.value.savedRevisions[note().id],
        )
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
        edit("", 0)
        val markdownId = note().blocks.single().string("id")
        val originalBytes = syntheticPhoto()
        val photo = importPhoto(originalBytes)
        val originalId = photo.string("id")
        val assetId = photo.string("assetId")
        saved()

        openPhotoMenu(originalId)
        compose.onNodeWithTag("photo-copy-$originalId").performClick()
        selectText(markdownId, "", 0)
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
        selectText(markdownId, "", 0)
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

    @Test fun photoPasteNeedsFreshBodySelectionAndCutKeepsSourceUntilThen() {
        create()
        edit("abcdef", 0)
        val markdownId = note().blocks.single().string("id")
        val bytes = syntheticPhoto()
        val photo = importPhoto(bytes)
        val photoId = photo.string("id")
        val assetId = photo.string("assetId")
        saved()
        val beforePaste = note().blocks

        selectText(markdownId, "abcdef", 2)
        openPhotoMenu(photoId)
        compose.onNodeWithTag("photo-copy-$photoId").performClick()
        compose.waitForIdle()
        pastePhoto()
        compose.waitForIdle()
        assertEquals("An old caret position must not authorize paste", beforePaste, note().blocks)

        selectText(markdownId, "abcdef", 3)
        pastePhoto()
        compose.waitUntil(10_000) { note().blocks.count { it.string("kind") == "photo" } == 2 }
        val pasted = note().blocks
        assertEquals("abc", pasted[0].string("text"))
        assertEquals("def", pasted[2].string("text"))
        val copied = pasted[1]
        assertEquals("photo", copied.string("kind"))
        assertNotEquals(photoId, copied.string("id"))
        assertEquals(assetId, copied.string("assetId"))
        assertEquals(photo.string("sha256"), copied.string("sha256"))
        assertEquals(photoId, pasted[3].string("id"))
        saved()

        compose.runOnUiThread { assertTrue(model.notes.undo(note().id)) }
        compose.waitUntil(10_000) { note().blocks == beforePaste }
        assertEquals("abcdef", note().blocks.first().string("text"))
        saved()

        openPhotoMenu(photoId)
        compose.onNodeWithTag("photo-cut-$photoId").performClick()
        compose.waitForIdle()
        selectText(markdownId, "abcdef", 2)
        clearTextFocus()
        pastePhoto()
        compose.waitForIdle()
        assertEquals("A blurred caret must not authorize cut paste", beforePaste, note().blocks)
        assertTrue(note().blocks.any { it.string("id") == photoId })

        selectText(markdownId, "abcdef", 1)
        pastePhoto()
        compose.waitUntil(10_000) {
            note().blocks.none { it.string("id") == photoId } &&
                note().blocks.any { it.string("kind") == "photo" }
        }
        val moved = note().blocks
        assertEquals("a", moved[0].string("text"))
        assertEquals("bcdef", moved[2].string("text"))
        assertEquals("photo", moved[1].string("kind"))
        assertNotEquals(photoId, moved[1].string("id"))
        assertEquals(assetId, moved[1].string("assetId"))
        assertEquals(photo.string("sha256"), moved[1].string("sha256"))
        saved()

        compose.runOnUiThread { assertTrue(model.notes.undo(note().id)) }
        compose.waitUntil(10_000) { note().blocks == beforePaste }
        saved()
        assertArrayEquals(bytes, model.notes.photoFile(note().id, assetId).readBytes())
    }

    @Test fun cropHandlesMoveMinimumAndSavedRecipeStayValid() {
        create()
        val originalBytes = syntheticPhoto()
        val photo = importPhoto(originalBytes)
        val photoId = photo.string("id")
        val assetId = photo.string("assetId")
        saved()

        val corners = listOf(
            CropCorner("top-left", 0f, 0f, 1.2f, 1.2f),
            CropCorner("top-right", 1f, 0f, -1.2f, 1.2f),
            CropCorner("bottom-left", 0f, 1f, 1.2f, -1.2f),
            CropCorner("bottom-right", 1f, 1f, -1.2f, -1.2f),
        )
        corners.forEach { corner ->
            openPhotoEditor(photoId)
            compose.onNodeWithTag("photo-edit-reset").performClick()
            dragCorner(corner.sx, corner.sy, corner.dx, corner.dy)
            savePhotoEditor(photoId)
            val edit = requireNotNull(PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))
            assertTrue("${corner.name} width ${edit.crop.width}", edit.crop.width >= PhotoCrop.MIN_SIZE)
            assertTrue("${corner.name} height ${edit.crop.height}", edit.crop.height >= PhotoCrop.MIN_SIZE)
            when (corner.name) {
                "top-left" -> {
                    assertTrue(edit.crop.left > 0.9f)
                    assertTrue(edit.crop.top > 0.9f)
                }
                "top-right" -> {
                    assertTrue(edit.crop.right < 0.1f)
                    assertTrue(edit.crop.top > 0.9f)
                }
                "bottom-left" -> {
                    assertTrue(edit.crop.left > 0.9f)
                    assertTrue(edit.crop.bottom < 0.1f)
                }
                "bottom-right" -> {
                    assertTrue(edit.crop.right < 0.1f)
                    assertTrue(edit.crop.bottom < 0.1f)
                }
            }
        }

        openPhotoEditor(photoId)
        compose.onNodeWithTag("photo-edit-reset").performClick()
        dragCorner(0f, 0f, 0.2f, 0.2f)
        dragCenter(-0.1f, -0.1f)
        savePhotoEditor(photoId)
        val moved = requireNotNull(PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))
        assertEquals(0.1f, moved.crop.left, 0.02f)
        assertEquals(0.1f, moved.crop.top, 0.02f)
        assertEquals(0.8f, moved.crop.width, 0.03f)
        assertEquals(0.8f, moved.crop.height, 0.03f)
        assertArrayEquals(originalBytes, model.notes.photoFile(note().id, assetId).readBytes())
        val derived = model.notes.photoDisplayFile(note().id, note().blocks.single { it.string("id") == photoId })
        assertTrue(derived.isFile)
        assertFalse(derived.readBytes().contentEquals(originalBytes))
    }

    @Test fun failedPhotoEditSaveKeepsDraftAndOriginalUntilRetry() {
        create()
        val originalBytes = syntheticPhoto()
        val photo = importPhoto(originalBytes)
        val photoId = photo.string("id")
        val assetId = photo.string("assetId")
        val originalFile = model.notes.photoFile(note().id, assetId)
        saved()

        openPhotoEditor(photoId)
        dragCorner(0f, 0f, 0.2f, 0.2f)
        compose.onNodeWithTag("photo-edit-draw").performClick()
        compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
            down(center)
            moveBy(Offset(60f, 40f), 120)
            up()
        }
        compose.waitForIdle()

        compose.runOnUiThread { assertTrue(originalFile.delete()) }
        compose.onNodeWithTag("photo-edit-save").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("photo-edit-error").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("photo-editor").assertIsDisplayed()
        assertNull(PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))
        assertFalse(originalFile.isFile)

        compose.runOnUiThread { originalFile.writeBytes(originalBytes) }
        compose.onNodeWithTag("photo-edit-save").performClick()
        compose.waitUntil(20_000) {
            !model.busy.value &&
                compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isEmpty()
        }
        val edit = requireNotNull(PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))
        assertNotEquals(PhotoCrop.Full, edit.crop)
        assertTrue(edit.strokes.isNotEmpty())
        assertArrayEquals(originalBytes, originalFile.readBytes())
        val derived = model.notes.photoDisplayFile(note().id, note().blocks.single { it.string("id") == photoId })
        assertTrue(derived.isFile)
        assertFalse(derived.readBytes().contentEquals(originalBytes))
    }

    @Test fun noteManifestWriteFailureKeepsPhotoDraftAndRetriesToDurableReopen() =
        photoManifestFailureScenario(includeEarlyFailure = true)

    @Test fun noteManifestFinalReplaceFailureKeepsPhotoDraftAndRetriesToDurableReopen() =
        photoManifestFailureScenario(includeEarlyFailure = false)

    @Test fun api26BackupCleanupFailureKeepsPhotoDraftAndRetriesToDurableReopen() =
        photoManifestBackupCleanupScenario()

    @Test fun recoveredEmptyBackupSurvivesNewFileCreationFailureAndRetriesToEditedReopen() =
        recoveredBackupSaveFailureScenario(baseBytes = ByteArray(0), failAtNewFileCreation = true)

    @Test fun recoveredTruncatedBackupSurvivesNewFileCreationFailureAndRetriesToEditedReopen() =
        recoveredBackupSaveFailureScenario(baseBytes = "{".toByteArray(), failAtNewFileCreation = true)

    @Test fun recoveredEmptyBackupSurvivesFinalReplaceFailureAndRetriesToEditedReopen() =
        recoveredBackupSaveFailureScenario(baseBytes = ByteArray(0), failAtNewFileCreation = false)

    @Test fun recoveredTruncatedBackupSurvivesFinalReplaceFailureAndRetriesToEditedReopen() =
        recoveredBackupSaveFailureScenario(baseBytes = "{".toByteArray(), failAtNewFileCreation = false)

    private fun photoManifestBackupCleanupScenario() {
        var stage = "setup"
        var noteId = ""
        var photoId = ""
        var assetId = ""
        var markdownId = ""
        var uncommittedBody = ""
        var originalSha = ""
        var beforeNoteSha = ""
        var failedNoteSha = ""
        var finalNoteSha = ""
        var backupPath = ""
        val backupArmed = AtomicBoolean(false)
        val backupInvocations = AtomicInteger(0)
        val backupFaultEnabled = AtomicBoolean(false)
        var editorOpenAtFailure = false
        var savedRevisionBeforeFailure = -1L
        var derivedPath = ""
        val evidenceDir = File(compose.activity.filesDir, "native-note-photo-forensics").apply { mkdirs() }
        val evidence = File(evidenceDir, "photo-edit-backup-cleanup-failure.txt")
        try {
            create()
            noteId = note().id
            val originalBytes = syntheticPhoto()
            val photo = importPhoto(originalBytes)
            photoId = photo.string("id")
            assetId = photo.string("assetId")
            markdownId = note().blocks.first { it.string("kind") == "markdown" }.string("id")
            uncommittedBody = "未提交正文 ${noteId.take(8)}"
            val originalFile = model.notes.photoFile(noteId, assetId)
            originalSha = materialDigest(originalFile.inputStream())
            val folder = File(compose.activity.noBackupFilesDir, "notes/$noteId")
            val noteJson = File(folder, "note.json")
            val backup = File(folder, "note.json.bak")
            backupPath = backup.path
            saved()
            savedRevisionBeforeFailure = note().revision
            val noteBytesBeforeFailure = noteJson.readBytes()
            beforeNoteSha = materialDigest(noteBytesBeforeFailure.inputStream())

            stage = "edit-photo"
            openPhotoEditor(photoId)
            dragCorner(0f, 0f, 0.2f, 0.2f)
            compose.onNodeWithTag("photo-edit-draw").performClick()
            compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
                down(center)
                moveBy(Offset(60f, 40f), 120)
                up()
            }
            compose.waitForIdle()

            fun armBackupFault() {
                backupFaultEnabled.set(true)
                model.notes.setNoteManifestAfterFinishHookForTest {
                    if (!backupFaultEnabled.get()) return@setNoteManifestAfterFinishHookForTest
                    backupInvocations.incrementAndGet()
                    backup.writeBytes(noteBytesBeforeFailure)
                    backupArmed.set(backup.isFile && backup.length() == noteBytesBeforeFailure.size.toLong())
                    check(backupArmed.get()) { "Could not leave note.json.bak at ${backup.path}" }
                    // Keep every queued checkpoint in the same real terminal state until the
                    // editor has observed the failure, then let the explicit retry proceed.
                    if (backupFaultEnabled.get()) armBackupFault()
                }
            }

            stage = "arm-backup-and-body"
            model.notes.setNoteManifestWriteHookForTest {
                model.notes.update(noteId) { current ->
                    current.replaceBlock(markdownId) { block ->
                        kotlinx.serialization.json.JsonObject(
                            block + ("text" to kotlinx.serialization.json.JsonPrimitive(uncommittedBody)),
                        )
                    }
                }
            }
            armBackupFault()
            compose.onNodeWithTag("photo-edit-save").performClick()

            stage = "await-backup-cleanup-failure"
            try {
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("photo-edit-error").fetchSemanticsNodes().isNotEmpty() &&
                        model.notes.state.value.errors.contains(noteId)
                }
            } catch (failure: ComposeTimeoutException) {
                throw AssertionError(
                    "A surviving note.json.bak was reported as a successful save: " +
                        "editorOpen=${compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isNotEmpty()}, " +
                        "saved=${model.notes.state.value.savedRevisions[noteId] == note().revision}, " +
                        "errors=${model.notes.state.value.errors.contains(noteId)}, " +
                        "backupArmed=${backupArmed.get()}, invocations=${backupInvocations.get()}, " +
                        "backupExists=${backup.isFile}, " +
                        "diskRevision=${runCatching { NoteFileStore(File(compose.activity.noBackupFilesDir, "notes")).read(noteId).revision }.getOrNull()}, " +
                        "memoryRevision=${runCatching { note().revision }.getOrNull()}",
                    failure,
                )
            }
            editorOpenAtFailure = compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isNotEmpty()
            compose.onNodeWithTag("photo-editor").assertIsDisplayed()
            compose.onNodeWithTag("photo-edit-error").assertTextContains("未保存", substring = true)
            assertTrue(model.notes.state.value.errors.contains(noteId))
            assertTrue(model.notes.state.value.saveProblems[noteId].orEmpty().isNotBlank())
            compose.waitUntil(5_000) { backup.isFile }
            assertTrue("The AOSP API 26-29 terminal state must leave note.json.bak", backup.isFile)
            assertArrayEquals(
                "The surviving backup must still hold the previous revision A",
                noteBytesBeforeFailure,
                backup.readBytes(),
            )
            assertEquals(
                "A surviving backup must not advance the saved revision",
                savedRevisionBeforeFailure,
                model.notes.state.value.savedRevisions[noteId],
            )
            assertNotEquals(savedRevisionBeforeFailure, note().revision)
            compose.waitUntil(10_000) {
                runCatching {
                    NoteFileStore(File(compose.activity.noBackupFilesDir, "notes")).read(noteId).blocks ==
                        note().blocks
                }.getOrDefault(false)
            }
            val failedDisk = NoteFileStore(File(compose.activity.noBackupFilesDir, "notes")).read(noteId)
            assertEquals(
                "The confirmed base file B must win over the stale A backup on read",
                note().blocks,
                failedDisk.blocks,
            )
            assertEquals(
                uncommittedBody,
                failedDisk.blocks.single { it.string("id") == markdownId }.string("text"),
            )
            val failedEdit = requireNotNull(
                PhotoEdit.parse(failedDisk.blocks.single { it.string("id") == photoId }),
            )
            assertNotEquals(PhotoCrop.Full, failedEdit.crop)
            assertTrue(failedEdit.strokes.isNotEmpty())
            assertEquals(photoId, failedDisk.blocks.single { it.string("id") == photoId }.string("id"))
            assertEquals(assetId, failedDisk.blocks.single { it.string("id") == photoId }.string("assetId"))
            assertTrue(originalFile.isFile)
            assertArrayEquals(originalBytes, originalFile.readBytes())
            val derived = File(folder, ".derived/$photoId-${failedEdit.digest()}.jpg")
            derivedPath = derived.path
            assertTrue("The generated derived photo must survive the failed save", derived.isFile)
            assertFalse(derived.readBytes().contentEquals(originalBytes))
            failedNoteSha = materialDigest(noteJson.inputStream())

            stage = "retry-after-backup-cleanup-fault"
            backupFaultEnabled.set(false)
            model.notes.setNoteManifestWriteHookForTest(null)
            model.notes.setNoteManifestAfterFinishHookForTest(null)
            compose.onNodeWithTag("photo-edit-save").performClick()
            compose.waitUntil(20_000) {
                !model.busy.value &&
                    compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isEmpty() &&
                    model.notes.state.value.savedRevisions[noteId] == note().revision &&
                    !model.notes.state.value.errors.contains(noteId) &&
                    model.notes.state.value.saveProblems[noteId] == null
            }
            saved()
            assertFalse("A confirmed retry must retire note.json.bak", backup.exists())
            assertFalse("A confirmed retry must not leave note.json.new", File(folder, "note.json.new").exists())
            val edit = requireNotNull(PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))
            assertEquals(edit, PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))
            assertEquals(
                uncommittedBody,
                note().blocks.single { it.string("id") == markdownId }.string("text"),
            )
            assertArrayEquals(originalBytes, originalFile.readBytes())
            finalNoteSha = materialDigest(noteJson.inputStream())
            assertNotEquals(beforeNoteSha, finalNoteSha)

            stage = "disk-readback-after-retry"
            val diskNote = NoteFileStore(File(compose.activity.noBackupFilesDir, "notes")).read(noteId)
            assertEquals(edit, PhotoEdit.parse(diskNote.blocks.single { it.string("id") == photoId }))
            assertEquals(
                uncommittedBody,
                diskNote.blocks.single { it.string("id") == markdownId }.string("text"),
            )

            stage = "drop-derived-projection"
            val derivedFile = File(folder, ".derived/$photoId-${edit.digest()}.jpg")
            assertTrue("The derived cache must be regenerable from the committed recipe", derivedFile.delete())

            stage = "back-to-list-and-reopen"
            compose.onNodeWithContentDescription("返回记录列表").performClick()
            compose.waitUntil(5_000) { model.selectedId.value == null }
            runBlocking { model.notes.reload() }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("note-open-$noteId").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
            compose.onNodeWithTag("note-open-$noteId").performClick()
            compose.waitUntil(10_000) {
                model.selectedId.value == noteId &&
                    !model.busy.value &&
                    model.notes.state.value.savedRevisions[noteId] == note().revision
            }
            val reopened = note().blocks.single { it.string("id") == photoId }
            assertEquals(edit, PhotoEdit.parse(reopened))
            assertEquals(assetId, reopened.string("assetId"))
            assertEquals(
                uncommittedBody,
                note().blocks.single { it.string("id") == markdownId }.string("text"),
            )
            assertArrayEquals(originalBytes, model.notes.photoFile(noteId, assetId).readBytes())
            val reopenedDerived = model.notes.photoDisplayFile(noteId, reopened)
            assertTrue("The committed recipe must regenerate the derived photo", reopenedDerived.isFile)
            assertFalse(reopenedDerived.readBytes().contentEquals(originalBytes))
            requireNotNull(NoteFileStore.photoPreview(reopenedDerived)).recycle()
            stage = "done"
        } finally {
            backupFaultEnabled.set(false)
            model.notes.setNoteManifestWriteHookForTest(null)
            model.notes.setNoteManifestAfterFinishHookForTest(null)
            runCatching {
                val noteSaved = noteId.isNotEmpty() &&
                    runCatching {
                        model.notes.state.value.savedRevisions[noteId] ==
                            model.notes.state.value.documents[noteId]?.revision
                    }.getOrDefault(false)
                val editorOpen = runCatching {
                    compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isNotEmpty()
                }.getOrDefault(false)
                evidence.writeText(
                    buildString {
                        appendLine("stage=$stage")
                        appendLine("noteId=$noteId")
                        appendLine("photoId=$photoId")
                        appendLine("assetId=$assetId")
                        appendLine("markdownId=$markdownId")
                        appendLine("originalSha256=$originalSha")
                        appendLine("noteShaBefore=$beforeNoteSha")
                        appendLine("noteShaAfterFailure=$failedNoteSha")
                        appendLine("noteShaFinal=$finalNoteSha")
                        appendLine("backupPath=$backupPath")
                        appendLine("backupArmed=${backupArmed.get()}")
                        appendLine("backupInvocations=${backupInvocations.get()}")
                        appendLine("derivedPath=$derivedPath")
                        appendLine("editorOpenAtObservation=$editorOpenAtFailure")
                        appendLine("editorOpenAtFinish=$editorOpen")
                        appendLine("noteSavedAtFinish=$noteSaved")
                        appendLine("saveProblem=${model.notes.state.value.saveProblems[noteId]}")
                        appendLine("backupExists=${backupPath.isNotEmpty() && File(backupPath).exists()}")
                        appendLine("derivedExists=${derivedPath.isNotEmpty() && File(derivedPath).isFile}")
                    },
                )
            }
        }
    }

    private fun recoveredBackupSaveFailureScenario(baseBytes: ByteArray, failAtNewFileCreation: Boolean) {
        val baseLabel = if (baseBytes.isEmpty()) "empty" else "truncated"
        val faultLabel = if (failAtNewFileCreation) "new-file" else "final-replace"
        var stage = "setup"
        var noteId = ""
        var photoId = ""
        var assetId = ""
        var markdownId = ""
        var bodyA = ""
        var bodyB = ""
        var originalSha = ""
        var backupSha = ""
        var baseShaBefore = ""
        var baseShaAfter = ""
        var faultInvocations = 0
        var faultArmed = false
        var faultEverArmed = false
        var faultEnabled = false
        var editorOpenAtFailure = false
        var documentA: NoteDocument? = null
        var recipeA: PhotoEdit? = null
        val evidenceDir = File(compose.activity.filesDir, "native-note-photo-forensics").apply { mkdirs() }
        val evidence = File(evidenceDir, "photo-edit-recovered-$baseLabel-backup-$faultLabel-failure.txt")
        fun freshStore() = NoteFileStore(File(compose.activity.noBackupFilesDir, "notes"))
        fun assertRecoveredDisk(label: String, expected: NoteDocument) {
            val recovered = try {
                freshStore().read(noteId)
            } catch (error: Throwable) {
                throw AssertionError(
                    "$label: the complete note.json.bak A must stay readable through the normal read(id) " +
                        "while the base is $baseLabel",
                    error,
                )
            }
            assertEquals("$label: normal read(id) must return the recovered A revision", expected, recovered)
            val entry = try {
                freshStore().entries().singleOrNull { it.id == noteId }
            } catch (error: Throwable) {
                throw AssertionError("$label: entries() must still list the recovered note", error)
            }
            assertNotNull("$label: entries() must still list the recovered note", entry)
            assertFalse("$label: entries() must not mark the recovered note damaged", entry!!.damaged)
            assertEquals("$label: entries() must expose the recovered title", expected.title, entry.title)
        }
        try {
            stage = "create-and-commit-a"
            create()
            noteId = note().id
            bodyA = "恢复前正文 ${noteId.take(8)}"
            edit(bodyA, bodyA.length)
            val originalBytes = syntheticPhoto()
            val photo = importPhoto(originalBytes)
            photoId = photo.string("id")
            assetId = photo.string("assetId")
            markdownId = note().blocks.first { it.string("kind") == "markdown" }.string("id")
            val originalFile = model.notes.photoFile(noteId, assetId)
            originalSha = materialDigest(originalFile.inputStream())
            openPhotoEditor(photoId)
            dragCorner(0f, 0f, 0.2f, 0.2f)
            compose.onNodeWithTag("photo-edit-draw").performClick()
            compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
                down(center)
                moveBy(Offset(60f, 40f), 120)
                up()
            }
            savePhotoEditor(photoId)
            documentA = note()
            recipeA = requireNotNull(PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))
            assertNotEquals(PhotoCrop.Full, recipeA!!.crop)
            assertTrue(recipeA!!.strokes.isNotEmpty())
            assertEquals(
                bodyA,
                documentA!!.blocks.single { it.string("id") == markdownId }.string("text"),
            )

            stage = "seed-interrupted-legacy-writer-state"
            val folder = File(compose.activity.noBackupFilesDir, "notes/$noteId")
            val noteJson = File(folder, "note.json")
            val backup = File(folder, "note.json.bak")
            val manifestNew = File(folder, "note.json.new")
            val aBytes = noteJson.readBytes()
            backup.writeBytes(aBytes)
            noteJson.writeBytes(baseBytes)
            backupSha = materialDigest(backup.inputStream())
            baseShaBefore = materialDigest(noteJson.inputStream())
            assertArrayEquals("The complete A backup must be seeded from the committed manifest", aBytes, backup.readBytes())
            assertArrayEquals("The interrupted base must stay exactly as seeded", baseBytes, noteJson.readBytes())

            stage = "reload-and-reopen-recovered-backup"
            compose.onNodeWithContentDescription("返回记录列表").performClick()
            compose.waitUntil(5_000) { model.selectedId.value == null }
            runBlocking { model.notes.reload() }
            assertRecoveredDisk("after reload", documentA!!)
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("note-open-$noteId").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
            compose.onNodeWithTag("note-open-$noteId").performClick()
            compose.waitUntil(10_000) {
                model.selectedId.value == noteId &&
                    !model.busy.value &&
                    note().blocks == documentA!!.blocks
            }

            stage = "edit-recovered-note"
            bodyB = "恢复后正文 ${noteId.take(8)}"
            openPhotoEditor(photoId)
            compose.onNodeWithTag("photo-edit-reset").performClick()
            dragCorner(1f, 1f, -0.25f, -0.2f)
            compose.onNodeWithTag("photo-edit-draw").performClick()
            compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
                down(center)
                moveBy(Offset(-50f, 40f), 120)
                up()
            }
            compose.waitForIdle()

            fun armFinalReplaceFault() {
                faultArmed = false
                model.notes.setNoteManifestAfterFsyncHookForTest {
                    if (!faultEnabled) return@setNoteManifestAfterFsyncHookForTest
                    faultInvocations++
                    check(manifestNew.isFile) {
                        "note.json.new was not staged before the injected final replacement at ${manifestNew.path}"
                    }
                    faultArmed = manifestNew.delete()
                    faultEverArmed = faultEverArmed || faultArmed
                    check(faultArmed) {
                        "Could not remove note.json.new after fsync at ${manifestNew.path}"
                    }
                    // Keep every queued body checkpoint in the same real terminal state until
                    // the editor has observed the failure, then let the explicit retry proceed.
                    if (faultEnabled) armFinalReplaceFault()
                }
            }

            fun armFault() {
                faultArmed = false
                faultEnabled = true
                if (failAtNewFileCreation) {
                    model.notes.setNoteManifestWriteHookForTest {
                        if (!faultEnabled) return@setNoteManifestWriteHookForTest
                        faultInvocations++
                        model.notes.update(noteId) { current ->
                            current.replaceBlock(markdownId) { block ->
                                kotlinx.serialization.json.JsonObject(
                                    block + ("text" to kotlinx.serialization.json.JsonPrimitive(bodyB)),
                                )
                            }
                        }
                        check(originalFile.isFile) { "Original photo disappeared before the note.json write" }
                        val derived = File(folder, ".derived").listFiles().orEmpty()
                            .filter { it.isFile && it.name.startsWith("$photoId-") }
                        check(derived.isNotEmpty()) { "Derived photo was not generated before the note.json write" }
                        faultArmed = manifestNew.isDirectory || manifestNew.mkdirs()
                        faultEverArmed = faultEverArmed || faultArmed
                        check(faultArmed) { "Could not block note.json.new at ${manifestNew.path}" }
                        File(manifestNew, "blocker").writeText("block exact note.json.new creation")
                    }
                } else {
                    model.notes.setNoteManifestWriteHookForTest {
                        model.notes.update(noteId) { current ->
                            current.replaceBlock(markdownId) { block ->
                                kotlinx.serialization.json.JsonObject(
                                    block + ("text" to kotlinx.serialization.json.JsonPrimitive(bodyB)),
                                )
                            }
                        }
                        check(originalFile.isFile) { "Original photo disappeared before the note.json write" }
                        val derived = File(folder, ".derived").listFiles().orEmpty()
                            .filter { it.isFile && it.name.startsWith("$photoId-") }
                        check(derived.isNotEmpty()) { "Derived photo was not generated before the note.json write" }
                    }
                    armFinalReplaceFault()
                }
            }

            stage = "arm-fault-and-save"
            armFault()
            compose.onNodeWithTag("photo-edit-save").performClick()

            stage = "await-visible-save-failure"
            try {
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithTag("photo-edit-error").fetchSemanticsNodes().isNotEmpty() &&
                        model.notes.state.value.errors.contains(noteId)
                }
            } catch (failure: ComposeTimeoutException) {
                throw AssertionError(
                    "The first save after recovering A was reported as successful: " +
                        "mode=$baseLabel/$faultLabel, " +
                        "editorOpen=${compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isNotEmpty()}, " +
                        "saved=${model.notes.state.value.savedRevisions[noteId] == note().revision}, " +
                        "errors=${model.notes.state.value.errors.contains(noteId)}, " +
                        "faultInvocations=$faultInvocations, faultArmed=$faultArmed, " +
                        "baseExists=${noteJson.isFile}, backupExists=${backup.isFile}, " +
                        "newExists=${manifestNew.exists()}",
                    failure,
                )
            }
            editorOpenAtFailure = compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isNotEmpty()
            compose.onNodeWithTag("photo-editor").assertIsDisplayed()
            compose.onNodeWithTag("photo-edit-error").assertTextContains("未保存", substring = true)
            assertTrue(model.notes.state.value.errors.contains(noteId))
            assertTrue(model.notes.state.value.saveProblems[noteId].orEmpty().isNotBlank())
            assertNotEquals(
                "A failed first save after recovery must not advance the saved revision",
                model.notes.state.value.savedRevisions[noteId],
                note().revision,
            )
            assertTrue("The injected note.json fault must have run", faultInvocations > 0 && faultEverArmed)
            assertArrayEquals("The interrupted base must stay exactly as seeded", baseBytes, noteJson.readBytes())
            assertTrue(
                "The complete A backup must not be retired before B is durable " +
                    "(exists=${backup.isFile})",
                backup.isFile,
            )
            if (backup.isFile) {
                assertArrayEquals(
                    "The complete A backup must not be retired before B is durable",
                    aBytes,
                    backup.readBytes(),
                )
                assertEquals(backupSha, materialDigest(backup.inputStream()))
            }
            if (failAtNewFileCreation) {
                assertTrue("The exact note.json.new creation fault must remain visible", manifestNew.isDirectory)
            } else {
                compose.waitUntil(5_000) { !manifestNew.exists() }
                assertFalse("A failed final replacement must not leave note.json.new", manifestNew.exists())
            }
            assertRecoveredDisk("after failed first save", documentA!!)
            val failedDisk = freshStore().read(noteId)
            assertEquals(
                "The recovered A body must survive the failed first save",
                bodyA,
                failedDisk.blocks.single { it.string("id") == markdownId }.string("text"),
            )
            assertEquals(
                "The recovered A recipe must survive the failed first save",
                recipeA,
                PhotoEdit.parse(failedDisk.blocks.single { it.string("id") == photoId }),
            )

            val draftBlock = note().blocks.single { it.string("id") == photoId }
            val draftEdit = requireNotNull(PhotoEdit.parse(draftBlock))
            assertNotEquals("The unsaved draft recipe must differ from recovered A", recipeA, draftEdit)
            assertEquals(photoId, draftBlock.string("id"))
            assertEquals(assetId, draftBlock.string("assetId"))
            assertEquals(photo.string("sha256"), draftBlock.string("sha256"))
            assertEquals(
                bodyB,
                note().blocks.single { it.string("id") == markdownId }.string("text"),
            )
            assertTrue(originalFile.isFile)
            assertArrayEquals(originalBytes, originalFile.readBytes())
            val draftDerived = File(folder, ".derived/$photoId-${draftEdit.digest()}.jpg")
            assertTrue("The derived photo generated before the failed write must survive", draftDerived.isFile)
            assertFalse(draftDerived.readBytes().contentEquals(originalBytes))

            stage = "retry-after-fault-removed"
            faultEnabled = false
            model.notes.setNoteManifestWriteHookForTest(null)
            model.notes.setNoteManifestAfterFsyncHookForTest(null)
            if (manifestNew.isDirectory) {
                assertTrue(File(manifestNew, "blocker").delete())
                assertTrue(manifestNew.delete())
            }
            compose.onNodeWithTag("photo-edit-save").performClick()
            compose.waitUntil(20_000) {
                !model.busy.value &&
                    compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isEmpty() &&
                    model.notes.state.value.savedRevisions[noteId] == note().revision &&
                    !model.notes.state.value.errors.contains(noteId) &&
                    model.notes.state.value.saveProblems[noteId] == null
            }
            saved()
            assertFalse("A confirmed retry must retire the recovered note.json.bak", backup.exists())
            assertFalse("A confirmed retry must not leave note.json.new", manifestNew.exists())
            val committedBlock = note().blocks.single { it.string("id") == photoId }
            assertEquals(draftEdit, PhotoEdit.parse(committedBlock))
            assertEquals(assetId, committedBlock.string("assetId"))
            assertEquals(
                bodyB,
                note().blocks.single { it.string("id") == markdownId }.string("text"),
            )
            assertArrayEquals(originalBytes, originalFile.readBytes())
            assertEquals(note(), NoteDocument.decode(noteJson.readText()))
            baseShaAfter = materialDigest(noteJson.inputStream())
            assertNotEquals("The retry must replace the interrupted base with B", baseShaBefore, baseShaAfter)

            stage = "fresh-store-readback"
            val diskNote = freshStore().read(noteId)
            assertEquals(note(), diskNote)
            assertEquals(draftEdit, PhotoEdit.parse(diskNote.blocks.single { it.string("id") == photoId }))
            assertEquals(bodyB, diskNote.blocks.single { it.string("id") == markdownId }.string("text"))
            assertEquals(assetId, diskNote.blocks.single { it.string("id") == photoId }.string("assetId"))
            assertArrayEquals(originalBytes, model.notes.photoFile(noteId, assetId).readBytes())

            stage = "drop-derived-and-reopen"
            assertTrue("The derived cache must be regenerable from the committed recipe", draftDerived.delete())
            compose.onNodeWithContentDescription("返回记录列表").performClick()
            compose.waitUntil(5_000) { model.selectedId.value == null }
            runBlocking { model.notes.reload() }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("note-open-$noteId").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
            compose.onNodeWithTag("note-open-$noteId").performClick()
            compose.waitUntil(10_000) {
                model.selectedId.value == noteId &&
                    !model.busy.value &&
                    model.notes.state.value.savedRevisions[noteId] == note().revision
            }
            val reopened = note().blocks.single { it.string("id") == photoId }
            assertEquals(draftEdit, PhotoEdit.parse(reopened))
            assertEquals(photoId, reopened.string("id"))
            assertEquals(assetId, reopened.string("assetId"))
            assertEquals(
                bodyB,
                note().blocks.single { it.string("id") == markdownId }.string("text"),
            )
            assertArrayEquals(originalBytes, model.notes.photoFile(noteId, assetId).readBytes())
            val reopenedDerived = model.notes.photoDisplayFile(noteId, reopened)
            assertTrue("The committed recipe must regenerate the derived photo", reopenedDerived.isFile)
            assertFalse(reopenedDerived.readBytes().contentEquals(originalBytes))
            requireNotNull(NoteFileStore.photoPreview(reopenedDerived)).recycle()
            stage = "done"
        } finally {
            faultEnabled = false
            runCatching { model.notes.setNoteManifestWriteHookForTest(null) }
            runCatching { model.notes.setNoteManifestAfterFsyncHookForTest(null) }
            runCatching {
                val noteSaved = noteId.isNotEmpty() &&
                    runCatching {
                        model.notes.state.value.savedRevisions[noteId] ==
                            model.notes.state.value.documents[noteId]?.revision
                    }.getOrDefault(false)
                val editorOpen = runCatching {
                    compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isNotEmpty()
                }.getOrDefault(false)
                evidence.writeText(
                    buildString {
                        appendLine("stage=$stage")
                        appendLine("base=$baseLabel")
                        appendLine("fault=$faultLabel")
                        appendLine("noteId=$noteId")
                        appendLine("photoId=$photoId")
                        appendLine("assetId=$assetId")
                        appendLine("markdownId=$markdownId")
                        appendLine("bodyA=$bodyA")
                        appendLine("bodyB=$bodyB")
                        appendLine("originalSha256=$originalSha")
                        appendLine("backupSha256=$backupSha")
                        appendLine("baseShaBefore=$baseShaBefore")
                        appendLine("baseShaAfter=$baseShaAfter")
                        appendLine("faultInvocations=$faultInvocations")
                        appendLine("faultArmed=$faultArmed")
                        appendLine("editorOpenAtObservation=$editorOpenAtFailure")
                        appendLine("editorOpenAtFinish=$editorOpen")
                        appendLine("noteSavedAtFinish=$noteSaved")
                        appendLine("saveProblem=${model.notes.state.value.saveProblems[noteId]}")
                        appendLine("backupExists=${noteId.isNotEmpty() && File(compose.activity.noBackupFilesDir, "notes/$noteId/note.json.bak").exists()}")
                        appendLine("newExists=${noteId.isNotEmpty() && File(compose.activity.noBackupFilesDir, "notes/$noteId/note.json.new").exists()}")
                    },
                )
            }
        }
    }

    private fun photoManifestFailureScenario(includeEarlyFailure: Boolean) {
        var stage = "setup"
        var noteId = ""
        var photoId = ""
        var assetId = ""
        var markdownId = ""
        var uncommittedBody = ""
        var originalSha = ""
        var beforeNoteSha = ""
        var afterNoteSha = ""
        var derivedPath = ""
        var manifestNewPath = ""
        var earlyFaultArmed = false
        var finalFaultArmed = false
        var finalFaultDeletedNew = false
        var finalFaultInvocations = 0
        var finalFaultEverDeletedNew = false
        var finalFaultEnabled = false
        var hookDerivedObserved = false
        var hookOriginalReadable = false
        var editorOpenAfterFailure = false
        val mode = if (includeEarlyFailure) "start-write-then-final-replace" else "final-replace"
        val evidenceDir = File(compose.activity.filesDir, "native-note-photo-forensics").apply { mkdirs() }
        val evidence = File(
            evidenceDir,
            if (includeEarlyFailure) "photo-edit-manifest-write-failure.txt"
            else "photo-edit-manifest-final-replace-failure.txt",
        )
        try {
            create()
            noteId = note().id
            val originalBytes = syntheticPhoto()
            val photo = importPhoto(originalBytes)
            photoId = photo.string("id")
            assetId = photo.string("assetId")
            val markdown = note().blocks.first { it.string("kind") == "markdown" }
            markdownId = markdown.string("id")
            uncommittedBody = "未提交正文 ${noteId.take(8)}"
            val originalFile = model.notes.photoFile(noteId, assetId)
            originalSha = materialDigest(originalFile.inputStream())
            val folder = File(compose.activity.noBackupFilesDir, "notes/$noteId")
            val noteJson = File(folder, "note.json")
            val fault = File(folder, "note.json.new")
            manifestNewPath = fault.path
            saved()
            val noteBytesBeforeFailure = noteJson.readBytes()
            beforeNoteSha = materialDigest(noteBytesBeforeFailure.inputStream())

            stage = "edit-photo"
            openPhotoEditor(photoId)
            dragCorner(0f, 0f, 0.2f, 0.2f)
            compose.onNodeWithTag("photo-edit-draw").performClick()
            compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
                down(center)
                moveBy(Offset(60f, 40f), 120)
                up()
            }
            compose.waitForIdle()

            fun armFinalReplaceFault() {
                finalFaultArmed = false
                finalFaultDeletedNew = false
                finalFaultEnabled = true
                model.notes.setNoteManifestAfterFsyncHookForTest {
                    if (!finalFaultEnabled) return@setNoteManifestAfterFsyncHookForTest
                    finalFaultInvocations++
                    finalFaultArmed = true
                    finalFaultDeletedNew = fault.isFile && fault.delete()
                    finalFaultEverDeletedNew = finalFaultEverDeletedNew || finalFaultDeletedNew
                    check(finalFaultDeletedNew) {
                        "Could not remove note.json.new after fsync at ${fault.path}"
                    }
                    // A queued body checkpoint must not turn the same failure into a success
                    // before the editor observes that the durable revision is still the old one.
                    if (finalFaultEnabled) armFinalReplaceFault()
                }
            }

            fun awaitEditorFailure(label: String) {
                try {
                    compose.waitUntil(10_000) {
                        compose.onAllNodesWithTag("photo-edit-error").fetchSemanticsNodes().isNotEmpty() &&
                            model.notes.state.value.errors.contains(noteId)
                    }
                } catch (failure: ComposeTimeoutException) {
                    throw AssertionError(
                        "$label was reported as a successful save: " +
                            "mode=$mode, " +
                            "editorOpen=${compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isNotEmpty()}, " +
                            "saved=${model.notes.state.value.savedRevisions[noteId] == note().revision}, " +
                            "errors=${model.notes.state.value.errors.contains(noteId)}, " +
                            "earlyFaultArmed=$earlyFaultArmed, " +
                            "finalFaultArmed=$finalFaultArmed, " +
                            "finalFaultDeletedNew=$finalFaultDeletedNew, " +
                            "finalFaultInvocations=$finalFaultInvocations, " +
                            "finalFaultEverDeletedNew=$finalFaultEverDeletedNew, " +
                            "oldBytesUnchanged=${noteJson.isFile && noteJson.readBytes().contentEquals(noteBytesBeforeFailure)}, " +
                            "derivedExists=${derivedPath.isNotEmpty() && File(derivedPath).isFile}",
                        failure,
                    )
                }
                editorOpenAfterFailure = compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isNotEmpty()
                compose.onNodeWithTag("photo-editor").assertIsDisplayed()
                compose.onNodeWithTag("photo-edit-error").assertTextContains("未保存", substring = true)
                assertTrue(model.notes.state.value.errors.contains(noteId))
                assertTrue(model.notes.state.value.saveProblems[noteId].orEmpty().isNotBlank())
                assertArrayEquals(
                    "The failed checkpoint must not replace note.json",
                    noteBytesBeforeFailure,
                    noteJson.readBytes(),
                )
                assertNotEquals(
                    "A failed note.json write must not advance the saved revision",
                    note().revision,
                    model.notes.state.value.savedRevisions[noteId],
                )
                assertTrue(originalFile.isFile)
                assertArrayEquals(originalBytes, originalFile.readBytes())
                assertEquals(
                    uncommittedBody,
                    note().blocks.single { it.string("id") == markdownId }.string("text"),
                )
                val editedBlock = note().blocks.single { it.string("id") == photoId }
                val edit = requireNotNull(PhotoEdit.parse(editedBlock))
                assertNotEquals(PhotoCrop.Full, edit.crop)
                assertTrue(edit.strokes.isNotEmpty())
                val derived = File(folder, ".derived/$photoId-${edit.digest()}.jpg")
                derivedPath = derived.path
                assertTrue("The generated derived photo must survive the failed write", derived.isFile)
                assertFalse(derived.readBytes().contentEquals(originalBytes))
                assertTrue("Original must be readable when note.json fails", hookOriginalReadable)
                assertTrue("Derived must exist when note.json fails", hookDerivedObserved)
            }

            stage = "arm-note-manifest-fault"
            model.notes.setNoteManifestWriteHookForTest {
                model.notes.update(noteId) { current ->
                    current.replaceBlock(markdownId) { block ->
                        kotlinx.serialization.json.JsonObject(
                            block + ("text" to kotlinx.serialization.json.JsonPrimitive(uncommittedBody)),
                        )
                    }
                }
                val derived = File(folder, ".derived").listFiles()
                    .orEmpty()
                    .filter { it.isFile && it.name.startsWith("$photoId-") }
                hookDerivedObserved = derived.isNotEmpty()
                derivedPath = derived.firstOrNull()?.path.orEmpty()
                hookOriginalReadable = originalFile.isFile && originalFile.length() == originalBytes.size.toLong()
                check(hookOriginalReadable) { "Original photo disappeared before note.json write" }
                check(hookDerivedObserved) { "Derived photo was not generated before note.json write" }
                if (includeEarlyFailure) {
                    check(fault.mkdirs()) { "Could not arm note.json write failure at ${fault.path}" }
                    File(fault, "blocker").writeText("block exact note.json.new replacement")
                    earlyFaultArmed = true
                }
            }
            if (!includeEarlyFailure) armFinalReplaceFault()
            compose.onNodeWithTag("photo-edit-save").performClick()

            if (includeEarlyFailure) {
                stage = "await-start-write-error"
                awaitEditorFailure("startWrite note.json failure")
                assertTrue("The exact note.json write fault must remain visible", fault.isDirectory)
                stage = "arm-final-replace-fault"
                // Arm the replacement fault before lifting the startWrite blocker so a queued
                // body checkpoint cannot persist the note in between.
                armFinalReplaceFault()
                assertTrue(File(fault, "blocker").delete())
                assertTrue(fault.delete())
                earlyFaultArmed = false
                compose.onNodeWithTag("photo-edit-save").performClick()
            }

            stage = "await-final-replace-error"
            awaitEditorFailure("fsync-final note.json replacement failure")
            assertTrue("The final replacement fault must have run", finalFaultInvocations > 0)
            assertTrue("The final replacement fault must remove note.json.new", finalFaultEverDeletedNew)
            compose.waitUntil(5_000) { !fault.exists() }
            assertFalse("The failed final replacement must not leave note.json.new", fault.exists())

            stage = "retry-after-final-replace-fault"
            finalFaultEnabled = false
            model.notes.setNoteManifestWriteHookForTest(null)
            model.notes.setNoteManifestAfterFsyncHookForTest(null)
            compose.onNodeWithTag("photo-edit-save").performClick()
            compose.waitUntil(20_000) {
                !model.busy.value &&
                    compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isEmpty() &&
                    model.notes.state.value.savedRevisions[noteId] == note().revision
            }
            saved()
            val edit = requireNotNull(PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))
            assertEquals(edit, PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }))
            assertEquals(
                uncommittedBody,
                note().blocks.single { it.string("id") == markdownId }.string("text"),
            )
            assertTrue(originalFile.isFile)
            assertArrayEquals(originalBytes, originalFile.readBytes())
            afterNoteSha = materialDigest(noteJson.inputStream())
            assertNotEquals("A successful retry must write the edited note.json", beforeNoteSha, afterNoteSha)

            stage = "disk-readback"
            val diskNote = NoteFileStore(File(compose.activity.noBackupFilesDir, "notes")).read(noteId)
            assertEquals(edit, PhotoEdit.parse(diskNote.blocks.single { it.string("id") == photoId }))
            assertEquals(
                uncommittedBody,
                diskNote.blocks.single { it.string("id") == markdownId }.string("text"),
            )

            stage = "drop-derived-projection"
            val derivedFile = File(folder, ".derived/$photoId-${edit.digest()}.jpg")
            assertTrue("The derived cache must be regenerable from the committed recipe", derivedFile.delete())

            stage = "back-to-list-and-reopen"
            compose.onNodeWithContentDescription("返回记录列表").performClick()
            compose.waitUntil(5_000) { model.selectedId.value == null }
            runBlocking { model.notes.reload() }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("note-open-$noteId").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$noteId"))
            compose.onNodeWithTag("note-open-$noteId").performClick()
            compose.waitUntil(10_000) {
                model.selectedId.value == noteId &&
                    !model.busy.value &&
                    model.notes.state.value.savedRevisions[noteId] == note().revision
            }
            val reopened = note().blocks.single { it.string("id") == photoId }
            assertEquals(edit, PhotoEdit.parse(reopened))
            assertEquals(assetId, reopened.string("assetId"))
            assertEquals(
                uncommittedBody,
                note().blocks.single { it.string("id") == markdownId }.string("text"),
            )
            assertArrayEquals(originalBytes, model.notes.photoFile(noteId, assetId).readBytes())
            val reopenedDerived = model.notes.photoDisplayFile(noteId, reopened)
            assertTrue("The committed recipe must regenerate the derived photo", reopenedDerived.isFile)
            assertFalse(reopenedDerived.readBytes().contentEquals(originalBytes))
            requireNotNull(NoteFileStore.photoPreview(reopenedDerived)).recycle()
            stage = "done"
        } finally {
            finalFaultEnabled = false
            model.notes.setNoteManifestWriteHookForTest(null)
            model.notes.setNoteManifestAfterFsyncHookForTest(null)
            runCatching {
                val noteSaved = noteId.isNotEmpty() &&
                    runCatching {
                        model.notes.state.value.savedRevisions[noteId] ==
                            model.notes.state.value.documents[noteId]?.revision
                    }.getOrDefault(false)
                val editorOpen = runCatching {
                    compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isNotEmpty()
                }.getOrDefault(false)
                evidence.writeText(
                    buildString {
                        appendLine("stage=$stage")
                        appendLine("mode=$mode")
                        appendLine("includeEarlyFailure=$includeEarlyFailure")
                        appendLine("noteId=$noteId")
                        appendLine("photoId=$photoId")
                        appendLine("assetId=$assetId")
                        appendLine("originalSha256=$originalSha")
                        appendLine("noteShaBefore=$beforeNoteSha")
                        appendLine("noteShaAfter=$afterNoteSha")
                        appendLine("faultPath=$manifestNewPath")
                        appendLine("earlyFaultArmed=$earlyFaultArmed")
                        appendLine("finalFaultArmed=$finalFaultArmed")
                        appendLine("finalFaultDeletedNew=$finalFaultDeletedNew")
                        appendLine("finalFaultInvocations=$finalFaultInvocations")
                        appendLine("finalFaultEverDeletedNew=$finalFaultEverDeletedNew")
                        appendLine("derivedPath=$derivedPath")
                        appendLine("hookOriginalReadable=$hookOriginalReadable")
                        appendLine("hookDerivedObserved=$hookDerivedObserved")
                        appendLine("editorOpenAtObservation=$editorOpenAfterFailure")
                        appendLine("editorOpenAtFinish=$editorOpen")
                        appendLine("noteSavedAtFinish=$noteSaved")
                        appendLine("saveProblem=${model.notes.state.value.saveProblems[noteId]}")
                        appendLine("faultExists=${manifestNewPath.isNotEmpty() && File(manifestNewPath).exists()}")
                        appendLine("derivedExists=${derivedPath.isNotEmpty() && File(derivedPath).isFile}")
                    },
                )
            }
        }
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

    private fun pastePhoto() {
        compose.onNodeWithTag("note-insert-menu").performClick()
        compose.onNodeWithTag("note-insert-photo-paste").performClick()
        compose.waitForIdle()
    }

    private fun selectText(markdownId: String, expected: String, offset: Int) {
        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("markdown-$markdownId"))
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("markdown-$markdownId").fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnUiThread {
            val editor = descendants(compose.activity.window.decorView)
                .filterIsInstance<MarkdownEditText>()
                .first { it.text.toString() == expected }
            // A test selection may already be caret 0 in a focused editor. Force a focus
            // transition so the production focus listener records the new body anchor.
            editor.clearFocus()
            editor.requestFocus()
            editor.setSelection(offset.coerceIn(0, editor.length()))
        }
        compose.waitForIdle()
    }

    private fun clearTextFocus() {
        compose.runOnUiThread {
            descendants(compose.activity.window.decorView)
                .filterIsInstance<MarkdownEditText>()
                .forEach { it.clearFocus() }
        }
        compose.waitForIdle()
    }

    private fun openPhotoEditor(photoId: String) {
        openPhotoMenu(photoId)
        compose.onNodeWithTag("photo-edit-$photoId").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().size == 1
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("photo-editor-image").fetchSemanticsNodes().size == 1
        }
        compose.waitForIdle()
    }

    private fun dragCorner(startX: Float, startY: Float, dx: Float, dy: Float) {
        val bounds = compose.onNodeWithTag("photo-editor-canvas").fetchSemanticsNode().boundsInRoot
        val imageScale = minOf(bounds.width / 100f, bounds.height / 80f)
        val imageWidth = 100f * imageScale
        val imageHeight = 80f * imageScale
        val imageLeft = (bounds.width - imageWidth) / 2f
        val imageTop = (bounds.height - imageHeight) / 2f
        val density = compose.activity.resources.displayMetrics.density
        val x = imageLeft + startX * imageWidth + if (startX == 0f) 4f else -4f
        val y = imageTop + startY * imageHeight + if (startY == 0f) 4f else -4f
        val slopX = if (startX == 0f) 10f * density else -10f * density
        val slopY = if (startY == 0f) 10f * density else -10f * density
        compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
            down(Offset(x, y))
            moveBy(Offset(slopX, slopY), 30)
            moveBy(Offset(dx * imageWidth, dy * imageHeight), 140)
            up()
        }
        compose.waitForIdle()
    }

    private fun dragCenter(dx: Float, dy: Float) {
        val bounds = compose.onNodeWithTag("photo-editor-canvas").fetchSemanticsNode().boundsInRoot
        val imageScale = minOf(bounds.width / 100f, bounds.height / 80f)
        val imageWidth = 100f * imageScale
        val imageHeight = 80f * imageScale
        val density = compose.activity.resources.displayMetrics.density
        compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
            down(center)
            moveBy(Offset(-10f * density, -10f * density), 30)
            moveBy(Offset(dx * imageWidth, dy * imageHeight), 140)
            up()
        }
        compose.waitForIdle()
    }

    private fun savePhotoEditor(photoId: String) {
        compose.onNodeWithTag("photo-edit-save").performClick()
        compose.waitUntil(20_000) {
            !model.busy.value &&
                compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().isEmpty() &&
                PhotoEdit.parse(note().blocks.single { it.string("id") == photoId }) != null
        }
        saved()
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
