package com.pim.app.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    }

    @After fun tearDown() {
        root.deleteRecursively()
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
        assertEquals(original.id, repository.materialSessions(noteId).single().id)
        assertEquals(original.chunks.single().samples, repository.materialSessions(noteId).single().samples)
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

    private fun interrupted(noteId: String, samples: Int): RecordingSession {
        val engine = RecordingEngine(RecordingFileStore(root), noteId = noteId)
        if (samples > 0) engine.append(ShortArray(samples) { 1 }, samples)
        engine.finish(RecordingProblem.Input)
        assertEquals(RecordingPhase.Interrupted, engine.session.phase)
        return engine.session
    }

    private fun newId(): String = UUID.randomUUID().toString()

}
