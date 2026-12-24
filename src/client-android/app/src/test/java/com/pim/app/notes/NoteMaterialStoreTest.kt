package com.pim.app.notes

import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.workDataOf
import androidx.work.testing.TestListenableWorkerBuilder
import com.pim.app.TestPimApp
import com.pim.app.recording.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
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
class NoteMaterialStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val notes get() = NoteFileStore(File(temp.root, "notes"))
    private val recordings get() = RecordingFileStore(File(temp.root, "recordings"))
    private val store get() = NoteMaterialStore.at(temp.root)
    private fun folder(id: String) = File(temp.root, "note-material-versions/$id")
    private fun blobs() = File(temp.root, "note-material-versions/blobs").listFiles().orEmpty().filter { validMaterialDigest(it.name) }

    @Test fun canonicalMixedMaterialFixtureKeepsStableCollectionOrderIdsHashesAndSizesAfterRead() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val restored = NoteMaterialStore.at(temp.root)
        val snapshot = restored.uploadSnapshot(MixedMaterialFixture.VERSION_ID)
        val photo = fixture.note.blocks.single { it.string("kind") == "photo" }
        val ink = fixture.note.blocks.single { it.string("kind") == "ink" }

        assertEquals(fixture.input, restored.read(MixedMaterialFixture.VERSION_ID))
        assertEquals(fixture.note, restored.read(MixedMaterialFixture.VERSION_ID).document)
        assertEquals(fixture.input.createdAtMillis, MixedMaterialFixture.MATERIAL_CREATED_AT)
        assertEquals(listOf(
            "note.json",
            "document.md",
            NoteFileStore.photoPath(photo),
            NoteFileStore.inkPath(ink),
            "recordings/${MixedMaterialFixture.RECORDING_ID}/manifest.json",
            "recordings/${MixedMaterialFixture.RECORDING_ID}/s0001-c000001.wav",
            "recordings/${MixedMaterialFixture.RECORDING_ID}/s0001-c000002.wav",
        ), snapshot.files.map { it.path })
        assertEquals(listOf(null, null, photo.string("id"), ink.string("id"), MixedMaterialFixture.RECORDING_ID,
            MixedMaterialFixture.RECORDING_ID, MixedMaterialFixture.RECORDING_ID), snapshot.files.map { it.blockId ?: it.recordingId })
        snapshot.files.forEach { file ->
            val bytes = fixture.pinnedBytes(file)
            assertEquals(file.sizeBytes, bytes.size.toLong())
            assertEquals(file.sha256, materialDigest(bytes.inputStream()))
        }
        assertEquals(materialDigest(snapshot.inputJson), fixture.manifest.inputSha256)
        assertEquals(snapshot.files, fixture.manifest.files)
        assertEquals(fixture.input.note.toString(), snapshot.inputJson.let { NoteJson.decodeFromString<NoteMaterialInput>(it).note.toString() })

        val workingDirectory = File(System.getProperty("user.dir"))
        val appDirectory = if (workingDirectory.name == "app") workingDirectory else File(workingDirectory, "app")
        val export = fixture.exportAt(File(appDirectory, "build/interop/mixed-material-v1"))
        assertEquals(snapshot.inputJson, File(export.directory, "input.json").readText())
        assertEquals(snapshot.manifestJson, File(export.directory, "manifest.json").readText())
        snapshot.files.forEach { file ->
            assertArrayEquals(fixture.pinnedBytes(file), File(export.directory, file.path).readBytes())
        }
        println("mixed-material-v1 directory=${export.directory}")
        println("mixed-material-v1 inputSha256=${export.inputSha256} manifestSha256=${export.manifestSha256}")
        export.fileSummary.forEach { println("mixed-material-v1 file=$it") }
    }

    @Test fun completeVersionHasOrderedEditableSourcePhotoMatchingInkAndEverySessionSegmentAndChunk() {
        val note = mixedNote()
        val first = record(note.id, 15, 4, 6)
        val second = record(note.id, 3)
        record(newNoteId(), 12)
        val input = store.create(note, listOf(second, first))
        val manifest = store.prepare(input.id)
        assertEquals(2, store.entries().single().recordingCount)
        assertEquals(4, store.entries().single().segmentCount)
        val audio = manifest.files.filter { it.kind == NoteMaterialKind.AudioChunk }
        assertEquals(first.chunks.size + second.chunks.size, audio.size)
        assertEquals(first.samples + second.samples, audio.sumOf { it.samples!! })
        assertEquals(setOf(first.id, second.id), audio.map { it.recordingId }.toSet())
        val files = export(input.id)
        assertEquals(note, NoteDocument.decode(files.getValue("note.json").toString(Charsets.UTF_8)))
        assertEquals(input, NoteJson.decodeFromString<NoteMaterialInput>(files.getValue("material-version.json").toString(Charsets.UTF_8)))
        manifest.files.forEach { material ->
            val bytes = files.getValue(material.path)
            assertEquals(material.sizeBytes, bytes.size.toLong())
            assertEquals(material.sha256, materialDigest(bytes.inputStream()))
            assertFalse(material.path.startsWith("/")); assertFalse(material.path.contains("..")); assertFalse(material.path.contains(":"))
        }
        assertTrue(files.getValue("document.md").toString(Charsets.UTF_8).contains("**exact**"))
        val ink = note.blocks.single { it.string("kind") == "ink" }
        val png = files.getValue(NoteFileStore.inkPath(ink))
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
        assertEquals(320, bitmap.width); assertEquals(240, bitmap.height); bitmap.recycle()
        val json = files.getValue("materials.json").toString(Charsets.UTF_8)
        assertFalse(json.contains(temp.root.path)); assertFalse(json.contains("content://"))
    }

    @Test fun editingOriginalAndSupplementaryRecordingCannotChangePreparedVersion() {
        val original = mixedNote()
        val first = record(original.id, 8)
        val input = store.create(original, listOf(first))
        store.prepare(input.id)
        val before = export(input.id)
        val newer = original.withTitle("B").withBlocks(original.blocks.map { block ->
            if (block.string("kind") == "ink") withInk(block, inkOf(block).copy(strokes = emptyList())) else block
        }).nextRevision()
        notes.save(newer)
        val second = record(original.id, 9)
        val next = store.create(newer, listOf(first, second))
        store.prepare(next.id)
        val after = export(input.id)
        assertNotEquals(input.id, next.id)
        assertEquals(before.keys, after.keys)
        before.forEach { (path, bytes) -> assertArrayEquals(path, bytes, after.getValue(path)) }
        assertEquals(listOf(first), store.read(input.id).recordings)
        assertEquals(newer, notes.read(original.id))
    }

    @Test fun continuingAnInterruptedRecordingKeepsOneUserRecordingButCountsBothInternalSegments() {
        val note = NoteDocument.create().withTitle("continued").nextRevision().also { notes.save(it) }
        val policy = RecordingPolicy(chunkSamples = 100, segmentSamples = 100, checkpointSamples = 2)
        val first = RecordingEngine(recordings, policy, noteId = note.id)
        first.append(ShortArray(50) { 1 }, 50)
        first.finish(RecordingProblem.Input)
        val id = first.session.id

        val continued = RecordingEngine.reopen(recordings, first.session)
        continued.reopenInterrupted()
        continued.continueAfterInterruption()
        continued.append(ShortArray(40) { 2 }, 40)
        continued.finish()

        val input = store.create(note, listOf(continued.session))
        val entry = store.entries().single { it.id == input.id }
        assertEquals(1, entry.recordingCount)
        assertEquals(2, entry.segmentCount)
        assertEquals(listOf(id), input.recordings.map { it.id })
        assertEquals(listOf(1, 2), input.recordings.single().chunks.map { it.segment }.distinct())
        assertEquals(2, store.prepare(input.id).files.count { it.kind == NoteMaterialKind.AudioChunk })
    }

    @Test fun duplicateTapAndReorderedSessionListReuseSameDurableInputId() {
        val note = mixedNote()
        val first = record(note.id, 6)
        val second = record(note.id, 7)
        val input = store.create(note, listOf(first, second))
        assertEquals(input, store.create(note, listOf(second, first)))
        store.prepare(input.id)
        assertEquals(input, store.create(note, listOf(first, second)))
        assertEquals(1, store.entries().size)
    }

    @Test fun unchangedLargeMaterialsArePinnedOnlyOnceAcrossVersions() {
        val original = mixedNote()
        val audio = record(original.id, 20)
        val first = store.create(original, listOf(audio))
        val firstManifest = store.prepare(first.id)
        val count = blobs().size
        val newer = original.withTitle("New title").nextRevision()
        val second = store.create(newer, listOf(audio))
        val secondManifest = store.prepare(second.id)
        val firstAudio = firstManifest.files.filter { it.kind == NoteMaterialKind.AudioChunk }
        assertEquals(firstAudio, secondManifest.files.filter { it.kind == NoteMaterialKind.AudioChunk })
        assertEquals(count + 1, blobs().size) // Only note.json changed; the Markdown projection is identical.
        assertTrue(blobs().none { it.name.endsWith(".pending") })
    }

    @Test fun readyVersionDoesNotDependOnMutableOriginalPhotoInkCacheOrAudio() {
        val note = mixedNote()
        val audio = record(note.id, 6)
        val input = store.create(note, listOf(audio))
        store.prepare(input.id)
        val expected = export(input.id)
        val photo = note.blocks.single { it.string("kind") == "photo" }
        notes.photoFile(note.id, photo.string("assetId")).writeText("later damage")
        recordings.audioFile(audio.id, audio.chunks.first()).writeText("later damage")
        File(temp.root, "notes/${note.id}/${NoteFileStore.inkPath(note.blocks.single { it.string("kind") == "ink" })}").delete()
        store.prepare(input.id)
        val actual = export(input.id)
        expected.forEach { (path, bytes) -> assertArrayEquals(bytes, actual.getValue(path)) }
    }

    @Test fun incompletePreparationResumesOriginalRequestAfterCancellationAndNewerEdits() {
        val note = mixedNote()
        val audio = record(note.id, 20, 4, 6)
        val input = store.create(note, listOf(audio))
        assertThrows(CancellationException::class.java) {
            store.prepare(input.id) {
                val journal = File(folder(input.id), "files.json")
                if (journal.isFile && NoteJson.decodeFromString<List<NoteMaterialFile>>(readMaterialFile(journal)).size >= 3) throw CancellationException("test cancellation")
            }
        }
        assertFalse(File(folder(input.id), "manifest.json").exists())
        assertEquals(NoteMaterialPhase.Preparing, store.entries().single().phase)
        val newer = note.withTitle("Changed while waiting").nextRevision()
        notes.save(newer)
        record(note.id, 10)
        val restoredStore = NoteMaterialStore.at(temp.root)
        restoredStore.prepare(input.id)
        assertEquals(input, restoredStore.read(input.id))
        assertEquals(note, NoteDocument.decode(export(input.id).getValue("note.json").toString(Charsets.UTF_8)))
        assertEquals(listOf(audio), restoredStore.read(input.id).recordings)
        assertEquals(newer, notes.read(note.id))
    }

    @Test fun missingEarlyOrLateAudioChunkPreventsCompletenessAndRestoringItAllowsSameVersionRetry() {
        val note = mixedNote()
        val audio = record(note.id, 22, 4, 6)
        val input = store.create(note, listOf(audio))
        val last = recordings.audioFile(audio.id, audio.chunks.last())
        val bytes = last.readBytes(); last.delete()
        assertThrows(IllegalArgumentException::class.java) { store.prepare(input.id) }
        store.fail(input.id, NoteMaterialProblem.Incomplete)
        assertEquals(NoteMaterialPhase.Failed, store.entries().single().phase)
        assertFalse(File(folder(input.id), "manifest.json").exists())
        assertThrows(Exception::class.java) { export(input.id) }
        last.writeBytes(bytes)
        store.retry(input.id); store.prepare(input.id)
        assertEquals(NoteMaterialPhase.Ready, store.entries().single().phase)
        assertEquals(input, store.read(input.id))
    }

    @Test fun photoByteMismatchCannotBeRepinnedAsANewOriginalOnRetry() {
        val note = mixedNote()
        val input = store.create(note, emptyList())
        val photo = note.blocks.single { it.string("kind") == "photo" }
        notes.photoFile(note.id, photo.string("assetId")).appendText("tampered")
        repeat(2) { assertThrows(IllegalArgumentException::class.java) { store.prepare(input.id) } }
        assertFalse(File(folder(input.id), "manifest.json").exists())
        assertEquals(input, store.read(input.id))
    }

    @Test fun wavHeaderAndSampleCountMismatchBlockSnapshotWithoutRepairingSource() {
        val note = mixedNote()
        val audio = record(note.id, 10)
        val file = recordings.audioFile(audio.id, audio.chunks.single())
        val original = file.readBytes()
        val mismatched = audio.copy(chunks = audio.chunks.map { it.copy(samples = it.samples + 1) })
        val input = store.create(note, listOf(mismatched))
        assertThrows(IllegalArgumentException::class.java) { store.prepare(input.id) }
        assertArrayEquals(original, file.readBytes())
        assertFalse(File(folder(input.id), "manifest.json").exists())
    }

    @Test fun opusMaterialRegistrationUsesC12ValidationAndKeepsOpusPath() {
        val note = NoteDocument.create().also(notes::save)
        val engine = RecordingEngine(
            recordings,
            format = RecordingFormat.Opus,
            noteId = note.id,
            opusEncoderFactory = { FixedOpusEncoder() },
        )
        engine.append(shortArrayOf(1, 2, 3), 3)
        engine.finish()
        val audio = recordings.audioFile(engine.session.id, engine.session.chunks.single())
        val original = audio.readBytes()
        val input = store.create(note, listOf(engine.session))

        audio.writeBytes(original.copyOf(original.size - 1))
        assertThrows(IllegalArgumentException::class.java) { store.prepare(input.id) }
        audio.writeBytes(original)
        store.retry(input.id)
        val manifest = store.prepare(input.id)

        assertTrue(manifest.files.any { it.path.endsWith(".opus") })
    }

    @Test fun pinnedByteDamageIsDetectedOnExportAndRetryNeverReplacesItFromCurrentSource() {
        val note = mixedNote()
        val input = store.create(note, emptyList())
        val manifest = store.prepare(input.id)
        val pinned = File(temp.root, "note-material-versions/blobs/${manifest.files.first().sha256}")
        pinned.appendText("damaged")
        assertThrows(IllegalArgumentException::class.java) { export(input.id) }
        assertEquals(NoteMaterialPhase.Failed, store.entries().single().phase)
        assertThrows(IllegalArgumentException::class.java) { store.prepare(input.id) }
        assertTrue(pinned.readText().endsWith("damaged"))
        assertEquals(note, store.read(input.id).document)
    }

    @Test fun truncatedCompletenessManifestCannotHideMissingMaterials() {
        val note = mixedNote()
        val input = store.create(note, listOf(record(note.id, 10)))
        val manifest = store.prepare(input.id)
        writeMaterialFile(File(folder(input.id), "manifest.json")) {
            it.write(NoteJson.encodeToString(manifest.copy(files = manifest.files.dropLast(1))).toByteArray())
        }
        assertThrows(IllegalArgumentException::class.java) { export(input.id) }
        assertEquals(NoteMaterialProblem.Unreadable, store.entries().single().problem)
        assertEquals(input, store.read(input.id))
    }

    @Test fun committedManifestRemainsReadyIfProcessEndedBeforeStatusWrite() {
        val note = mixedNote()
        val input = store.create(note, emptyList())
        store.prepare(input.id)
        File(folder(input.id), "status.json").delete()
        assertEquals(NoteMaterialPhase.Ready, NoteMaterialStore.at(temp.root).entries().single().phase)
        assertEquals(note, NoteDocument.decode(export(input.id).getValue("note.json").toString(Charsets.UTF_8)))
    }

    @Test fun corruptRequestRemainsVisibleAndCannotPreventPreparingAnotherExplicitNewVersion() {
        val note = mixedNote()
        val broken = store.create(note, emptyList())
        File(folder(broken.id), "input.json").writeText("broken input, retain me")
        val other = NoteDocument.create()
        notes.save(other)
        val next = store.create(other, emptyList())
        store.prepare(next.id)
        assertEquals("broken input, retain me", File(folder(broken.id), "input.json").readText())
        assertEquals(NoteMaterialProblem.Unreadable, store.entries().single { it.id == broken.id }.problem)
        assertEquals(NoteMaterialPhase.Ready, store.entries().single { it.id == next.id }.phase)
    }

    @Test fun frozenInkRendersFromItsVectorNotLivePreviewCacheAndDoesNotRewriteThatCache() {
        val note = mixedNote()
        val block = note.blocks.single { it.string("kind") == "ink" }
        val cache = File(temp.root, "notes/${note.id}/${NoteFileStore.inkPath(block)}")
        cache.writeText("damaged live preview")
        val input = store.create(note, emptyList())
        store.prepare(input.id)
        val files = export(input.id)
        val bytes = files.getValue(NoteFileStore.inkPath(block))
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertNotNull(bitmap); bitmap.recycle()
        assertEquals("damaged live preview", cache.readText())
        assertEquals(note, store.read(input.id).document)
    }

    @Test fun unsupportedBlocksArePreservedInFixedRequestButNeverReportedComplete() {
        val original = mixedNote()
        val note = original.withBlocks(original.blocks + buildJsonObject { put("id", newNoteId()); put("kind", "future"); put("payload", "opaque") }).nextRevision()
        notes.save(note)
        val input = store.create(note, emptyList())
        assertThrows(IllegalStateException::class.java) { store.prepare(input.id) }
        assertEquals(note, store.read(input.id).document)
        assertFalse(File(folder(input.id), "manifest.json").exists())
    }

    @Test fun activeForeignDamagedOrEmptyRecordingCannotBeFrozenAsComplete() {
        val note = mixedNote()
        val audio = record(note.id, 10)
        val invalid = listOf(audio.copy(phase = RecordingPhase.Recording), audio.copy(phase = RecordingPhase.Paused),
            audio.copy(noteId = newNoteId()), audio.copy(problem = RecordingProblem.Damaged), audio.copy(problem = RecordingProblem.Storage),
            audio.copy(chunks = emptyList()), audio.copy(id = "../../private"), audio.copy(schemaVersion = 99))
        invalid.forEach { session -> assertThrows(IllegalArgumentException::class.java) { store.create(note, listOf(session)) } }
        assertTrue(store.entries().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { store.read("../private") }
    }

    @Test fun recoveredInterruptedAudioCanBePreservedWithoutClaimingUninterruptedRecording() {
        val note = mixedNote()
        val audio = record(note.id, 10).copy(phase = RecordingPhase.Interrupted, problem = RecordingProblem.ProcessEnded)
        val input = store.create(note, listOf(audio))
        store.prepare(input.id)
        val files = export(input.id)
        val restored = NoteJson.decodeFromString<RecordingSession>(files.getValue("recordings/${audio.id}/manifest.json").toString(Charsets.UTF_8))
        assertEquals(RecordingProblem.ProcessEnded, restored.problem)
        assertEquals(RecordingPhase.Interrupted, restored.phase)
    }

    @Test fun syntheticAudioLargerThanLegacyFourMbLimitIsNotTruncatedOrBufferedAsOneAttachment() {
        val note = mixedNote()
        val engine = RecordingEngine(recordings, noteId = note.id)
        val samples = ShortArray(32_000) { (it % 1000).toShort() }
        repeat(80) { engine.append(samples, samples.size) }
        engine.finish()
        val input = store.create(note, listOf(engine.session))
        val manifest = store.prepare(input.id)
        val audio = manifest.files.filter { it.kind == NoteMaterialKind.AudioChunk }
        assertTrue(audio.sumOf { it.sizeBytes } > 4 * 1024 * 1024)
        val files = export(input.id)
        assertEquals(engine.session.samples, audio.sumOf { (files.getValue(it.path).size - 44L) / 2 })
    }

    @Test fun destinationWriteFailureNeverDeletesVersionOrOriginals() {
        val note = mixedNote()
        val input = store.create(note, listOf(record(note.id, 10)))
        val manifest = store.prepare(input.id)
        assertThrows(IOException::class.java) { store.export(input.id, object : java.io.OutputStream() {
            override fun write(b: Int) { throw IOException("synthetic destination full") }
        }) }
        assertEquals(NoteMaterialPhase.Ready, store.entries().single().phase)
        assertEquals(manifest, store.prepare(input.id))
        assertEquals(note, notes.read(note.id))
        assertTrue(export(input.id).containsKey("note.json"))
    }

    @Test fun workerUsesPersistedInputNotCurrentEditorAndDoesNotStartMicrophoneOrNetwork() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<TestPimApp>()
        val appNotes = NoteFileStore(File(app.noBackupFilesDir, "notes"))
        val original = NoteDocument.create().withTitle("Fixed A").nextRevision()
        appNotes.save(original)
        val appStore = NoteMaterialStore.at(app.noBackupFilesDir)
        val input = appStore.create(original, emptyList())
        appNotes.save(original.withTitle("Current B").nextRevision())
        val worker = TestListenableWorkerBuilder<NoteMaterialWorker>(app).setInputData(workDataOf(NoteMaterialWorker.VERSION_ID to input.id)).build()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        val bytes = ByteArrayOutputStream().also { appStore.export(input.id, it) }.toByteArray()
        assertTrue(bytes.isNotEmpty())
        assertEquals(original, appStore.read(input.id).document)
        assertEquals("Current B", appNotes.read(original.id).title)
        assertNull(org.robolectric.Shadows.shadowOf(app).nextStartedService)
    }

    @Test fun unknownDamagedManifestIsReportedWithoutBlockingOtherNotesOrDeletingItsAudio() {
        val app = ApplicationProvider.getApplicationContext<TestPimApp>()
        val id = newNoteId()
        File(app.noBackupFilesDir, "recordings").deleteRecursively()
        File(app.noBackupFilesDir, "recordings/$id/manifest.json").apply { parentFile!!.mkdirs(); writeText("damaged") }
        val repository = RecordingRepository(app)
        val plan = repository.materialPlan(newNoteId())
        assertTrue(plan.included.isEmpty())
        assertTrue(plan.excluded.isEmpty())
        assertEquals(1, plan.unattributableArchives)
        assertTrue(repository.materialSessions(newNoteId()).isEmpty())
        assertEquals("damaged", File(app.noBackupFilesDir, "recordings/$id/manifest.json").readText())
    }

    private fun mixedNote(): NoteDocument {
        val note = NoteDocument.create()
        val photoBytes = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(20, 15, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output); bitmap.recycle()
        }.toByteArray()
        val photo = notes.importPhoto(note.id, photoBytes.inputStream())
        val ink = withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(10f, 20f), InkPoint(80f, 90f))))))
        return note.withBlocks(listOf(markdownBlock("# A\n\n**exact**\n"), photo, ink, markdownBlock("tail\n"))).nextRevision().also { notes.save(it) }
    }

    private fun record(noteId: String, count: Int, chunk: Long = 100, segment: Long = 100): RecordingSession {
        val engine = RecordingEngine(recordings, RecordingPolicy(chunk, segment, 2), noteId = noteId)
        engine.append(ShortArray(count) { (it * 33).toShort() }, count)
        engine.finish()
        return engine.session
    }

    private fun export(id: String): Map<String, ByteArray> {
        val output = ByteArrayOutputStream().also { store.export(id, it) }
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; assertFalse(files.containsKey(entry.name)); files[entry.name] = zip.readBytes() }
        }
        return files
    }

    private class FixedOpusEncoder : C12OpusEncoder {
        override val version: String = "test-material-registration"
        override val sampleRate: Int = C12AudioPolicy.SAMPLE_RATE
        override val channels: Int = C12AudioPolicy.CHANNELS
        override val bitrate: Int = C12AudioPolicy.BITRATE
        override val preSkip48k: Long = 312
        private var encodedSamples = 0L

        override fun encode(input: ShortArray, offset: Int, count: Int): List<C12EncodedPacket> {
            require(offset >= 0 && count > 0 && offset + count <= input.size)
            encodedSamples += count
            return listOf(C12EncodedPacket(byteArrayOf(1, 2, 3), preSkip48k + encodedSamples * 3))
        }

        override fun flushPending(): List<C12EncodedPacket> = emptyList()

        override fun finish(): C12OpusFinalization = C12OpusFinalization(
            packets = emptyList(),
            encodedGranulePosition48k = preSkip48k + encodedSamples * 3,
            tailPadding48k = 0,
        )

        override fun close() = Unit
    }
}
