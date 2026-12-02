package com.pim.app.notes

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingRepository
import com.pim.app.recording.RecordingSession
import com.pim.core.network.BoundUploadSession
import java.io.File
import kotlinx.coroutines.runBlocking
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
        val frozenSamples: suspend (String) -> Map<String, Long> = { noteId ->
            materials?.let { materializedRecordingSamples(it.entries(), noteId) }.orEmpty()
        }
        return Harness(notes, recordings, NoteMaterialSaveCoordinator(notes, recordings, frozenSamples))
    }

    private suspend fun Harness.seedNote(): String {
        notes.initialize()
        val id = notes.create()
        seededNotes += id
        notes.checkpoint(id)
        return id
    }

    private fun Harness.seedRecording(noteId: String): RecordingSession {
        val engine = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = noteId)
        engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE)
        engine.finish()
        seededRecordings += engine.session.id
        return engine.session
    }

    private fun Harness.seedInterruptedRecording(noteId: String): RecordingSession {
        val engine = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = noteId)
        engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE)
        engine.finish(RecordingProblem.ProcessEnded)
        seededRecordings += engine.session.id
        return engine.session
    }

    private fun continueSavedRecording(session: RecordingSession): RecordingSession {
        val engine = RecordingEngine.reopen(RecordingFileStore(recordingsRoot), session, RecordingPolicy())
        engine.reopenInterrupted()
        engine.continueAfterInterruption()
        engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE)
        engine.finish()
        return engine.session
    }

    private fun Harness.clock(id: String): Long =
        requireNotNull(notes.state.value.documents.getValue(id).lastEditedAtMillis)

    @Test
    fun stoppedRecordingWritesClockAndSessionIntoOneNoteFile() = runBlocking {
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
        assertEquals(mapOf(session.id to savedAt), reread.materialSavedRecordings)
        assertEquals(mapOf(session.id to session.samples), reread.materialSavedSamples)

        assertFalse("同一会话重试不得再计", h.coordinator.accountStopped(id, session.id, savedAt + 1_000))
        assertEquals(savedAt, h.clock(id))
        assertEquals(mapOf(session.id to savedAt), h.notes.state.value.documents.getValue(id).materialSavedRecordings)
    }

    @Test
    fun appendedAudioInTheSameSavedRecordingCountsAsANewMaterialSave() = runBlocking {
        val h = harness()
        val id = h.seedNote()
        val first = h.seedInterruptedRecording(id)
        val firstSavedAt = h.clock(id) + 1_000
        assertTrue("首次落盘应计入本篇", h.coordinator.accountStopped(id, first.id, firstSavedAt))
        assertFalse("同一份音频重复停止不得再计", h.coordinator.accountStopped(id, first.id, firstSavedAt + 500))

        val continued = continueSavedRecording(first)
        assertEquals("续录必须沿用原录音 ID", first.id, continued.id)
        assertTrue("续录必须确有新增音频", continued.samples > first.samples)
        val secondSavedAt = firstSavedAt + 2_000
        assertTrue(
            "同一录音新增样本后的成功保存必须按本次保存时刻计入",
            h.coordinator.accountStopped(id, continued.id, secondSavedAt),
        )
        val saved = h.notes.state.value.documents.getValue(id)
        assertEquals("最后编辑应取续录保存时刻", secondSavedAt, saved.lastEditedAtMillis)
        assertEquals("首次计入时刻不得被续录覆盖", firstSavedAt, saved.materialSavedRecordings[first.id])
        assertEquals("样本账本应记下新增音频后的总数", continued.samples, saved.materialSavedSamples[first.id])

        val onDisk = NoteFileStore(notesRoot).read(id)
        assertEquals(secondSavedAt, onDisk.lastEditedAtMillis)
        assertEquals(firstSavedAt, onDisk.materialSavedRecordings[first.id])
        assertEquals(continued.samples, onDisk.materialSavedSamples[first.id])
        val reread = NoteRepository(app).also { it.initialize() }.state.value.documents.getValue(id)
        assertEquals(secondSavedAt, reread.lastEditedAtMillis)
        assertEquals(firstSavedAt, reread.materialSavedRecordings[first.id])
        assertEquals(continued.samples, reread.materialSavedSamples[first.id])
    }

    @Test
    fun wholeNoteFinishCountsAppendedAudioOnceEvenAfterAnOlderFrozenVersionExists() = runBlocking {
        val materialStore = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materialStore)
        val id = h.seedNote()
        val first = h.seedInterruptedRecording(id)
        val firstFinishAt = h.clock(id) + 1_000
        val (firstPlan, firstSnapshot) = h.coordinator.accountWholeNoteFinish(id, firstFinishAt, firstFinishAt)
        val firstVersion = materialStore.create(firstSnapshot, firstPlan.included)
        seededMaterials += firstVersion.id

        val duplicate = h.coordinator.accountWholeNoteFinish(id, firstFinishAt + 500, firstFinishAt + 500).second
        assertEquals("同批录音重复结束不得再计", firstFinishAt, duplicate.lastEditedAtMillis)
        assertEquals("同批录音重复结束不得产生新修订", firstSnapshot.revision, duplicate.revision)
        val continued = continueSavedRecording(first)
        assertEquals("续录必须沿用原录音 ID", first.id, continued.id)
        assertTrue("续录必须确有新增音频", continued.samples > first.samples)
        val secondFinishAt = firstFinishAt + 2_000
        val (secondPlan, secondSnapshot) = h.coordinator.accountWholeNoteFinish(id, secondFinishAt, secondFinishAt)
        assertEquals(
            "整篇结束应包含原录音的新增样本",
            first.id,
            secondPlan.included.single().id,
        )
        assertEquals(
            "整篇结束应记下新增后的样本数",
            continued.samples,
            secondSnapshot.materialSavedSamples[first.id],
        )
        assertEquals(
            "已有旧冻包和首次记账时，整篇结束仍须按新增样本本次保存时刻推进",
            secondFinishAt,
            secondSnapshot.lastEditedAtMillis,
        )
        assertEquals("首次计入时刻不得被整篇结束覆盖", firstFinishAt, secondSnapshot.materialSavedRecordings[first.id])
        val secondVersion = materialStore.create(secondSnapshot, secondPlan.included)
        seededMaterials += secondVersion.id
        assertNull("本机记账不得进入第二次冻结稿", secondVersion.note[NOTE_MATERIAL_SAVED_RECORDINGS])
        assertNull("本机样本账本不得进入第二次冻结稿", secondVersion.note[NOTE_MATERIAL_SAVED_SAMPLES])
        assertEquals(secondFinishAt, (secondVersion.note["updatedAtMillis"] as JsonPrimitive).long)
        assertEquals(
            "旧冻结版本仍应读回原身份和原修订",
            firstVersion.id,
            materialStore.read(firstVersion.id).id,
        )
        assertEquals(firstSnapshot.revision, materialStore.read(firstVersion.id).document.revision)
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
        assertEquals(mapOf(session.id to stopAt), reread.materialSavedRecordings)
        assertEquals(finishAt, (reread.source["endedAtMillis"] as JsonPrimitive).long)
    }

    @Test
    fun newRecordingAfterEndedAdvancesOnceAndPackagesWithoutLocalBookkeeping() = runBlocking {
        val materialStore = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materialStore)
        val id = h.seedNote()
        val first = h.seedRecording(id)
        val stopAt = h.clock(id) + 1_000
        assertTrue(h.coordinator.accountStopped(id, first.id, stopAt))
        val firstFinish = stopAt + 1_000
        h.coordinator.accountWholeNoteFinish(id, firstFinish, firstFinish)

        val second = h.seedRecording(id)
        val secondFinish = firstFinish + 1_000
        val (plan, snapshot) = h.coordinator.accountWholeNoteFinish(id, secondFinish, secondFinish)
        assertEquals(setOf(first.id, second.id), plan.included.map { it.id }.toSet())
        assertEquals("结束后的新录音应推进到本次保存时钟", secondFinish, snapshot.lastEditedAtMillis)
        assertEquals(mapOf(first.id to stopAt, second.id to secondFinish), snapshot.materialSavedRecordings)

        val frozen = materialStore.create(snapshot, plan.included)
        seededMaterials += frozen.id
        assertNull("本机记账不得进入冻结稿", frozen.note[NOTE_MATERIAL_SAVED_RECORDINGS])
        assertNull("本机样本账本不得进入冻结稿", frozen.note[NOTE_MATERIAL_SAVED_SAMPLES])
        assertNull("冻结稿仍只带契约时钟", frozen.note["lastEditedAtMillis"])
        assertEquals(secondFinish, (frozen.note["updatedAtMillis"] as JsonPrimitive).long)
        assertEquals(snapshot.revision, frozen.document.revision)
        assertEquals(
            setOf(first.id, second.id),
            h.notes.state.value.documents.getValue(id).materialSavedRecordings.keys,
        )
        assertEquals(
            "同内容同录音再次组包应复用同一冻结版本",
            frozen.id,
            materialStore.create(snapshot, plan.included).id,
        )

        val reread = NoteMaterialStore.at(app.noBackupFilesDir).read(frozen.id)
        assertNull(reread.note[NOTE_MATERIAL_SAVED_RECORDINGS])
        assertNull(reread.note[NOTE_MATERIAL_SAVED_SAMPLES])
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
        assertEquals(
            "重做不得抹掉样本账本",
            mapOf(session.id to session.samples),
            h.notes.state.value.documents.getValue(id).materialSavedSamples,
        )

        val beforeFinish = h.clock(id)
        h.coordinator.accountWholeNoteFinish(id, beforeFinish + 1_000, beforeFinish + 1_000)
        assertEquals("已计入会话不得在整篇结束时重计", beforeFinish, h.clock(id))
    }

    @Test
    fun failedOrEmptyRecordingIsNotCounted() = runBlocking {
        val h = harness()
        val id = h.seedNote()
        val empty = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = id)
        empty.finish()
        seededRecordings += empty.session.id
        val failing = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = id)
        failing.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE)
        failing.finish(RecordingProblem.Storage)
        seededRecordings += failing.session.id
        val before = h.clock(id)

        assertFalse(h.coordinator.accountStopped(id, empty.session.id, before + 1_000))
        assertFalse(h.coordinator.accountStopped(id, failing.session.id, before + 2_000))
        assertEquals("没有有效录音材料不得推进时钟", before, h.clock(id))
        assertTrue(h.notes.state.value.documents.getValue(id).materialSavedRecordings.isEmpty())

        val plan = h.recordings.materialPlan(id)
        assertTrue("空录音与写失败录音都不进入材料", plan.included.isEmpty())
        h.coordinator.accountWholeNoteFinish(id, before + 3_000, before + 3_000)
        assertEquals("整篇结束也不得为失败录音推进时钟", before, h.clock(id))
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
        assertTrue(markerHarness.notes.state.value.documents.getValue(markerNote).materialSavedRecordings.isEmpty())

        val materialStore = NoteMaterialStore.at(app.noBackupFilesDir)
        val frozenHarness = harness(materialStore)
        val frozenNote = frozenHarness.seedNote()
        val frozenSession = frozenHarness.seedRecording(frozenNote)
        val frozenClock = frozenHarness.clock(frozenNote)
        val input = materialStore.create(
            frozenHarness.notes.state.value.documents.getValue(frozenNote),
            listOf(frozenSession),
        )
        seededMaterials += input.id
        assertFalse(
            "已有冻包已计入会话不得再计",
            frozenHarness.coordinator.accountStopped(frozenNote, frozenSession.id, frozenClock + 1_000),
        )
        assertEquals(frozenClock, frozenHarness.clock(frozenNote))
        assertTrue(frozenHarness.notes.state.value.documents.getValue(frozenNote).materialSavedRecordings.isEmpty())
    }

    @Test
    fun frozenVersionSampleBaselineCountsOnlyAppendedAudio() = runBlocking {
        val materialStore = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materialStore)
        val id = h.seedNote()
        val first = h.seedInterruptedRecording(id)
        val frozenClock = h.clock(id)
        val input = materialStore.create(h.notes.state.value.documents.getValue(id), listOf(first))
        seededMaterials += input.id

        assertFalse(
            "冻包中已有的同一份音频不得再计",
            h.coordinator.accountStopped(id, first.id, frozenClock + 1_000),
        )
        val continued = continueSavedRecording(first)
        val secondSavedAt = frozenClock + 2_000
        assertTrue(
            "冻包样本基线之后的新增音频必须计入",
            h.coordinator.accountStopped(id, continued.id, secondSavedAt),
        )
        val saved = h.notes.state.value.documents.getValue(id)
        assertEquals(secondSavedAt, saved.lastEditedAtMillis)
        assertEquals(secondSavedAt, saved.materialSavedRecordings[first.id])
        assertEquals(continued.samples, saved.materialSavedSamples[first.id])
    }

    @Test
    fun oldLedgerWithoutSamplesUsesFrozenBaselineForNewAudio() = runBlocking {
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materials)
        val id = h.seedNote()
        val session = h.seedInterruptedRecording(id)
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
        val continued = continueSavedRecording(session)
        assertTrue("续录必须确有新增音频", continued.samples > session.samples)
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
    fun repositoryWriteComparesFrozenBaselineWhenLocalLedgerIsMissing() = runBlocking {
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val h = harness(materials)
        val id = h.seedNote()
        val session = h.seedInterruptedRecording(id)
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
                baselineSamples = known,
            ),
        )
        assertEquals(originalClock, h.clock(id))
        assertTrue(h.notes.state.value.documents.getValue(id).materialSavedRecordings.isEmpty())

        val continued = continueSavedRecording(session)
        val secondSaveAt = originalClock + 20_000
        assertTrue(
            "冻结包基线之后真正追加音频必须判新",
            h.notes.recordMaterialSave(
                id,
                secondSaveAt,
                mapOf(session.id to continued.samples),
                baselineSamples = known,
            ),
        )
        val saved = h.notes.state.value.documents.getValue(id)
        assertEquals(secondSaveAt, saved.lastEditedAtMillis)
        assertEquals(secondSaveAt, saved.materialSavedRecordings.getValue(session.id))
        assertEquals(continued.samples, saved.materialSavedSamples.getValue(session.id))
    }

    @Test
    fun appendedAudioSaveReordersTwoNotesInLocalRecentEditedSearch() = runBlocking {
        val h = harness()
        val continuedNote = h.seedNote()
        val otherNote = h.seedNote()
        val query = "续录排序"
        h.notes.update(continuedNote) {
            it.withTitle("续录甲").withBlocks(listOf(markdownBlock("$query 新增样本甲")))
        }
        h.notes.update(otherNote) {
            it.withTitle("续录乙").withBlocks(listOf(markdownBlock("$query 对照乙")))
        }
        val first = h.seedInterruptedRecording(continuedNote)
        val other = h.seedRecording(otherNote)
        val base = System.currentTimeMillis() + 60_000
        val firstSavedAt = base + 1_000
        val otherSavedAt = base + 2_000
        assertTrue(h.coordinator.accountStopped(continuedNote, first.id, firstSavedAt))
        assertTrue(h.coordinator.accountStopped(otherNote, other.id, otherSavedAt))

        val binding = BoundUploadSession(
            "https://pim.example",
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        )
        val bindings = NoteSearchBindingStore(File(app.noBackupFilesDir, "note-search-bindings"))
        bindings.bind(
            continuedNote,
            binding,
            syncedRevision = h.notes.state.value.documents.getValue(continuedNote).revision,
        )
        bindings.bind(
            otherNote,
            binding,
            syncedRevision = h.notes.state.value.documents.getValue(otherNote).revision,
        )
        val search = NoteLocalSearchRepository(app.noBackupFilesDir, bindings)
        fun rowOrder() = searchLocalNoteEntries(
            search.entriesNow(binding),
            query,
            NoteSearchMatch.All,
            NoteSearchSort.RecentEdited,
        ).map { it.noteId }.filter { it == continuedNote || it == otherNote }

        assertEquals(
            "首次保存较晚的乙篇应排在甲篇之前",
            listOf(otherNote, continuedNote),
            rowOrder(),
        )

        val continued = continueSavedRecording(first)
        assertEquals("续录必须沿用原录音 ID", first.id, continued.id)
        assertTrue("续录必须确有新增音频", continued.samples > first.samples)
        val secondSavedAt = base + 3_000
        assertTrue(h.coordinator.accountStopped(continuedNote, continued.id, secondSavedAt))

        assertEquals(
            "同一录音新增样本后应按本次保存时刻把甲篇排到乙篇之前",
            listOf(continuedNote, otherNote),
            rowOrder(),
        )
        val onDisk = NoteFileStore(notesRoot).read(continuedNote)
        assertEquals(secondSavedAt, onDisk.lastEditedAtMillis)
        assertEquals(firstSavedAt, onDisk.materialSavedRecordings[first.id])
        assertEquals(continued.samples, onDisk.materialSavedSamples[first.id])

        val reopened = NoteLocalSearchRepository(
            app.noBackupFilesDir,
            NoteSearchBindingStore(File(app.noBackupFilesDir, "note-search-bindings")),
        )
        assertEquals(
            "新仓库实例从磁盘重读后仍保持续录保存时刻决定的本地行序",
            listOf(continuedNote, otherNote),
            searchLocalNoteEntries(
                reopened.entriesNow(binding),
                query,
                NoteSearchMatch.All,
                NoteSearchSort.RecentEdited,
            ).map { it.noteId }.filter { it == continuedNote || it == otherNote },
        )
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
            File(File(app.noBackupFilesDir, "note-search-bindings"), "$id.json").delete()
        }
        seededNotes.clear()
    }
}
