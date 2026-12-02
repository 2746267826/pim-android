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
import com.pim.app.recording.PcmWavFile
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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

    @Test fun coldStartKeepsEveryCompletePcmSampleAndDropsOnlyAnIncompleteTrailingByte() = runBlocking {
        val note = NoteDocument.create().withTitle("重启后保留的原片").nextRevision()
        NoteFileStore(notesRoot).save(note)

        val store = RecordingFileStore(recordingsRoot)
        val engine = RecordingEngine(store, noteId = note.id)
        val pcm = ShortArray(1_000) { (it % 251).toShort() }
        engine.append(pcm, pcm.size)
        val sessionId = engine.session.id
        val chunk = engine.session.chunks.single()
        val audio = store.audioFile(sessionId, chunk)
        val payload = audio.readBytes().copyOfRange(44, audio.length().toInt())
        assertEquals(pcm.size * 2, payload.size)
        // The process died while the last sample was being written, leaving one orphan byte after
        // the last complete 16-bit PCM sample. The WAV header still describes zero samples because
        // the one-second checkpoint had not run yet.
        RandomAccessFile(audio, "rw").use { file ->
            file.seek(file.length())
            file.write(0x5a)
        }
        assertEquals(44L + payload.size + 1, audio.length())

        val recordings = RecordingRepository(app)
        recordings.initialize()

        val recovered = recordings.state.value.archives
            .mapNotNull { it.session }
            .single { it.id == sessionId }
        assertEquals(sessionId, recordings.state.value.session?.id)
        assertEquals(note.id, recovered.noteId)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertEquals(pcm.size.toLong(), recovered.samples)
        assertEquals(44L + payload.size, audio.length())
        assertArrayEquals(payload, audio.readBytes().copyOfRange(44, audio.length().toInt()))

        // The same validator guards both material preparation and cloud upload. A recovered file
        // with an orphan byte must not make the note impossible to finish or upload.
        PcmWavFile.validate(audio, recovered.chunks.single().samples)
        val notes = NoteRepository(app)
        notes.initialize()
        assertEquals("重启后保留的原片", notes.state.value.documents.getValue(note.id).title)
    }
}
