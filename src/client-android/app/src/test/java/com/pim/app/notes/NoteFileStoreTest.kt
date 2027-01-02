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

    @Test fun persistedMaterialDeletionRejectsTraversalBeforeTouchingTheNoteDirectory() {
        val note = NoteDocument.create()
        store.save(note)

        assertThrows(IllegalArgumentException::class.java) {
            store.deletePersistedMaterial(
                note,
                "assets/..",
                serverVersionId = "server-version",
                expectedSha256 = "a".repeat(64),
                expectedSizeBytes = 1,
            )
        }

        assertEquals(note, store.read(note.id))
        assertTrue(File(temp.root, note.id).isDirectory)
        assertTrue(File(temp.root, note.id + "/note.json").isFile)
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

    @Test fun cloudRestorePreservesOrphanedAtomicBackupInsteadOfReplacingTheNoteDirectory() {
        val note = NoteDocument.create()
        store.save(note)
        store.deletePersistedMaterial(note, "note.json", serverVersionId = "server-version")
        val backup = File(temp.root, "${note.id}/note.json.bak").apply {
            writeText("unverified backup bytes")
        }

        assertFalse(store.isCloudOnly(note.id))
        assertThrows(IllegalArgumentException::class.java) {
            store.installCloudDocument(note.withTitle("云端恢复版本").nextRevision(), emptyMap())
        }
        assertEquals("unverified backup bytes", backup.readText())
    }

    @Test fun cloudRestorePreservesMaterialLeftByAnEarlierPartialCleanup() {
        val note = NoteDocument.create()
        store.save(note)
        store.deletePersistedMaterial(note, "note.json", serverVersionId = "server-version")
        val remainingMaterial = File(temp.root, "${note.id}/assets/retained-after-failure.bin").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(4, 8, 15, 16, 23, 42))
        }

        assertFalse(store.isCloudOnly(note.id))
        assertThrows(IllegalArgumentException::class.java) {
            store.installCloudDocument(note.withTitle("云端恢复版本").nextRevision(), emptyMap())
        }
        assertArrayEquals(byteArrayOf(4, 8, 15, 16, 23, 42), remainingMaterial.readBytes())
    }

    @Test fun interruptedCloudRestoreRecoversThePreviousCloudOnlyIndexBeforeShowingRows() {
        val note = NoteDocument.create()
        store.save(note)
        store.deletePersistedMaterial(note, "note.json", serverVersionId = "server-version")
        val noteDirectory = File(temp.root, note.id)
        val backup = File(temp.root, ".cloud-staging/${note.id}.previous")
        assertTrue(backup.parentFile!!.mkdirs() || backup.parentFile!!.isDirectory)
        assertTrue(noteDirectory.renameTo(backup))

        val row = store.entries().single()

        assertEquals(note.id, row.id)
        assertTrue(row.cloudOnly)
        assertTrue(noteDirectory.isDirectory)
        assertFalse(backup.exists())
    }

    @Test fun pendingCloudRestoreCanBeRetriedAfterItsBackupWasRecovered() {
        val note = NoteDocument.create()
        store.save(note)
        store.deletePersistedMaterial(note, "note.json", serverVersionId = "server-version")
        val backup = File(temp.root, ".cloud-staging/${note.id}.previous")
        assertTrue(backup.parentFile!!.mkdirs() || backup.parentFile!!.isDirectory)
        assertTrue(File(temp.root, note.id).renameTo(backup))

        val restored = note.withTitle("云端恢复版本").nextRevision()
        val restoredDirectory = File(temp.root, note.id).apply { assertTrue(mkdirs()) }
        restoredDirectory.resolve("note.json").writeText(restored.source.toString())
        restoredDirectory.resolve(".cloud-restore-pending")
            .writeText("${restored.id}:${materialDigest(restored.source.toString())}")

        store.ensureCloudDocumentCanBeInstalled(note.id)
        assertFalse(backup.exists())
        assertTrue(restoredDirectory.resolve(".cloud-restore-pending").isFile)
        store.installCloudDocument(restored, emptyMap(), allowDeferredAssets = true)

        assertEquals(restored, store.read(note.id))
        assertFalse(restoredDirectory.resolve(".cloud-restore-pending").exists())
    }

    @Test fun cloudOnlyIndexesRejectDifferentAtomicCopiesWithoutPromotingTheBackup() {
        val note = NoteDocument.create()
        val primaryIndex = "{\"version\":1}".toByteArray()
        store.writeCloudOnlyIndex(note, newNoteId(), primaryIndex)
        val indexFile = File(temp.root, "${note.id}/cloud-material-index.json")
        val backup = File(indexFile.path + ".bak")
        val backupIndex = "{\"version\":2}".toByteArray()
        backup.writeBytes(backupIndex)

        assertThrows(java.io.IOException::class.java) { store.readCloudMaterialIndex(note.id) }
        assertArrayEquals(primaryIndex, indexFile.readBytes())
        assertArrayEquals(backupIndex, backup.readBytes())
    }

    @Test fun cloudOnlyLocalIndexRejectsDifferentAtomicCopiesAndKeepsTheRowDamaged() {
        val note = NoteDocument.create()
        store.writeCloudOnlyIndex(note, newNoteId(), byteArrayOf())
        val indexFile = File(temp.root, "${note.id}/local-index.json")
        val primaryIndex = indexFile.readBytes()
        val backup = File(indexFile.path + ".bak")
        val backupIndex = primaryIndex + byteArrayOf(' '.code.toByte())
        backup.writeBytes(backupIndex)

        val row = store.entries().single()

        assertTrue(row.damaged)
        assertArrayEquals(primaryIndex, indexFile.readBytes())
        assertArrayEquals(backupIndex, backup.readBytes())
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

    @Test fun l11DocumentPackagePngKeepsWhitePaperAndSavedStrokeColors() {
        val colors = listOf(INK_COLOR_INK, INK_COLOR_RED, INK_COLOR_BLUE, INK_COLOR_GREEN)
        val ink = InkData(
            width = 320f,
            height = 240f,
            strokes = colors.mapIndexed { index, color ->
                InkStroke(
                    points = listOf(
                        InkPoint(40f, 40f + index * 50f),
                        InkPoint(280f, 40f + index * 50f),
                    ),
                    width = INK_WIDTH_COARSE,
                    color = color,
                    id = newNoteId(),
                )
            },
        )
        val inkJson = withInk(inkBlock(320f), ink)
        val note = NoteDocument.create()
            .withBlocks(listOf(markdownBlock("L11 PNG 导出读回"), inkJson))
            .nextRevision()

        store.save(note)
        val packageBytes = ByteArrayOutputStream().also { store.exportDocument(note, it) }.toByteArray()
        val files = unzip(packageBytes)
        val exported = NoteDocument.decode(files.getValue("note.json").toString(Charsets.UTF_8))
        val exportedInk = inkOf(exported.blocks.single { it.string("kind") == "ink" })
        assertEquals(colors, exportedInk.strokes.map { it.color })

        val png = files.getValue(NoteFileStore.inkPath(inkJson))
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
        try {
            assertEquals(320, bitmap.width)
            assertEquals(240, bitmap.height)
            listOf(1 to 1, 318 to 1, 1 to 238, 318 to 238).forEach { (x, y) ->
                assertEquals(
                    "exported PNG paper at $x,$y must stay white",
                    android.graphics.Color.WHITE,
                    bitmap.getPixel(x, y),
                )
            }
            colors.forEachIndexed { index, color ->
                assertEquals(
                    "exported PNG stroke $index",
                    android.graphics.Color.parseColor(color),
                    bitmap.getPixel(160, 40 + index * 50),
                )
            }
        } finally {
            bitmap.recycle()
        }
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
