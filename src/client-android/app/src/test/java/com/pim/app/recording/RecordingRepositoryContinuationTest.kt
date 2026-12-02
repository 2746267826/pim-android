package com.pim.app.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.notes.NoteDocument
import com.pim.app.notes.NoteFileStore
import com.pim.app.notes.NoteMaterialPhase
import com.pim.app.notes.NoteMaterialStore
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class RecordingRepositoryContinuationTest {
    private lateinit var app: Application
    private lateinit var root: File

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        root = File(app.noBackupFilesDir, "recordings")
        root.deleteRecursively()
        File(app.noBackupFilesDir, "notes").deleteRecursively()
        File(app.noBackupFilesDir, "note-material-versions").deleteRecursively()
    }

    @After fun tearDown() {
        root.deleteRecursively()
        File(app.noBackupFilesDir, "notes").deleteRecursively()
        File(app.noBackupFilesDir, "note-material-versions").deleteRecursively()
    }

    @Test fun manualContinueReusesTheUserRecordingAndAppendsAnInternalSegment() {
        val noteId = newId()
        val original = interrupted(noteId, samples = 800)
        val repository = RecordingRepository(app)
        repository.initialize()

        repository.prepareContinue(original.id, noteId)
        val prepared = repository.state.value.session!!
        assertEquals(original.id, prepared.id)
        assertEquals(original.createdAtMillis, prepared.createdAtMillis)
        assertEquals(noteId, prepared.noteId)
        assertEquals(RecordingPhase.Interrupted, prepared.phase)
        assertTrue(repository.state.value.preparing)

        repository.continueAfterInterruption()
        assertEquals(RecordingPhase.Recording, repository.state.value.session!!.phase)
        assertEquals(2, repository.state.value.session!!.currentSegment)
        repository.append(ShortArray(400) { 1 }, 400)
        repository.finish()

        val saved = repository.state.value.session!!
        assertEquals(original.id, saved.id)
        assertEquals(RecordingPhase.Completed, saved.phase)
        assertEquals(listOf(1, 2), saved.chunks.map { it.segment }.distinct())
        assertEquals(1200L, saved.samples)
        val material = repository.materialSessions(noteId)
        assertEquals(1, material.size)
        assertEquals(original.id, material.single().id)
        assertEquals(listOf(1, 2), material.single().chunks.map { it.segment }.distinct())
        assertEquals(1, root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun manualStopThenANewRecordingOnTheSameNoteKeepsTwoIndependentUserRecordings() {
        val noteId = newId()
        val repository = RecordingRepository(app)
        repository.initialize()

        repository.start(noteId)
        repository.append(ShortArray(800) { 1 }, 800)
        repository.finish()
        val first = requireNotNull(repository.state.value.session)
        assertEquals(RecordingPhase.Completed, first.phase)
        assertEquals(noteId, first.noteId)
        assertEquals(800L, first.samples)

        Thread.sleep(2)
        repository.start(noteId)
        val secondActive = requireNotNull(repository.state.value.session)
        assertNotEquals(first.id, secondActive.id)
        assertEquals(noteId, secondActive.noteId)
        repository.append(ShortArray(400) { 2 }, 400)
        repository.finish()
        val second = requireNotNull(repository.state.value.session)
        assertEquals(RecordingPhase.Completed, second.phase)
        assertEquals(noteId, second.noteId)
        assertEquals(400L, second.samples)
        assertEquals(1, second.chunks.map { it.segment }.distinct().size)

        val material = repository.materialSessions(noteId)
        assertEquals(listOf(first.id, second.id), material.map { it.id })
        assertEquals(listOf(800L, 400L), material.map { it.samples })
        assertEquals(listOf(1), material[0].chunks.map { it.segment }.distinct())
        assertEquals(listOf(1), material[1].chunks.map { it.segment }.distinct())
        assertEquals(listOf(first.id, second.id), repository.materialPlan(noteId).included.map { it.id })
        assertEquals(2, root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun zeroSampleManualStopIsNotAnInterruptedContinuableRecording() {
        val noteId = newId()
        val repository = RecordingRepository(app)
        repository.initialize()

        repository.start(noteId)
        repository.finish()

        val empty = requireNotNull(repository.state.value.session)
        assertEquals(noteId, empty.noteId)
        assertEquals(0L, empty.samples)
        assertEquals(RecordingPhase.Interrupted, empty.phase)
        assertEquals(RecordingProblem.Empty, empty.problem)
        assertFalse(empty.canContinue)
        assertFalse(empty.materializable)
        assertTrue(empty.chunks.isEmpty())
        assertTrue(File(root, empty.id).isDirectory)

        val plan = repository.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(empty.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)
        assertTrue(repository.materialSessions(noteId).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { repository.prepareContinue(empty.id, noteId) }
    }

    @Test fun failedManualContinueLeavesTheInterruptedIdentityAndAudioUntouched() {
        val noteId = newId()
        val original = interrupted(noteId, samples = 800)
        val store = RecordingFileStore(root)
        val audio = store.audioFile(original.id, original.chunks.single())
        val beforeAudio = audio.readBytes()
        val beforeChunks = original.chunks
        val repository = RecordingRepository(app)
        repository.initialize()

        repository.prepareContinue(original.id, noteId)
        repository.finish(RecordingProblem.Storage)

        val failed = repository.state.value.session!!
        assertEquals(original.id, failed.id)
        assertEquals(RecordingPhase.Interrupted, failed.phase)
        assertEquals(RecordingProblem.Storage, failed.problem)
        assertEquals(beforeChunks, failed.chunks)
        assertFalse(repository.state.value.active)
        assertFalse(repository.state.value.preparing)
        assertEquals(1, root.listFiles().orEmpty().count { it.isDirectory })
        val plan = repository.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(original.id), plan.excluded.map { it.id })
        assertEquals(original.chunks.single().samples, plan.excluded.single().samples)
        assertTrue(File(root, "${original.id}/manifest.json").isFile)
        assertArrayEquals(beforeAudio, audio.readBytes())
    }

    @Test fun completedOrMissingSessionsCannotBeContinuedOrCreateANewRecording() {
        val noteId = newId()
        val completed = RecordingEngine(RecordingFileStore(root), noteId = noteId).apply {
            append(ShortArray(10) { 1 }, 10)
            finish()
        }.session
        assertEquals(RecordingPhase.Completed, completed.phase)
        val directoryCount = root.listFiles().orEmpty().count { it.isDirectory }
        val repository = RecordingRepository(app)
        repository.initialize()

        assertThrows(IllegalArgumentException::class.java) {
            repository.prepareContinue(completed.id, noteId)
        }
        assertThrows(IllegalArgumentException::class.java) {
            repository.prepareContinue(newId(), noteId)
        }
        assertFalse(repository.state.value.preparing)
        assertEquals(directoryCount, root.listFiles().orEmpty().count { it.isDirectory })
        assertEquals(completed.id, repository.materialSessions(noteId).single().id)
    }

    @Test fun continuingBeforeAnySampleDoesNotInventAnEmptyInternalSegment() {
        val noteId = newId()
        val original = interrupted(noteId, samples = 0)
        val repository = RecordingRepository(app)
        repository.initialize()

        repository.prepareContinue(original.id, noteId)
        repository.continueAfterInterruption()
        assertEquals(1, repository.state.value.session!!.currentSegment)
        assertTrue(repository.state.value.session!!.chunks.isEmpty())
        repository.append(shortArrayOf(7), 1)
        repository.finish()
        assertEquals(listOf(1), repository.state.value.session!!.chunks.map { it.segment }.distinct())
    }

    @Test fun emptyAndStorageFailuresStayDiagnosableButDoNotBlockLaterRecordingMaterial() {
        val noteId = newId()
        val empty = RecordingEngine(RecordingFileStore(root), noteId = noteId).apply { finish() }.session
        assertEquals(RecordingProblem.Empty, empty.problem)
        val storage = interrupted(noteId, samples = 200, problem = RecordingProblem.Storage)
        val normal = RecordingEngine(RecordingFileStore(root), noteId = noteId).apply {
            append(ShortArray(400) { 1 }, 400)
            finish()
        }.session
        val repository = RecordingRepository(app)
        repository.initialize()

        val plan = repository.materialPlan(noteId)

        assertEquals(listOf(normal.id), plan.included.map { it.id })
        assertEquals(setOf(empty.id, storage.id), plan.excluded.map { it.id }.toSet())
        assertEquals(2, plan.skippedRecordings)
        assertEquals(0, plan.unattributableArchives)
        assertEquals(listOf(normal.id), repository.materialSessions(noteId).map { it.id })
        assertEquals(3, root.listFiles().orEmpty().count { it.isDirectory })
        assertTrue(File(root, "${empty.id}/manifest.json").isFile)
        assertTrue(File(root, "${storage.id}/manifest.json").isFile)
    }

    @Test fun failedSessionStillAllowsAValidFinishAndASupplementCreatesANewVersion() {
        val noteId = newId()
        val notes = NoteFileStore(File(app.noBackupFilesDir, "notes"))
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val note = NoteDocument.create().withTitle("失败录音后补录").nextRevision().also { notes.save(it) }
        val failed = interrupted(note.id, samples = 0)
        val repository = RecordingRepository(app)
        repository.initialize()

        val firstPlan = repository.materialPlan(note.id)
        assertEquals(listOf(failed.id), firstPlan.excluded.map { it.id })
        assertTrue(firstPlan.included.isEmpty())
        val first = materials.create(note, firstPlan.included)
        materials.prepare(first.id)
        assertEquals(NoteMaterialPhase.Ready, materials.entries().single { it.id == first.id }.phase)

        val supplement = RecordingEngine(RecordingFileStore(root), noteId = note.id).apply {
            append(ShortArray(320) { 2 }, 320)
            finish()
        }.session
        val newer = note.withTitle("失败录音后补录（新材料）").nextRevision().also { notes.save(it) }
        val secondPlan = repository.materialPlan(note.id)
        assertEquals(listOf(supplement.id), secondPlan.included.map { it.id })
        assertEquals(listOf(failed.id), secondPlan.excluded.map { it.id })
        val second = materials.create(newer, secondPlan.included)
        materials.prepare(second.id)

        assertEquals(0, materials.entries().single { it.id == first.id }.recordingCount)
        assertEquals(1, materials.entries().single { it.id == second.id }.recordingCount)
        assertEquals(NoteMaterialPhase.Ready, materials.entries().single { it.id == second.id }.phase)
        assertTrue(materials.read(first.id).recordings.isEmpty())
        assertEquals(listOf(supplement.id), materials.read(second.id).recordings.map { it.id })
        assertEquals(listOf(1), materials.read(second.id).recordings.single().chunks.map { it.segment }.distinct())
    }

    @Test fun staleActiveArchiveLeftByFailedFinalizationIsExcludedWithoutPermanentBlocking() {
        val noteId = newId()
        val repository = RecordingRepository(app)
        repository.initialize()
        val engine = RecordingEngine(RecordingFileStore(root), noteId = noteId)
        engine.append(ShortArray(400) { 1 }, 400)
        engine.finish()
        // Simulate a manifest whose final phase write failed: the audio is on disk, but the last
        // durable manifest still claims the session is Recording.
        RecordingFileStore(root).save(engine.session.copy(phase = RecordingPhase.Recording, problem = null))

        val plan = repository.materialPlan(noteId)

        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(engine.session.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)
        assertTrue(File(root, "${engine.session.id}/manifest.json").isFile)
        assertTrue(repository.materialSessions(noteId).isEmpty())
    }

    private fun interrupted(
        noteId: String,
        samples: Int,
        problem: RecordingProblem = RecordingProblem.Input,
    ): RecordingSession {
        val engine = RecordingEngine(RecordingFileStore(root), noteId = noteId)
        if (samples > 0) engine.append(ShortArray(samples) { 1 }, samples)
        engine.finish(problem)
        assertEquals(RecordingPhase.Interrupted, engine.session.phase)
        return engine.session
    }

    private fun newId(): String = UUID.randomUUID().toString()

}
