package com.pim.app.notes

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingRepository
import com.pim.app.recording.RecordingSession
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.long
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
    private val materialsRoot get() = File(app.noBackupFilesDir, "note-material-versions")
    private val seededNotes = mutableListOf<String>()
    private val seededRecordings = mutableListOf<String>()
    private val seededMaterials = mutableListOf<String>()

    private class Harness(
        val notes: NoteRepository,
        val recordings: RecordingRepository,
        val coordinator: NoteMaterialSaveCoordinator,
    )

    private fun harness(materials: NoteMaterialStore? = null): Harness {
        val notes = NoteRepository(app)
        val recordings = RecordingRepository(app)
        val frozen: suspend (String) -> Map<String, Long> = { noteId ->
            materials?.let { materializedRecordingSamples(it.entries(), noteId) }.orEmpty()
        }
        return Harness(notes, recordings, NoteMaterialSaveCoordinator(notes, recordings, frozen))
    }

    private suspend fun Harness.seedNote(): String {
        notes.initialize()
        val id = notes.create()
        seededNotes += id
        notes.checkpoint(id)
        return id
    }

    private fun Harness.seedRecording(
        noteId: String,
        samples: Int = RecordingPolicy.SAMPLE_RATE,
        problem: RecordingProblem? = null,
    ): RecordingSession {
        val engine = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = noteId)
        engine.append(ShortArray(samples) { (it % 97).toShort() }, samples)
        engine.finish(problem)
        seededRecordings += engine.session.id
        return engine.session
    }

    private fun Harness.continueRecording(session: RecordingSession, samples: Int): RecordingSession {
        val engine = RecordingEngine.reopen(RecordingFileStore(recordingsRoot), session)
        engine.reopenInterrupted()
        engine.continueAfterInterruption()
        engine.append(ShortArray(samples) { (it % 89).toShort() }, samples)
        engine.finish()
        return engine.session
    }

    private fun Harness.clock(id: String): Long =
        requireNotNull(notes.state.value.documents.getValue(id).lastEditedAtMillis)

    @Test
    fun stoppedRecordingWritesClockAndSessionIdentityIntoOneNoteFile() = runBlocking {
        val h = harness()
        val id = h.seedNote()
        val session = h.seedRecording(id)
        val created = h.clock(id)
        val savedAt = created + 1_000

        assertTrue("首次停止录音应计入本篇", h.coordinator.accountStopped(id, session.id, savedAt))
        val saved = h.notes.state.value.documents.getValue(id)
        assertEquals(savedAt, saved.lastEditedAtMillis)
        assertEquals(mapOf(session.id to savedAt), saved.materialSavedRecordings)
        assertEquals(mapOf(session.id to session.samples), saved.materialSavedSamples)
        assertFalse(
            "新账本不再写会话 marker",
            File(File(recordingsRoot, session.id), "material-saved").exists(),
        )

        val onDisk = NoteFileStore(notesRoot).read(id)
        assertEquals("编辑时钟应与会话身份同一次写入落盘", savedAt, onDisk.lastEditedAtMillis)
        assertEquals(mapOf(session.id to savedAt), onDisk.materialSavedRecordings)
        assertEquals(mapOf(session.id to session.samples), onDisk.materialSavedSamples)
        assertEquals(saved.revision, onDisk.revision)

        val reread = NoteRepository(app).also { it.initialize() }.state.value.documents.getValue(id)
        assertEquals(savedAt, reread.lastEditedAtMillis)
        assertEquals(mapOf(session.id to session.samples), reread.materialSavedSamples)

        assertFalse("同一份音频重试不得再计", h.coordinator.accountStopped(id, session.id, savedAt + 1_000))
        assertEquals(savedAt, h.clock(id))
        assertEquals(mapOf(session.id to session.samples), h.notes.state.value.documents.getValue(id).materialSavedSamples)
    }

    @Test
    fun sameSessionNewAudioAdvancesAgainAndFreezesTheSecondSaveClock() = runBlocking {
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materials)
        val id = h.seedNote()
        val created = requireNotNull(h.notes.state.value.documents.getValue(id).createdAtMillis)
        val firstSegment = h.seedRecording(id, problem = RecordingProblem.Input)

        // C13 first save: the interrupted original segment is saved by the formal whole-note entry.
        val firstSaveAt = h.clock(id)
        val (firstPlan, firstSnapshot) = h.coordinator.accountWholeNoteFinish(id, firstSaveAt)
        assertEquals(listOf(firstSegment.id), firstPlan.included.map { it.id })
        assertEquals(firstSaveAt, firstSnapshot.lastEditedAtMillis)
        assertEquals(mapOf(firstSegment.id to firstSegment.samples), firstSnapshot.materialSavedSamples)

        // Same recording id, next internal segment, then the formal user stop saves real new audio.
        Thread.sleep(20)
        val continued = h.continueRecording(firstSegment, RecordingPolicy.SAMPLE_RATE / 2)
        assertTrue(continued.samples > firstSegment.samples)
        assertEquals(2, continued.currentSegment)
        val secondSaveRequestedAt = System.currentTimeMillis()
        assertTrue(
            "同会话新增实际音频后必须再次推进编辑时钟",
            h.coordinator.accountStopped(id, continued.id, secondSaveRequestedAt),
        )
        val second = h.notes.state.value.documents.getValue(id)
        assertEquals(
            "录音账本保留首次计入时刻",
            firstSaveAt,
            second.materialSavedRecordings.getValue(continued.id),
        )
        val secondSaveAt = requireNotNull(second.lastEditedAtMillis)
        assertTrue(secondSaveAt > firstSaveAt)
        assertEquals("最后编辑精确取本次保存时刻", secondSaveRequestedAt, secondSaveAt)
        assertEquals(continued.samples, second.materialSavedSamples.getValue(continued.id))
        assertEquals(created, second.createdAtMillis)
        assertEquals(firstSegment.id, continued.id)
        assertEquals(listOf(1, 2), continued.chunks.map { it.segment }.distinct())

        assertFalse(
            "同一份新音频重复保存不得再次推进",
            h.coordinator.accountStopped(id, continued.id, secondSaveAt + 1_000),
        )
        assertEquals(secondSaveAt, h.clock(id))

        val (secondPlan, snapshot) = h.coordinator.accountWholeNoteFinish(id, secondSaveAt + 2_000)
        assertEquals(listOf(continued.id), secondPlan.included.map { it.id })
        assertEquals("整篇组包不得把时钟改成组包时刻", secondSaveAt, snapshot.lastEditedAtMillis)
        assertEquals(continued.samples, snapshot.materialSavedSamples.getValue(continued.id))

        val frozen = materials.create(snapshot, secondPlan.included)
        seededMaterials += frozen.id
        assertEquals("包根时刻必须取本次保存时刻", secondSaveAt, frozen.createdAtMillis)
        assertEquals(secondSaveAt, (frozen.note["updatedAtMillis"] as JsonPrimitive).long)
        assertNull("本机记账不得进入冻结稿", frozen.note[NOTE_MATERIAL_SAVED_RECORDINGS])
        assertNull(frozen.note[NOTE_MATERIAL_SAVED_SAMPLES])
        assertNull(frozen.note["lastEditedAtMillis"])
        assertEquals(snapshot.revision, frozen.document.revision)
        assertEquals(
            "同内容同录音再次组包应复用同一冻结版本",
            frozen.id,
            materials.create(snapshot, secondPlan.included).id,
        )

        val onDisk = NoteFileStore(notesRoot).read(id)
        assertEquals(secondSaveAt, onDisk.lastEditedAtMillis)
        assertEquals(mapOf(continued.id to firstSaveAt), onDisk.materialSavedRecordings)
        assertEquals(created, onDisk.createdAtMillis)
        assertEquals(mapOf(continued.id to continued.samples), onDisk.materialSavedSamples)
    }

    @Test
    fun finishingWithoutNewMaterialKeepsTheRecordedClock() = runBlocking {
        val h = harness()
        val id = h.seedNote()
        val session = h.seedRecording(id)
        val stopAt = h.clock(id) + 1_000
        assertTrue(h.coordinator.accountStopped(id, session.id, stopAt))

        val finishAt = stopAt + 1_000
        val (plan, finished) = h.coordinator.accountWholeNoteFinish(id, finishAt, finishAt)
        assertEquals(listOf(session.id), plan.included.map { it.id })
        assertEquals("只结束无新增不得推进时钟", stopAt, finished.lastEditedAtMillis)
        assertEquals(finishAt, (finished.source["endedAtMillis"] as JsonPrimitive).long)
        assertEquals(mapOf(session.id to stopAt), finished.materialSavedRecordings)
        val revisionAfterFinish = finished.revision

        val (_, retried) = h.coordinator.accountWholeNoteFinish(id, finishAt + 1_000, finishAt + 1_000)
        assertEquals("重复结束不得推进时钟", stopAt, retried.lastEditedAtMillis)
        assertEquals("重复结束不得产生新修订", revisionAfterFinish, retried.revision)
        assertEquals("已结束时刻不得被重试改写", finishAt, (retried.source["endedAtMillis"] as JsonPrimitive).long)

        val reread = NoteRepository(app).also { it.initialize() }.state.value.documents.getValue(id)
        assertEquals(stopAt, reread.lastEditedAtMillis)
        assertEquals(finishAt, (reread.source["endedAtMillis"] as JsonPrimitive).long)
    }

    @Test
    fun failedEmptyAndDuplicateMaterialNeverAdvanceTheClock() = runBlocking {
        val h = harness()
        val id = h.seedNote()
        val before = h.clock(id)
        val empty = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = id)
        empty.finish()
        seededRecordings += empty.session.id
        val failing = h.seedRecording(id, problem = RecordingProblem.Storage)
        val valid = h.seedRecording(id)

        assertFalse("空录音不得推进", h.coordinator.accountStopped(id, empty.session.id, before + 1_000))
        assertFalse("写失败录音不得推进", h.coordinator.accountStopped(id, failing.id, before + 2_000))
        assertEquals(before, h.clock(id))

        val saveAt = before + 3_000
        assertTrue(h.coordinator.accountStopped(id, valid.id, saveAt))
        assertEquals(saveAt, h.clock(id))
        assertFalse("同一样本数重复保存不得推进", h.coordinator.accountStopped(id, valid.id, saveAt + 1_000))
        assertEquals(saveAt, h.clock(id))

        val plan = h.recordings.materialPlan(id)
        assertEquals(listOf(valid.id), plan.included.map { it.id })
        assertEquals(setOf(empty.session.id, failing.id), plan.excluded.map { it.id }.toSet())
    }

    @Test
    fun undoRedoKeepsRecordedSessionsAccounted() = runBlocking {
        val h = harness()
        val id = h.seedNote()
        val session = h.seedRecording(id)
        assertTrue(h.coordinator.accountStopped(id, session.id, h.clock(id) + 1_000))
        assertFalse("材料首存不是可撤销动作", h.notes.state.value.editHistory.getValue(id).canUndo)

        h.notes.update(id) { it.withTitle("第二次内容") }
        h.notes.checkpoint(id)
        assertTrue(h.notes.state.value.editHistory.getValue(id).canUndo)
        assertTrue(h.notes.undo(id))
        h.notes.checkpoint(id)
        assertTrue(
            "撤销不得抹掉已计入会话",
            session.id in h.notes.state.value.documents.getValue(id).materialSavedRecordings,
        )
        assertTrue(h.notes.redo(id))
        h.notes.checkpoint(id)
        assertTrue(
            "重做不得抹掉已计入会话",
            session.id in h.notes.state.value.documents.getValue(id).materialSavedRecordings,
        )

        val beforeFinish = h.clock(id)
        h.coordinator.accountWholeNoteFinish(id, beforeFinish + 1_000, beforeFinish + 1_000)
        assertEquals("已计入会话不得在整篇结束时重计", beforeFinish, h.clock(id))
    }

    @Test
    fun legacyMarkerAndFrozenVersionAreRecognizedOnce() = runBlocking {
        val markerHarness = harness()
        val markerNote = markerHarness.seedNote()
        val markerSession = markerHarness.seedRecording(markerNote)
        val markerClock = markerHarness.clock(markerNote)
        File(File(recordingsRoot, markerSession.id), "material-saved").writeText(markerNote)
        assertFalse(
            "旧 marker 已计入会话不得再计",
            markerHarness.coordinator.accountStopped(markerNote, markerSession.id, markerClock + 1_000),
        )
        assertEquals(markerClock, markerHarness.clock(markerNote))

        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val frozenHarness = harness(materials)
        val frozenNote = frozenHarness.seedNote()
        val frozenSession = frozenHarness.seedRecording(frozenNote)
        val frozenClock = frozenHarness.clock(frozenNote)
        val input = materials.create(
            frozenHarness.notes.state.value.documents.getValue(frozenNote),
            listOf(frozenSession),
        )
        seededMaterials += input.id
        assertFalse(
            "已有冻包已计入会话不得再计",
            frozenHarness.coordinator.accountStopped(frozenNote, frozenSession.id, frozenClock + 1_000),
        )
        assertEquals(frozenClock, frozenHarness.clock(frozenNote))
    }

    @Test
    fun oldLedgerWithoutSamplesUsesFrozenBaselineForNewAudio() = runBlocking {
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materials)
        val id = h.seedNote()
        val session = h.seedRecording(id, problem = RecordingProblem.Input)
        val firstSaveAt = h.clock(id) + 1_000

        // #118 旧候选的本机账本形状：只有首次计入时刻，没有 materialSavedSamples。
        assertTrue(h.notes.recordMaterialSave(id, firstSaveAt, listOf(session.id)))
        h.notes.checkpoint(id)
        val oldLedger = h.notes.state.value.documents.getValue(id)
        assertEquals(mapOf(session.id to firstSaveAt), oldLedger.materialSavedRecordings)
        assertNull(oldLedger.materialSavedSamples[session.id])

        // 旧冻结包保存了这次录音的实际样本数，可作为旧账本的基线。
        val frozen = materials.create(oldLedger, listOf(session))
        seededMaterials += frozen.id
        assertEquals(
            mapOf(session.id to session.samples),
            materializedRecordingSamples(materials.entries(), id),
        )

        // 零新增对照：同一会话、同一样本数不得推进，也不得补写样本账本。
        assertFalse(
            "旧账本加冻结基线但零新增不得推进",
            h.coordinator.accountStopped(id, session.id, firstSaveAt + 10_000),
        )
        val zeroNew = h.notes.state.value.documents.getValue(id)
        assertEquals(firstSaveAt, zeroNew.lastEditedAtMillis)
        assertEquals(mapOf(session.id to firstSaveAt), zeroNew.materialSavedRecordings)
        assertNull(zeroNew.materialSavedSamples[session.id])

        // 真实新增：同 session 追加实际 PCM，应推进本次保存并保留首存时刻。
        val continued = h.continueRecording(session, RecordingPolicy.SAMPLE_RATE / 2)
        assertTrue(continued.samples > session.samples)
        val secondSaveAt = firstSaveAt + 20_000
        assertTrue(
            "旧账本有冻结样本基线时同会话新增音频必须推进本次保存",
            h.coordinator.accountStopped(id, continued.id, secondSaveAt),
        )
        val saved = h.notes.state.value.documents.getValue(id)
        assertEquals(secondSaveAt, saved.lastEditedAtMillis)
        assertEquals(firstSaveAt, saved.materialSavedRecordings.getValue(session.id))
        assertEquals(continued.samples, saved.materialSavedSamples.getValue(session.id))
        val onDisk = NoteFileStore(notesRoot).read(id)
        assertEquals(secondSaveAt, onDisk.lastEditedAtMillis)
        assertEquals(firstSaveAt, onDisk.materialSavedRecordings.getValue(session.id))
        assertEquals(continued.samples, onDisk.materialSavedSamples.getValue(session.id))
    }

    @Test
    fun repositoryWriteUsesTheSameFrozenBaselineForOldLedger() = runBlocking {
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materials)
        val id = h.seedNote()
        val session = h.seedRecording(id, problem = RecordingProblem.Input)
        val firstSaveAt = h.clock(id) + 1_000
        assertTrue(h.notes.recordMaterialSave(id, firstSaveAt, listOf(session.id)))
        h.notes.checkpoint(id)
        val oldLedger = h.notes.state.value.documents.getValue(id)
        assertNull(oldLedger.materialSavedSamples[session.id])
        val frozen = materials.create(oldLedger, listOf(session))
        seededMaterials += frozen.id
        val known = materializedRecordingSamples(materials.entries(), id)
        assertEquals(mapOf(session.id to session.samples), known)

        val continued = h.continueRecording(session, RecordingPolicy.SAMPLE_RATE / 2)
        val secondSaveAt = firstSaveAt + 20_000
        assertTrue(
            "仓库写入必须接受协调器已确认的旧账本冻结基线",
            h.notes.recordMaterialSave(
                id,
                secondSaveAt,
                mapOf(session.id to continued.samples),
                knownSamples = known,
            ),
        )
        val saved = h.notes.state.value.documents.getValue(id)
        assertEquals(secondSaveAt, saved.lastEditedAtMillis)
        assertEquals(firstSaveAt, saved.materialSavedRecordings.getValue(session.id))
        assertEquals(continued.samples, saved.materialSavedSamples.getValue(session.id))
        assertFalse(
            "仓库写入对同一样本数必须继续拒绝",
            h.notes.recordMaterialSave(
                id,
                secondSaveAt + 1_000,
                mapOf(session.id to continued.samples),
                knownSamples = known,
            ),
        )
        assertEquals(secondSaveAt, h.clock(id))
    }

    @Test
    fun repositoryWriteComparesFrozenBaselineWhenLocalLedgerIsMissing() = runBlocking {
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materials)
        val id = h.seedNote()
        val session = h.seedRecording(id, problem = RecordingProblem.Input)
        val originalClock = h.clock(id)
        val frozen = materials.create(h.notes.state.value.documents.getValue(id), listOf(session))
        seededMaterials += frozen.id
        val known = materializedRecordingSamples(materials.entries(), id)
        assertEquals(mapOf(session.id to session.samples), known)

        assertFalse(
            "本机账本缺失但冻结包已有同样本数时不得判新",
            h.notes.recordMaterialSave(
                id,
                originalClock + 1_000,
                mapOf(session.id to session.samples),
                knownSamples = known,
            ),
        )
        assertEquals(originalClock, h.clock(id))
        assertTrue(h.notes.state.value.documents.getValue(id).materialSavedRecordings.isEmpty())

        val continued = h.continueRecording(session, RecordingPolicy.SAMPLE_RATE / 2)
        val secondSaveAt = originalClock + 20_000
        assertTrue(
            "冻结包基线之后真正追加音频必须判新",
            h.notes.recordMaterialSave(
                id,
                secondSaveAt,
                mapOf(session.id to continued.samples),
                knownSamples = known,
            ),
        )
        val saved = h.notes.state.value.documents.getValue(id)
        assertEquals(secondSaveAt, saved.lastEditedAtMillis)
        assertEquals(secondSaveAt, saved.materialSavedRecordings.getValue(session.id))
        assertEquals(continued.samples, saved.materialSavedSamples.getValue(session.id))
    }

    @Test
    fun oldLedgerWholeNoteFinishUsesTheFrozenBaseline() = runBlocking {
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materials)
        val id = h.seedNote()
        val session = h.seedRecording(id, problem = RecordingProblem.Input)
        val firstSaveAt = h.clock(id) + 1_000
        assertTrue(h.notes.recordMaterialSave(id, firstSaveAt, listOf(session.id)))
        h.notes.checkpoint(id)
        val oldLedger = h.notes.state.value.documents.getValue(id)
        assertNull(oldLedger.materialSavedSamples[session.id])
        val frozen = materials.create(oldLedger, listOf(session))
        seededMaterials += frozen.id

        val (zeroPlan, zeroSnapshot) = h.coordinator.accountWholeNoteFinish(id, firstSaveAt + 5_000)
        assertEquals(listOf(session.id), zeroPlan.included.map { it.id })
        assertEquals("零新增整篇结束不得推进", firstSaveAt, zeroSnapshot.lastEditedAtMillis)
        assertEquals(mapOf(session.id to firstSaveAt), zeroSnapshot.materialSavedRecordings)
        assertNull(zeroSnapshot.materialSavedSamples[session.id])

        val continued = h.continueRecording(session, RecordingPolicy.SAMPLE_RATE / 2)
        val secondSaveAt = firstSaveAt + 20_000
        val (plan, snapshot) = h.coordinator.accountWholeNoteFinish(id, secondSaveAt)
        assertEquals(listOf(continued.id), plan.included.map { it.id })
        assertEquals(secondSaveAt, snapshot.lastEditedAtMillis)
        assertEquals(firstSaveAt, snapshot.materialSavedRecordings.getValue(session.id))
        assertEquals(continued.samples, snapshot.materialSavedSamples.getValue(session.id))
        assertTrue(snapshot.source.containsKey("endedAtMillis"))
    }

    @Test
    fun packageClockIsTheEditClockAndLegacyUnknownStaysOnCreation() = runBlocking {
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness()
        val id = h.seedNote()
        val session = h.seedRecording(id)
        val saveAt = h.clock(id) + 1_000
        h.coordinator.accountStopped(id, session.id, saveAt)
        val saved = h.notes.state.value.documents.getValue(id)

        val known = materials.create(saved, listOf(session))
        seededMaterials += known.id
        assertEquals(saveAt, known.createdAtMillis)
        assertEquals(saveAt, (known.note["updatedAtMillis"] as JsonPrimitive).long)
        assertNull(known.note["lastEditedAtMillis"])
        assertNull(known.note[NOTE_MATERIAL_SAVED_RECORDINGS])
        assertNull(known.note[NOTE_MATERIAL_SAVED_SAMPLES])

        val legacySource = JsonObject(saved.source - "lastEditedAtMillis" -
            NOTE_MATERIAL_SAVED_RECORDINGS - NOTE_MATERIAL_SAVED_SAMPLES)
        val legacy = NoteDocument(legacySource)
        val unknown = materials.create(legacy, listOf(session))
        seededMaterials += unknown.id
        assertEquals("未知编辑时间不得伪造为组包时刻", legacy.createdAtMillis, unknown.createdAtMillis)
        assertNull(unknown.note["updatedAtMillis"])
        assertNull(unknown.note["lastEditedAtMillis"])
    }

    @Test
    fun cloudRestoreKeepsTheVerifiedEditClockAndDropsLegacyPackageClock() {
        val created = 1_700_000_000_000L
        val edited = created + 60_000
        val base = NoteDocument.create()
        val note = NoteDocument(JsonObject(base.source + mapOf(
            "createdAtMillis" to JsonPrimitive(created),
            "lastEditedAtMillis" to JsonPrimitive(edited),
            "updatedAtMillis" to JsonPrimitive(edited),
        )))
        val restored = note.toLocalCloudDocument(
            lastModifiedAt = java.time.Instant.ofEpochMilli(edited).toString(),
            packagedAt = edited,
        )
        assertEquals(edited, restored.lastEditedAtMillis)
        assertNull(restored.source["updatedAtMillis"])

        val legacy = note.toLocalCloudDocument(
            lastModifiedAt = java.time.Instant.ofEpochMilli(created + 90_000).toString(),
            packagedAt = created + 90_000,
        )
        assertEquals("旧版包根时刻不得覆盖已核验编辑时间", edited, legacy.lastEditedAtMillis)
    }

    @After
    fun cleanUp() {
        seededMaterials.forEach { File(materialsRoot, it).deleteRecursively() }
        seededMaterials.clear()
        seededRecordings.forEach { File(recordingsRoot, it).deleteRecursively() }
        seededRecordings.clear()
        seededNotes.forEach { id ->
            File(notesRoot, id).deleteRecursively()
            File(File(notesRoot, ".edit-history"), "$id.json").delete()
        }
        seededNotes.clear()
    }
}
