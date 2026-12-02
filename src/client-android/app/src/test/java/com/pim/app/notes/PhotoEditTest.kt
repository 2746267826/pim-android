package com.pim.app.notes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.content.ClipboardManager
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.resetFileProviderPathCache
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoEditTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = NoteFileStore(temp.root)

    @Before fun resetFileProviderCache() = resetFileProviderPathCache()

    @Test fun recipeRoundTripsUnknownFieldsAndRejectsOutOfRangeEdits() {
        val edit = PhotoEdit(
            crop = PhotoCrop(0.2f, 0.1f, 0.8f, 0.9f),
            strokes = listOf(
                PhotoStroke(
                    0.008f,
                    "#b8373c",
                    listOf(PhotoPoint(0.2f, 0.3f), PhotoPoint(0.7f, 0.8f)),
                )
            ),
            extras = JsonObject(mapOf("future" to JsonPrimitive(7))),
        )
        val reopened = PhotoEdit.fromJson(edit.encode())
        assertEquals(edit, reopened)
        assertEquals(JsonPrimitive(7), reopened.extras["future"])

        assertThrows(IllegalArgumentException::class.java) {
            PhotoEdit(crop = PhotoCrop(0.5f, 0.1f, 0.51f, 0.9f)).validate()
        }
        assertThrows(IllegalArgumentException::class.java) {
            PhotoEdit(strokes = listOf(PhotoStroke(0.008f, "red", listOf(PhotoPoint(0.2f, 0.2f))))).validate()
        }
        assertThrows(IllegalArgumentException::class.java) {
            PhotoEdit(strokes = listOf(PhotoStroke(0.008f, "#b8373c", listOf(PhotoPoint(1.2f, 0.2f))))).validate()
        }
        assertThrows(IllegalArgumentException::class.java) {
            PhotoEdit.fromJson(
                JsonObject(mapOf("schemaVersion" to JsonPrimitive(2), "crop" to PhotoCrop.Full.encode()))
            )
        }
    }

    @Test fun derivedPhotoIsAReplaceableProjectionAndOriginalBytesNeverChange() {
        val id = newNoteId()
        val original = store.importPhoto(id, ByteArrayInputStream(twoTonePng()))
        val originalFile = store.photoFile(id, original.string("assetId"))
        val originalBytes = originalFile.readBytes()
        val edit = PhotoEdit(
            crop = PhotoCrop(0.5f, 0f, 1f, 1f),
            strokes = listOf(
                PhotoStroke(0.02f, "#245fba", listOf(PhotoPoint(0.25f, 0.25f), PhotoPoint(0.75f, 0.75f)))
            ),
        )
        val derived = store.renderPhotoDerived(id, original, edit)
        assertTrue(derived.isFile)
        assertTrue(derived.path.contains(".derived"))
        assertArrayEquals(originalBytes, originalFile.readBytes())
        val bitmap = BitmapFactory.decodeFile(derived.path)
        assertNotNull(bitmap)
        assertEquals(50, bitmap!!.width)
        assertEquals(80, bitmap.height)
        bitmap.recycle()

        assertTrue(derived.delete())
        val rebuilt = store.renderPhotoDerived(id, original, edit)
        assertTrue(rebuilt.isFile)
        assertTrue(rebuilt.length() > 0)

        val editedBlock = JsonObject(original + (PhotoEdit.KEY to edit.encode()))
        val display = store.photoDisplayFile(id, editedBlock)
        assertEquals(rebuilt, display)
        assertArrayEquals(originalBytes, originalFile.readBytes())

        val note = NoteDocument.create().let { base ->
            NoteDocument(
                JsonObject(base.source + mapOf(
                    "id" to JsonPrimitive(id),
                    "blocks" to kotlinx.serialization.json.JsonArray(
                        listOf(markdownBlock("正文"), editedBlock)
                    ),
                ))
            )
        }
        note.validate()
        store.save(note)
        val reopened = NoteFileStore(temp.root).read(id)
        assertEquals(edit, PhotoEdit.parse(reopened.blocks.single { it.string("kind") == "photo" }))
        assertArrayEquals(originalBytes, store.photoFile(id, original.string("assetId")).readBytes())
    }

    @Test fun copyAndCutPasteKeepOneMaterialSourceWithIndependentBlockIdentity() {
        val id = newNoteId()
        val photo = store.importPhoto(id, ByteArrayInputStream(twoTonePng()))
        val start = NoteDocument.create()
        val markdownId = start.blocks.single().string("id")
        val note = start.insert(NoteInsertion(markdownId, 6), photo).also { it.validate() }
        val sourceAnchor = NoteInsertion(note.blocks.first().string("id"), 0)
        val entry = PhotoClipboardEntry(PhotoClipboardMode.Copy, note.id, photo.string("id"), photo)

        val pasted = entry.paste(note, sourceAnchor).also { it.validate() }
        assertEquals(note.blocks.size + 2, pasted.blocks.size)
        val copied = pasted.blocks.filter { it.string("kind") == "photo" }
        assertEquals(2, copied.size)
        assertNotEquals(copied[0].string("id"), copied[1].string("id"))
        assertEquals(photo.string("assetId"), copied[1].string("assetId"))
        assertEquals(photo.string("sha256"), copied[1].string("sha256"))

        val cut = PhotoClipboardEntry(PhotoClipboardMode.Cut, note.id, photo.string("id"), photo)
        val moved = cut.paste(note, sourceAnchor).also { it.validate() }
        assertEquals(note.blocks.size + 1, moved.blocks.size)
        assertEquals(1, moved.blocks.count { it.string("kind") == "photo" })
        assertNotEquals(photo.string("id"), moved.blocks.single { it.string("kind") == "photo" }.string("id"))
        assertEquals(photo.string("assetId"), moved.blocks.single { it.string("kind") == "photo" }.string("assetId"))

        val decoded = PhotoClipboardEntry.decode(entry.encode())
        assertEquals(entry, decoded)
        val other = NoteDocument.create()
        assertThrows(IllegalArgumentException::class.java) { entry.paste(other, NoteInsertion(other.blocks.single().string("id"), 0)) }
        val removed = note.removeBlock(photo.string("id"))
        assertThrows(IllegalArgumentException::class.java) {
            PhotoClipboardEntry(PhotoClipboardMode.Cut, note.id, photo.string("id"), photo)
                .paste(removed, sourceAnchor)
        }
    }

    @Test fun systemClipboardCopyUsesOnlyThePrivateClipboardCache() {
        val app = ApplicationProvider.getApplicationContext<TestPimApp>()
        val original = twoTonePng()
        val source = File(app.cacheDir, "photo-source.png").apply {
            parentFile!!.mkdirs()
            writeBytes(original)
        }
        val result = copyPhotoToSystemClipboard(app, source)
        result.exceptionOrNull()?.let {
            val staged = File(app.cacheDir, "note-clipboard").listFiles()?.joinToString { file -> file.name }
            throw AssertionError(
                "photo clipboard staging failed: ${it::class.java.simpleName}: ${it.message}; staged=$staged; cache=${app.cacheDir}",
                it,
            )
        }
        assertTrue(result.isSuccess)
        val uri = app.getSystemService(ClipboardManager::class.java)
            .primaryClip?.getItemAt(0)?.uri
        assertNotNull(uri)
        assertEquals("${app.packageName}.note-camera", uri!!.authority)
        // FileProvider 的 URI 路径用 file_paths.xml 里的根名 note_clipboard，而不是磁盘目录名 note-clipboard。
        assertEquals(listOf("note_clipboard"), uri.pathSegments.dropLast(1))
        val staged = File(app.cacheDir, "note-clipboard").listFiles().orEmpty()
        assertEquals(1, staged.size)
        assertEquals(staged.single().name, uri.pathSegments.last())
        assertNotEquals(source.name, staged.single().name)
        assertArrayEquals(original, source.readBytes())
    }

    private fun twoTonePng(): ByteArray {
        val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(Color.BLUE)
        canvas.drawRect(0f, 0f, 50f, 80f, android.graphics.Paint().apply { color = Color.RED })
        return ByteArrayOutputStream().also { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
        }.toByteArray()
    }
}
