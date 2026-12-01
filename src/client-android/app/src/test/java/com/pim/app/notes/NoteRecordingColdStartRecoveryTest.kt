package com.pim.app.notes

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingRepository
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteRecordingColdStartRecoveryTest {
    private lateinit var app: Application
    private lateinit var notesRoot: File
    private lateinit var recordingsRoot: File

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        notesRoot = File(app.noBackupFilesDir, "notes").apply { deleteRecursively() }
        recordingsRoot = File(app.noBackupFilesDir, "recordings").apply { deleteRecursively() }
    }

    @After fun tearDown() {
        notesRoot.deleteRecursively()
        recordingsRoot.deleteRecursively()
    }

    @Test fun coldStartReadsBackTheSameLocalDraftAndRecoveredSessionIdentity() = runBlocking {
        val note = NoteDocument.create().withTitle("冷启动找回的课堂笔记").nextRevision()
        NoteFileStore(notesRoot).save(note)

        val store = RecordingFileStore(recordingsRoot)
        val engine = RecordingEngine(store, noteId = note.id)
        engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE) { 1 }, RecordingPolicy.SAMPLE_RATE)
        engine.finish(RecordingProblem.Input)
        store.save(engine.session.copy(phase = RecordingPhase.Recording, problem = null))
        val sessionId = engine.session.id

        val notes = NoteRepository(app)
        notes.initialize()
        val recordings = RecordingRepository(app)
        recordings.initialize()

        assertEquals("冷启动找回的课堂笔记", notes.state.value.documents.getValue(note.id).title)
        val recovered = recordings.state.value.archives
            .mapNotNull { it.session }
            .single { it.id == sessionId }
        assertEquals(note.id, recovered.noteId)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertFalse(recovered.active)
        assertTrue(recovered.samples > 0)
        assertEquals(sessionId, interruptedRecordingForNote(note.id, recordings.state.value)?.id)
        assertNull(interruptedRecordingForNote(UUID.randomUUID().toString(), recordings.state.value))
    }
}
