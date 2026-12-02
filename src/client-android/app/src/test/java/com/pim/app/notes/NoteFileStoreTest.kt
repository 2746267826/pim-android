package com.pim.app.notes

import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingProblem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteFileStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = NoteFileStore(temp.root)

    @Test fun richInsertionSurvivesStoreRecreationOutsideActivityBundleAndRejectsTraversal() {
        val original = "**" + "中文原文".repeat(30_000) + "**"
        val anchor = NoteInsertion(newNoteId(), 0, original, "**中文**", "**原文**")
        val token = store.saveInsertion(anchor)
        assertEquals(anchor, NoteFileStore(temp.root).readInsertion(token))
        assertTrue(store.entries().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { store.readInsertion("../../private") }
        assertThrows(IllegalArgumentException::class.java) { store.removeInsertion("../notes") }
        store.removeInsertion(token)
        assertFalse(File(temp.root, ".insertions/$token.json").exists())
    }

    @Test fun cloudRestoreValidatesMaterialsAndAtomicallyInstallsEditablePhotoAndInk() {
        val id = newNoteId()
        val photoBytes = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(9, 7, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.CYAN)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
        }.toByteArray()
        val photo = buildJsonObject {
            put("id", newNoteId()); put("kind", "photo"); put("assetId", newNoteId())
            put("mimeType", "image/png"); put("sha256", materialDigest(photoBytes.inputStream()))
        }
        val ink = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(20f, 30f), InkPoint(80f, 90f))))))
        val note = NoteDocument.create().let { original ->
            NoteDocument(JsonObject(original.source + mapOf(
                "id" to JsonPrimitive(id),
                "blocks" to JsonArray(listOf(markdownBlock("恢复正文"), photo, ink)),
            )))
        }
        val inkBytes = ByteArrayOutputStream().also { output ->
            val bitmap = InkRendering.bitmap(inkOf(ink))
            try { bitmap.compress(Bitmap.CompressFormat.PNG, 100, output) } finally { bitmap.recycle() }
        }.toByteArray()
        val restoreRoot = temp.newFolder("cloud-restore")
        val restoredStore = NoteFileStore(restoreRoot)
        val materials = mapOf(NoteFileStore.photoPath(photo) to photoBytes, NoteFileStore.inkPath(ink) to inkBytes)

        val tampered = materials.toMutableMap().apply { put(NoteFileStore.photoPath(photo), photoBytes + byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { restoredStore.installCloudDocument(note, tampered) }
        assertTrue(restoredStore.entries().isEmpty())

        restoredStore.installCloudDocument(note, materials)
        assertEquals(note, restoredStore.read(id))
        assertArrayEquals(photoBytes, restoredStore.photoFile(id, photo.string("assetId")).readBytes())
        assertTrue(File(restoreRoot, "$id/${NoteFileStore.inkPath(ink)}").isFile)
        assertThrows(IllegalArgumentException::class.java) { restoredStore.installCloudDocument(note, materials) }
    }

    @Test fun documentPackageContainsExactEditableSourceRelativePhotoAndRealInkPng() {
        var note = NoteDocument.create()
        val photo = ByteArrayOutputStream().also { output ->
            Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888).also { it.eraseColor(android.graphics.Color.BLUE); it.compress(Bitmap.CompressFormat.PNG, 100, output); it.recycle() }
        }.toByteArray()
        val photoBlock = store.importPhoto(note.id, ByteArrayInputStream(photo))
        val ink = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(30f, 40f), InkPoint(80f, 90f))))))
        note = note.withBlocks(listOf(markdownBlock("# 原稿\n\n**保留**\n"), photoBlock, ink, markdownBlock("结尾"))).nextRevision()
        store.save(note)
        assertEquals(note, store.read(note.id))
        File(temp.root, "${note.id}/${NoteFileStore.inkPath(ink)}").writeText("damaged derived preview")
        val zipBytes = ByteArrayOutputStream().also { store.exportDocument(note, it) }.toByteArray()
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; files[entry.name] = zip.readBytes() }
        }
        assertEquals(note, NoteDocument.decode(files.getValue("note.json").toString(Charsets.UTF_8)))
        val markdown = files.getValue("document.md").toString(Charsets.UTF_8)
        assertTrue(markdown.contains("# 原稿\n\n**保留**\n"))
        assertFalse(markdown.contains("no_backup")); assertFalse(markdown.contains("content://"))
        assertArrayEquals(photo, files.getValue(NoteFileStore.photoPath(photoBlock)))
        val png = files.getValue(NoteFileStore.inkPath(ink))
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
        assertNotNull(bitmap); assertEquals(320, bitmap.width); assertEquals(240, bitmap.height)
        assertTrue((0 until bitmap.width).any { x -> (0 until bitmap.height).any { y -> bitmap.getPixel(x, y) != bitmap.getPixel(0, 0) } })
        bitmap.recycle()
        assertEquals(setOf("note.json", "document.md", NoteFileStore.photoPath(photoBlock), NoteFileStore.inkPath(ink)), files.keys)
    }

    @Test fun exportedPackagePreservesWebD04IdentityStylesAndUnknownFieldsAfterEdit() {
        val original = NoteDocument.decode(resource("notes/ink-web-d04-v1.json"))
        val block = original.blocks.single()
        val resized = inkOf(block).resized(400f, 300f, 600f).withStrokeIdentities()
        val editedInk = resized.copy(strokes = resized.strokes + InkStroke(
            points = listOf(
                InkPoint(350f, 50f, 0.6f, buildJsonObject { put("futurePoint", "new") }),
            ),
            width = INK_DEFAULT_WIDTH,
            color = INK_COLOR_GREEN,
            id = newNoteId(),
        ))
        val edited = original
            .withTitle("导出前已编辑")
            .nextRevision()
            .replaceBlock(block.string("id")) { withInk(it, editedInk) }

        store.save(edited)
        val packageBytes = ByteArrayOutputStream().also { store.exportDocument(edited, it) }.toByteArray()
        val files = unzip(packageBytes)
        val exported = NoteDocument.decode(files.getValue("note.json").toString(Charsets.UTF_8))
        val exportedBlock = exported.blocks.single()
        val exportedInk = inkOf(exportedBlock)

        assertEquals(edited, exported)
        assertEquals("导出前已编辑", exported.title)
        assertEquals(original.revision + 1, exported.revision)
        assertEquals(400f, exportedInk.width)
        assertEquals(3, exportedInk.strokes.map { it.id }.distinct().size)
        assertEquals(
            listOf(INK_COLOR_RED, INK_COLOR_BLUE, INK_COLOR_GREEN),
            exportedInk.strokes.map { it.color },
        )
        assertEquals(
            listOf(INK_WIDTH_THIN, INK_WIDTH_COARSE, INK_DEFAULT_WIDTH),
            exportedInk.strokes.map { it.width },
        )
        assertEquals("keep", exportedInk.strokes[0].extras.string("futureStroke"))
        assertEquals("keep", exportedInk.strokes[0].points[0].extras.string("futurePoint"))
        assertEquals("keep", exportedInk.strokes[0].styleExtras.string("futureStyle"))
        assertEquals(JsonPrimitive(true), exportedInk.extras.getValue("webInkExtension").jsonObject.getValue("keep"))
        assertEquals("keep", exportedBlock.string("futureBlock"))
        assertEquals(JsonPrimitive(true), exported.source.getValue("futureRoot").jsonObject.getValue("keep"))
        assertTrue(files.getValue(NoteFileStore.inkPath(exportedBlock)).isNotEmpty())

        val importedRoot = temp.newFolder("d04-imported-root")
        val imported = NoteFileStore(importedRoot).importDocument(ByteArrayInputStream(packageBytes))
        assertEquals(edited.blocks, imported.blocks)
        assertEquals(0L, imported.revision)
    }

    @Test fun editablePackageImportPreservesBlockOrderVectorIdentitySizeAndMaterialHashes() {
        var note = NoteDocument.create()
        val photoBytes = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(11, 7, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.GREEN)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
        }.toByteArray()
        val photo = store.importPhoto(note.id, ByteArrayInputStream(photoBytes))
        val firstInk = withInk(
            inkBlock(320f),
            InkData(
                width = 320f,
                height = 240f,
                strokes = listOf(InkStroke(listOf(InkPoint(20f, 30f, 0.4f), InkPoint(120f, 90f, 0.8f)))),
            ),
        )
        val secondInk = withInk(
            inkBlock(480f),
            InkData(width = 480f, height = 300f, strokes = listOf(InkStroke(listOf(InkPoint(10f, 10f))))),
        )
        note = note.withTitle("可编辑材料包").withBlocks(
            listOf(markdownBlock("# 原稿\n"), firstInk, photo, markdownBlock("中间"), secondInk, markdownBlock("结尾"))
        ).nextRevision()
        store.save(note)
        val packageBytes = ByteArrayOutputStream().also { store.exportDocument(note, it) }.toByteArray()
        val importedRoot = temp.newFolder("imported-root")
        val imported = NoteFileStore(importedRoot).importDocument(ByteArrayInputStream(packageBytes))

        assertNotEquals(note.id, imported.id)
        assertEquals(0L, imported.revision)
        assertEquals(note.title, imported.title)
        assertEquals(note.blocks, imported.blocks)
        assertEquals(
            JsonObject(note.source - "id" - "revision"),
            JsonObject(imported.source - "id" - "revision"),
        )
        val importedPhoto = imported.blocks.single { it.string("kind") == "photo" }
        assertArrayEquals(photoBytes, File(importedRoot, "${imported.id}/${NoteFileStore.photoPath(importedPhoto)}").readBytes())
        imported.blocks.filter { it.string("kind") == "ink" }.forEach { block ->
            val png = File(importedRoot, "${imported.id}/${NoteFileStore.inkPath(block)}")
            assertTrue(png.isFile)
            assertArrayEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a),
                png.readBytes().take(8).toByteArray(),
            )
        }
        assertEquals(
            listOf("markdown", "ink", "photo", "markdown", "ink", "markdown"),
            imported.blocks.map { it.string("kind") },
        )
    }

    @Test fun maliciousOrTamperedDocumentsDoNotPublishAPartialNote() {
        val note = NoteDocument.create().withTitle("保留原稿")
        store.save(note)
        val root = temp.newFolder("unsafe-import-root")
        val importedStore = NoteFileStore(root)
        val traversal = buildZip(
            linkedMapOf(
                "note.json" to note.source.toString().toByteArray(),
                "document.md" to store.markdown(note).toByteArray(),
                "../escape.png" to byteArrayOf(1, 2, 3),
            )
        )
        assertThrows(IllegalArgumentException::class.java) {
            importedStore.importDocument(ByteArrayInputStream(traversal))
        }
        assertTrue(importedStore.entries().isEmpty())
        assertFalse(File(root.parentFile, "escape.png").exists())

        val photoBytes = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
        }.toByteArray()
        val photo = store.importPhoto(note.id, ByteArrayInputStream(photoBytes))
        val attached = note.withBlocks(listOf(photo)).nextRevision().also(store::save)
        val exported = ByteArrayOutputStream().also { store.exportDocument(attached, it) }.toByteArray()
        val tampered = unzip(exported).toMutableMap()
        tampered[NoteFileStore.photoPath(photo)] = tampered.getValue(NoteFileStore.photoPath(photo)) + byteArrayOf(1)
        assertThrows(IllegalArgumentException::class.java) {
            importedStore.importDocument(ByteArrayInputStream(buildZip(tampered)))
        }
        assertTrue(importedStore.entries().isEmpty())
        assertEquals("保留原稿", store.read(note.id).title)
    }

    @Test fun staleSaveIsRejectedAndExportOfOldSnapshotDoesNotReplaceNewSource() {
        val old = NoteDocument.create()
        val newer = old.withTitle("新稿").nextRevision()
        store.save(old); store.save(newer)
        assertThrows(IllegalArgumentException::class.java) { store.save(old) }
        store.exportDocument(old, ByteArrayOutputStream())
        assertEquals(newer, store.read(old.id))
    }

    @Test fun interruptedAtomicWriteKeepsLastCompleteDocument() {
        val note = NoteDocument.create()
        store.save(note)
        val atomic = AtomicFile(File(temp.root, "${note.id}/note.json"))
        val stream = atomic.startWrite()
        stream.write("{broken".toByteArray()); stream.close()
        assertEquals(note, store.read(note.id))
    }

    @Test fun damagedManifestRemainsVisibleAndIsNeverReplacedWithBlank() {
        val id = newNoteId()
        val file = File(temp.root, "$id/note.json").apply { parentFile!!.mkdirs(); writeText("broken") }
        assertTrue(store.entries().single().damaged)
        assertEquals("broken", file.readText())
    }

    @Test fun oneDamagedInkCardReadsRecoverablyWhileOtherTextAndMaterialsStayEditable() {
        val first = markdownBlock("可编辑正文")
        val healthyInk = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(20f, 30f))))))
        val damagedInk = withInk(inkBlock(480f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(40f, 50f))))))
        val last = markdownBlock("后段仍可写")
        val note = NoteDocument.create().withBlocks(listOf(first, healthyInk, damagedInk, last))
        store.save(note)
        val damagedPreview = File(temp.root, "${note.id}/${NoteFileStore.inkPath(damagedInk)}")
        val previewBytes = damagedPreview.readBytes()
        val corruptedBlock = JsonObject(damagedInk + ("ink" to JsonPrimitive("broken")))
        val corrupted = note.withBlocks(listOf(first, healthyInk, corruptedBlock, last))
        File(temp.root, "${note.id}/note.json").writeText(corrupted.source.toString())

        val entry = store.entries().single()
        assertFalse("one bad ink payload must not mark the whole note unreadable", entry.damaged)
        assertTrue(entry.degraded)
        assertThrows(IllegalArgumentException::class.java) { store.read(note.id) }
        val recovered = store.readRecoverable(note.id)
        assertEquals(listOf("markdown", "ink", "ink", "markdown"), recovered.blocks.map { it.string("kind") })
        assertEquals(corruptedBlock, recovered.blocks[2])

        val health = store.inspectInkMaterials(recovered)
        assertEquals(InkCardProblem.SourceDamaged, health.getValue(damagedInk.string("id")).problem)
        assertFalse(health.getValue(damagedInk.string("id")).canEdit)
        assertEquals(damagedPreview.canonicalPath, health.getValue(damagedInk.string("id")).previewFile?.canonicalPath)
        assertEquals(
            "a source with no raw geometry must retain the old preview's card size",
            InkCardGeometry(480f, 240f),
            health.getValue(damagedInk.string("id")).geometry,
        )
        assertNull(health.getValue(healthyInk.string("id")).problem)
        assertTrue(health.getValue(healthyInk.string("id")).canEdit)
        assertArrayEquals("a damaged source card must not rewrite its old preview", previewBytes, damagedPreview.readBytes())

        val edited = recovered.replaceBlock(first.string("id")) {
            JsonObject(it + ("text" to JsonPrimitive("其他正文已保存")))
        }.nextRevision()
        store.save(edited)
        val persisted = store.readRecoverable(note.id)
        assertEquals("其他正文已保存", persisted.blocks[0].string("text"))
        assertEquals("the damaged card JSON must be preserved byte-for-byte", corruptedBlock, persisted.blocks[2])
        assertEquals("the same note id must still be the read-back key", note.id, persisted.id)
        assertArrayEquals(previewBytes, damagedPreview.readBytes())
        assertThrows(IllegalArgumentException::class.java) { store.exportDocument(persisted, ByteArrayOutputStream()) }

        val repaired = persisted.withBlocks(listOf(
            persisted.blocks[0], healthyInk, damagedInk, persisted.blocks[3],
        ))
        File(temp.root, "${note.id}/note.json").writeText(repaired.source.toString())
        val unlocked = NoteFileStore(temp.root).inspectInkMaterials(NoteFileStore(temp.root).readRecoverable(note.id))
        assertNull(unlocked.getValue(damagedInk.string("id")).problem)
        assertTrue(unlocked.getValue(damagedInk.string("id")).canEdit)
    }

    @Test fun inkHealthUsesOnlySameCardOldImagesAndRebuildsOnePreviewWithoutTouchingSource() {
        val ink = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(30f, 40f))))))
        val other = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(10f, 10f))))))
        val note = NoteDocument.create().withBlocks(listOf(markdownBlock("正文"), ink, other))
        store.save(note)
        val sourceBefore = note.blocks[1]
        val expected = File(temp.root, "${note.id}/${NoteFileStore.inkPath(ink)}")
        val oldBytes = expected.readBytes()
        val oldDifferentHash = File(temp.root, "${note.id}/${NoteFileStore.inkPreviewPath(ink.string("id"), "b".repeat(64))}")
        oldDifferentHash.writeBytes(oldBytes)
        expected.delete()

        val mismatch = store.inspectInkMaterials(store.readRecoverable(note.id)).getValue(ink.string("id"))
        assertEquals(InkCardProblem.PairMismatch, mismatch.problem)
        assertFalse("a mismatched old image must remain read-only until verified", mismatch.canEdit)
        assertEquals("b".repeat(64), mismatch.recoveredHash)
        assertEquals(oldDifferentHash.canonicalPath, mismatch.previewFile?.canonicalPath)
        assertFalse("a pair mismatch must not silently regenerate the current preview", expected.exists())
        assertEquals(sourceBefore, store.readRecoverable(note.id).blocks[1])
        assertEquals(oldBytes.size, oldDifferentHash.readBytes().size)

        val rebuilt = store.rebuildInkPreview(note.id, sourceBefore)
        assertTrue(rebuilt.isFile)
        assertNotEquals(oldDifferentHash.canonicalPath, rebuilt.canonicalPath)
        assertEquals("rebuild keeps the same card id and source-derived preview name",
            NoteFileStore.inkPath(sourceBefore), "assets/${rebuilt.name}")
        val healthy = store.inspectInkMaterials(store.readRecoverable(note.id)).getValue(ink.string("id"))
        assertNull(healthy.problem)
        assertTrue(healthy.canEdit)
        assertEquals(sourceBefore, store.readRecoverable(note.id).blocks[1])
        assertTrue("older preview bytes for the same card stay preserved", oldDifferentHash.isFile)
    }

    @Test fun inkWithoutSourceOrSameCardPreviewReportsAnInPlacePlaceholder() {
        val ink = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(30f, 40f))))))
        val note = NoteDocument.create().withBlocks(listOf(markdownBlock("其他正文"), ink))
        store.save(note)
        File(temp.root, "${note.id}/assets").listFiles().orEmpty().forEach { it.delete() }
        val corruptedBlock = JsonObject(ink + ("ink" to buildJsonObject { put("width", 1) }))
        val corrupted = note.withBlocks(listOf(note.blocks[0], corruptedBlock))
        File(temp.root, "${note.id}/note.json").writeText(corrupted.source.toString())

        val recovered = store.readRecoverable(note.id)
        val health = store.inspectInkMaterials(recovered).getValue(ink.string("id"))
        assertEquals(InkCardProblem.Unavailable, health.problem)
        assertFalse(health.canEdit)
        assertNull(health.previewFile)
        assertEquals(corruptedBlock, store.readRecoverable(note.id).blocks[1])
        val edited = recovered.replaceBlock(note.blocks[0].string("id")) {
            JsonObject(it + ("text" to JsonPrimitive("其他正文仍可保存")))
        }.nextRevision()
        store.save(edited)
        assertEquals("其他正文仍可保存", store.readRecoverable(note.id).blocks[0].string("text"))
        assertEquals(corruptedBlock, store.readRecoverable(note.id).blocks[1])
    }

    @Test fun damagedInkCardsKeepTheirRawGeometryOrderAndRetryOnlyTheSameCard() {
        val first = withInk(
            inkBlock(180f),
            InkData(width = 180f, height = 240f, strokes = listOf(InkStroke(listOf(InkPoint(20f, 30f))))),
        )
        val second = withInk(
            inkBlock(600f),
            InkData(width = 600f, height = 300f, strokes = listOf(InkStroke(listOf(InkPoint(40f, 60f))))),
        )
        val middle = markdownBlock("中间正文")
        val note = NoteDocument.create().withBlocks(listOf(markdownBlock("前段"), first, middle, second, markdownBlock("末段")))
        store.save(note)
        File(temp.root, "${note.id}/assets").listFiles().orEmpty().forEach { check(it.delete()) }
        val brokenFirst = JsonObject(first + ("ink" to buildJsonObject {
            put("width", 180); put("height", 240); put("strokes", JsonPrimitive("broken"))
        }))
        val brokenSecond = JsonObject(second + ("ink" to buildJsonObject {
            put("width", 600); put("height", 300); put("strokes", JsonPrimitive("broken"))
        }))
        val corrupted = note.withBlocks(listOf(note.blocks[0], brokenFirst, middle, brokenSecond, note.blocks[4]))
        File(temp.root, "${note.id}/note.json").writeText(corrupted.source.toString())

        val recovered = store.readRecoverable(note.id)
        val health = store.inspectInkMaterials(recovered)
        assertEquals(InkCardProblem.Unavailable, health.getValue(first.string("id")).problem)
        assertEquals(InkCardProblem.Unavailable, health.getValue(second.string("id")).problem)
        assertEquals(InkCardGeometry(180f, 240f), health.getValue(first.string("id")).geometry)
        assertEquals(InkCardGeometry(600f, 300f), health.getValue(second.string("id")).geometry)
        assertEquals(
            "the damaged cards must keep their original positions",
            listOf(first.string("id"), middle.string("id"), second.string("id")),
            listOf(recovered.blocks[1].string("id"), recovered.blocks[2].string("id"), recovered.blocks[3].string("id")),
        )

        val repaired = recovered.withBlocks(
            recovered.blocks.map { if (it.string("id") == first.string("id")) first else it },
        )
        File(temp.root, "${note.id}/note.json").writeText(repaired.source.toString())
        val unlocked = store.inspectInkMaterials(store.readRecoverable(note.id))
        assertNull("retrying with a valid same-card source must unlock it", unlocked.getValue(first.string("id")).problem)
        assertTrue(unlocked.getValue(first.string("id")).canEdit)
        assertEquals(InkCardGeometry(180f, 240f), unlocked.getValue(first.string("id")).geometry)
        assertEquals(
            "the other damaged card must stay unavailable in place",
            InkCardProblem.Unavailable,
            unlocked.getValue(second.string("id")).problem,
        )
        assertEquals(InkCardGeometry(600f, 300f), unlocked.getValue(second.string("id")).geometry)
    }

    @Test fun damagedInkWithNoSourceOrPreviewGeometryUsesNoSyntheticSize() {
        val broken = buildJsonObject {
            put("id", newNoteId()); put("kind", "ink"); put("ink", JsonPrimitive("broken"))
        }
        val note = NoteDocument.create().withBlocks(listOf(markdownBlock("正文"), broken))
        store.save(note)
        val health = store.inspectInkMaterials(store.readRecoverable(note.id)).getValue(broken.string("id"))
        assertEquals(InkCardProblem.Unavailable, health.problem)
        assertNull("a historical card with no geometry must use the generic fallback", health.geometry)
    }

    @Test fun previewRebuildFailureStaysEditableAndCanBeRetriedFromTheSameSource() {
        val ink = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(30f, 40f))))))
        val note = NoteDocument.create().withBlocks(listOf(markdownBlock("正文"), ink))
        store.save(note)
        val assets = File(temp.root, "${note.id}/assets")
        check(assets.deleteRecursively())
        assets.writeText("preview rebuild target is blocked")

        val failed = store.inspectInkMaterials(store.readRecoverable(note.id)).getValue(ink.string("id"))
        assertEquals(InkCardProblem.PreviewDamaged, failed.problem)
        assertTrue("the valid source must remain editable after a preview failure", failed.canEdit)
        assertTrue(failed.sourceAvailable)
        assertNull(failed.previewFile)

        check(assets.delete())
        check(assets.mkdirs())
        val rebuilt = store.inspectInkMaterials(store.readRecoverable(note.id)).getValue(ink.string("id"))
        assertNull(rebuilt.problem)
        assertTrue(rebuilt.canEdit)
        assertTrue(rebuilt.previewFile!!.isFile)
        assertEquals(ink, store.readRecoverable(note.id).blocks[1])
    }

    @Test fun unsavedInkCardIsEditableButNeverWritesItsPreviewDuringInspection() {
        val ink = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(30f, 40f))))))
        val note = NoteDocument.create().withBlocks(listOf(markdownBlock("正文"), ink))
        val preview = File(temp.root, "${note.id}/${NoteFileStore.inkPath(ink)}")

        val health = store.inspectInkMaterials(note).getValue(ink.string("id"))
        assertEquals(InkCardProblem.PreviewDamaged, health.problem)
        assertTrue("a valid unsaved source must stay editable", health.canEdit)
        assertFalse("inspection must not race the pending save by writing a preview", preview.exists())

        store.save(note)
        assertTrue(preview.isFile)
        assertNull(store.inspectInkMaterials(store.readRecoverable(note.id)).getValue(ink.string("id")).problem)
    }

    @Test fun missingPhotoBlocksCompleteExportAndOriginalAssociationIsRetained() {
        val block = buildJsonObject { put("id", newNoteId()); put("kind", "photo"); put("assetId", newNoteId()) }
        val note = NoteDocument.create().withBlocks(listOf(block))
        store.save(note)
        assertThrows(IllegalArgumentException::class.java) { store.exportDocument(note, ByteArrayOutputStream()) }
        assertEquals(block, store.read(note.id).blocks.single())
    }

    @Test fun unknownExtensionIsPreservedButCannotBeFalselyExportedAsComplete() {
        val block = buildJsonObject { put("id", newNoteId()); put("kind", "future"); put("material", "opaque-reference") }
        val note = NoteDocument.create().withBlocks(listOf(block))
        store.save(note)
        assertEquals(note, store.read(note.id))
        assertThrows(IllegalArgumentException::class.java) { store.exportDocument(note, ByteArrayOutputStream()) }
    }

    @Test fun invalidPhotoDoesNotMutateDocumentOrPublishPlaceholder() {
        val note = NoteDocument.create()
        store.save(note)
        assertThrows(IllegalArgumentException::class.java) { store.importPhoto(note.id, ByteArrayInputStream("not an image".toByteArray())) }
        assertEquals(note, store.read(note.id))
        assertThrows(IllegalArgumentException::class.java) { store.photoFile(note.id, "../../private") }
    }

    @Test fun privateCameraProviderCannotExposeNotesAudioOrDiagnosticFiles() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val authority = "${app.packageName}.note-camera"
        val uri = FileProvider.getUriForFile(app, authority, File(app.cacheDir, "note-camera/${newNoteId()}.jpg"))
        assertEquals("content", uri.scheme)
        for (file in listOf(File(app.noBackupFilesDir, "notes/raw.json"), File(app.noBackupFilesDir, "recordings/raw.wav"), File(app.filesDir, "diagnostics/exports/private.zip"))) {
            assertThrows(IllegalArgumentException::class.java) { FileProvider.getUriForFile(app, authority, file) }
        }
        val provider = app.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
        assertFalse(provider.exported); assertTrue(provider.grantUriPermissions)
    }

    @Test fun recordingOwnershipSurvivesColdRecoveryAndDoesNotMigrateToNewNote() {
        val noteId = newNoteId()
        val recordingStore = RecordingFileStore(temp.newFolder())
        val engine = RecordingEngine(recordingStore, noteId = noteId)
        engine.append(shortArrayOf(100, 200), 2)
        val recovered = recordingStore.archives(recover = true).single().session!!
        assertEquals(noteId, recovered.noteId)
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertNotEquals(newNoteId(), recovered.noteId)
        engine.finish(null)
    }

    @Test fun backgroundSaverPersistsLatestRevisionWithoutStartingAnyService() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        repeat(30) { n -> repository.update(id) { it.withTitle("修订 $n") } }
        withTimeout(10_000) { repository.state.first { it.savedRevisions[id] == it.documents[id]?.revision } }
        val saved = NoteFileStore(File(app.noBackupFilesDir, "notes")).read(id)
        assertEquals("修订 29", saved.title)
        assertEquals(30L, saved.revision)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun repositorySavesSandwichedInkAndReadsBackTheSameOrderById() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        val ink = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(30f, 40f))))))
        repository.update(id) {
            it.withBlocks(listOf(markdownBlock("前段"), ink, markdownBlock("后段"))).nextRevision()
        }
        withTimeout(10_000) { repository.state.first { it.savedRevisions[id] == it.documents[id]?.revision } }

        val saved = NoteFileStore(File(app.noBackupFilesDir, "notes")).read(id)
        assertEquals(id, saved.id)
        assertEquals(listOf("markdown", "ink", "markdown"), saved.blocks.map { it.string("kind") })
        assertEquals("前段", saved.blocks[0].string("text"))
        assertEquals(ink, saved.blocks[1])
        assertEquals("后段", saved.blocks[2].string("text"))
    }

    @Test fun coldPhotoResultWaitsForDocumentLoadRatherThanReportingAnUntrackedInsert() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repository = NoteRepository(app)
        assertThrows(IllegalStateException::class.java) { repository.update(newNoteId()) { it } }
        val note = NoteDocument.create()
        NoteFileStore(File(app.noBackupFilesDir, "notes")).save(note)
        val bytes = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output); bitmap.recycle()
        }.toByteArray()
        assertFalse(repository.state.value.loaded)
        repository.insertPhoto(note.id, NoteInsertion(note.blocks.single().string("id"), 0)) { ByteArrayInputStream(bytes) }
        withTimeout(10_000) { repository.state.first { it.savedRevisions[note.id] == it.documents[note.id]?.revision } }
        assertEquals("photo", NoteFileStore(File(app.noBackupFilesDir, "notes")).read(note.id).blocks[1].string("kind"))
    }

    @Test fun changedPhotoBytesBlockCompleteExportEvenWhenFileStillExists() {
        val note = NoteDocument.create()
        val bytes = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output); bitmap.recycle()
        }.toByteArray()
        val photo = store.importPhoto(note.id, ByteArrayInputStream(bytes))
        val attached = note.withBlocks(listOf(photo))
        store.save(attached)
        store.photoFile(note.id, photo.string("assetId")).appendText("tampered")
        assertThrows(IllegalArgumentException::class.java) { store.exportDocument(attached, ByteArrayOutputStream()) }
        assertEquals(attached, store.read(note.id))
    }

    @Test fun failedImportQuarantineIsBoundedWithoutDeletingPublishedNotes() {
        val note = NoteDocument.create().withTitle("不能回收的已保存笔记")
        store.save(note)

        repeat(NoteFileStore.MAX_QUARANTINE_ENTRIES + 2) {
            assertThrows(IllegalArgumentException::class.java) {
                store.importDocument(ByteArrayInputStream(byteArrayOf(1, 2, 3)))
            }
        }

        val summary = store.importQuarantineSummary()
        assertTrue(summary.retainedCount <= NoteFileStore.MAX_QUARANTINE_ENTRIES)
        assertTrue(summary.retainedBytes <= NoteFileStore.MAX_QUARANTINE_BYTES)
        assertEquals(note, store.read(note.id))
        assertTrue(File(temp.root, ".import-staging").listFiles().orEmpty().isEmpty())
    }

    private fun buildZip(files: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { output ->
        java.util.zip.ZipOutputStream(output).use { zip ->
            files.forEach { (name, bytes) ->
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val files = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                files[entry.name] = zip.readBytes()
            }
        }
        return files
    }

    private fun resource(path: String): String =
        checkNotNull(javaClass.classLoader!!.getResourceAsStream(path)) { "Missing test resource: $path" }
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
}
