package com.pim.app.notes

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingRepository
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class RecordingMaterialSaveTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val notesRoot get() = File(app.noBackupFilesDir, "notes")
    private val recordingsRoot get() = File(app.noBackupFilesDir, "recordings")
    private val seededNotes = mutableListOf<String>()
    private val seededRecordings = mutableListOf<String>()

    @Test
    fun stoppedRecordingAdvancesTheClockOnceBeforeWholeNoteFinish() = runBlocking {
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        seededNotes += id
        val before = requireNotNull(repository.state.value.documents.getValue(id).lastEditedAtMillis)
        Thread.sleep(5)

        val engine = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = id)
        engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE)
        engine.finish()
        seededRecordings += engine.session.id
        val recordings = RecordingRepository(app)

        assertTrue(
            "停止录音后的首次材料保存应推进本篇编辑时钟",
            recordFirstRecordingMaterialSave(id, engine.session.id, repository, recordings) { emptySet<String>() },
        )
        val after = requireNotNull(repository.state.value.documents.getValue(id).lastEditedAtMillis)
        assertTrue("编辑时钟必须前进", after > before)
        assertEquals(
            "首次保存应在本机笔记中落盘",
            after,
            NoteFileStore(notesRoot).read(id).lastEditedAtMillis,
        )
        assertEquals(
            "录音会话应记入已保存集合",
            setOf(engine.session.id),
            recordings.materialSavedSessionIds(id),
        )

        Thread.sleep(5)
        assertFalse(
            "同一次录音再次保存不应重复推进编辑时钟",
            recordFirstRecordingMaterialSave(id, engine.session.id, repository, recordings) { emptySet<String>() },
        )
        assertEquals("重复保存不得改变编辑时钟", after, repository.state.value.documents.getValue(id).lastEditedAtMillis)

        val plan = recordings.materialPlan(id)
        assertNull(
            "整篇结束入口不应再把已保存的同一会话算作新材料",
            firstUnsavedMaterialSession(plan, recordings.materialSavedSessionIds(id)),
        )
        val reopened = NoteRepository(app)
        reopened.initialize()
        assertEquals("编辑时钟应持久化到本机笔记", after, reopened.state.value.documents.getValue(id).lastEditedAtMillis)
    }

    @After
    fun cleanUp() {
        seededRecordings.forEach { File(recordingsRoot, it).deleteRecursively() }
        seededRecordings.clear()
        seededNotes.forEach { id ->
            File(notesRoot, id).deleteRecursively()
            File(File(notesRoot, ".edit-history"), "$id.json").delete()
        }
        seededNotes.clear()
    }
}
