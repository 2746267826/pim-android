package com.pim.app.recording

import android.Manifest
import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.notes.NoteFileStore
import com.pim.app.notes.NoteMaterialSaveCoordinator
import com.pim.app.notes.NoteRepository
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class RecordingServiceRecoveryTest {
    private lateinit var app: Application
    private lateinit var root: File
    private val services = mutableListOf<RecordingService>()
    private val noteIds = mutableListOf<String>()

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        root = File(app.noBackupFilesDir, "recordings")
        root.deleteRecursively()
        shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.WAKE_LOCK,
        )
        RecordingNotifications.createChannel(app)
    }

    @After fun tearDown() {
        services.forEach { runCatching { it.onDestroy() } }
        noteIds.forEach { id ->
            File(File(app.noBackupFilesDir, "notes"), id).deleteRecursively()
            File(File(app.noBackupFilesDir, "notes/.edit-history"), "$id.json").delete()
        }
        noteIds.clear()
        root.deleteRecursively()
    }

    @Test fun captureStartFailureRetriesOnceAndLeavesAnEmptyDiagnosableSessionThatDoesNotBlockLaterMaterial() {
        val noteId = UUID.randomUUID().toString()
        val service = recordingService()
        val opens = AtomicInteger()
        service.openInput = {
            opens.incrementAndGet()
            FakePcmInput(failStart = true)
        }

        service.onStartCommand(startIntent(service, noteId), 0, 1)
        await("start failure finalized") {
            opens.get() == 2 && !service.repository.state.value.preparing &&
                service.repository.state.value.session?.phase == RecordingPhase.Interrupted
        }

        val failed = requireNotNull(service.repository.state.value.session)
        assertEquals(2, opens.get())
        assertEquals(noteId, failed.noteId)
        assertEquals(0L, failed.samples)
        assertEquals(RecordingProblem.Input, failed.problem)
        assertTrue(File(root, failed.id).isDirectory)
        val firstPlan = service.repository.materialPlan(noteId)
        assertTrue(firstPlan.included.isEmpty())
        assertEquals(listOf(failed.id), firstPlan.excluded.map { it.id })

        service.repository.start(noteId)
        service.repository.append(shortArrayOf(7, 8, 9), 3)
        service.repository.finish()
        val laterPlan = service.repository.materialPlan(noteId)
        assertEquals(1, laterPlan.included.size)
        assertEquals(3L, laterPlan.included.single().samples)
        assertEquals(listOf(failed.id), laterPlan.excluded.map { it.id })
        assertEquals(laterPlan.included.map { it.id }, service.repository.materialSessions(noteId).map { it.id })
    }

    @Test fun pauseResumeStartFailureReopensOnceAndAutoContinuesTheSameUserRecording() {
        val noteId = UUID.randomUUID().toString()
        val service = recordingService()
        val inputs = mutableListOf<FakePcmInput>()
        service.openInput = {
            val fake = FakePcmInput(samplesAvailable = 1)
            synchronized(inputs) { inputs += fake }
            fake
        }

        service.onStartCommand(startIntent(service, noteId), 0, 1)
        await("first sample captured") {
            (service.repository.state.value.session?.samples ?: 0L) > 0L
        }
        val id = requireNotNull(service.repository.state.value.session).id
        assertEquals(1, inputs.size)

        service.onStartCommand(commandIntent(service, RecordingController.PAUSE, id), 0, 2)
        await("recording paused") {
            service.repository.state.value.session?.phase == RecordingPhase.Paused && inputs[0].pauseCount > 0
        }
        // The capture loop is blocked on commands.receive() while paused, so toggle the fake
        // microphone before sending RESUME.
        inputs.single().failStart = true
        service.onStartCommand(commandIntent(service, RecordingController.RESUME, id), 0, 3)
        await("automatic continuation") {
            synchronized(inputs) { inputs.size == 2 } && service.repository.state.value.autoResumed &&
                service.repository.state.value.session?.id == id &&
                service.repository.state.value.session?.phase == RecordingPhase.Recording &&
                service.repository.state.value.session?.currentSegment == 2
        }
        synchronized(inputs) { assertTrue(inputs[0].closed) }
        await("second segment captured") {
            service.repository.state.value.session?.chunks?.any { it.segment == 2 } == true
        }

        service.onStartCommand(commandIntent(service, RecordingController.FINISH, id), 0, 4)
        await("recording completed") { service.repository.state.value.session?.phase == RecordingPhase.Completed }
        val saved = requireNotNull(service.repository.state.value.session)
        assertEquals(id, saved.id)
        assertEquals(noteId, saved.noteId)
        assertEquals(listOf(1, 2), saved.chunks.map { it.segment }.distinct())
        assertEquals(1, root.listFiles().orEmpty().count { it.isDirectory })
        assertEquals(listOf(id), service.repository.materialSessions(noteId).map { it.id })
    }

    @Test fun manualContinueKeepsTheSameRecordingNoteAndSingleUserNumberAtServiceLevel() {
        val noteId = UUID.randomUUID().toString()
        val first = RecordingEngine(RecordingFileStore(root), noteId = noteId).apply {
            append(ShortArray(800) { 1 }, 800)
            finish(RecordingProblem.Input)
        }.session
        val service = recordingService()
        service.openInput = { FakePcmInput(samplesAvailable = 800) }

        service.onStartCommand(continueIntent(service, first.id, noteId), 0, 1)
        await("manual continuation active") {
            service.repository.state.value.session?.id == first.id &&
                service.repository.state.value.session?.phase == RecordingPhase.Recording &&
                !service.repository.state.value.preparing
        }
        assertEquals(noteId, service.repository.state.value.session?.noteId)
        assertFalse(service.repository.state.value.autoResumed)
        assertEquals(2, service.repository.state.value.session?.currentSegment)
        await("continued segment captured") {
            service.repository.state.value.session?.chunks?.any { it.segment == 2 } == true
        }

        service.onStartCommand(commandIntent(service, RecordingController.FINISH, first.id), 0, 2)
        await("manual continuation completed") {
            service.repository.state.value.session?.phase == RecordingPhase.Completed
        }
        val saved = requireNotNull(service.repository.state.value.session)
        assertEquals(first.id, saved.id)
        assertEquals(listOf(1, 2), saved.chunks.map { it.segment }.distinct())
        assertEquals(1, root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun userStopPersistsTheSaveClockWithTheSessionIdentityBeforeServiceStops() {
        val notes = NoteRepository(app)
        val noteId = runBlocking {
            notes.initialize()
            notes.create().also { notes.checkpoint(it) }
        }
        noteIds += noteId
        val recordings = RecordingRepository(app)
        val service = Robolectric.buildService(RecordingService::class.java).get().apply {
            repository = recordings
            materialSaves = NoteMaterialSaveCoordinator(notes, recordings) { emptyMap() }
        }.also { services += it }
        service.openInput = { FakePcmInput(samplesAvailable = 800) }

        service.onStartCommand(startIntent(service, noteId), 0, 1)
        await("recording has samples") { (recordings.state.value.session?.samples ?: 0L) > 0L }
        val sessionId = requireNotNull(recordings.state.value.session).id
        val before = requireNotNull(notes.state.value.documents.getValue(noteId).lastEditedAtMillis)
        val requestedAt = System.currentTimeMillis()

        service.onStartCommand(commandIntent(service, RecordingController.FINISH, sessionId), 0, 2)
        await("user stop advanced the note clock") {
            notes.state.value.documents.getValue(noteId).lastEditedAtMillis?.let { it > before } == true
        }
        val saved = notes.state.value.documents.getValue(noteId)
        val savedAt = requireNotNull(saved.materialSavedRecordings[sessionId])
        assertEquals("编辑时钟应与会话保存时钟同源", savedAt, saved.lastEditedAtMillis)
        assertTrue("保存时钟应取用户按下结束的时刻", savedAt >= requestedAt)
        assertFalse("停止录音不得结束整篇", saved.source.containsKey("endedAtMillis"))
        assertEquals(RecordingPhase.Completed, recordings.state.value.session?.phase)
        val stopped = requireNotNull(recordings.state.value.session)

        val onDisk = NoteFileStore(File(app.noBackupFilesDir, "notes")).read(noteId)
        assertEquals(savedAt, onDisk.lastEditedAtMillis)
        assertEquals(mapOf(sessionId to savedAt), onDisk.materialSavedRecordings)
        assertEquals(mapOf(sessionId to stopped.samples), onDisk.materialSavedSamples)
    }

    @Test fun continuingASavedInterruptedRecordingAdvancesOnlyForActuallyNewAudio() {
        val notes = NoteRepository(app)
        val noteId = runBlocking {
            notes.initialize()
            notes.create().also { notes.checkpoint(it) }
        }
        noteIds += noteId
        val recordings = RecordingRepository(app)
        val coordinator = NoteMaterialSaveCoordinator(notes, recordings) { emptyMap() }
        val first = RecordingEngine(RecordingFileStore(root), noteId = noteId).apply {
            append(ShortArray(800) { 1 }, 800)
            finish(RecordingProblem.Input)
        }.session
        val created = requireNotNull(notes.state.value.documents.getValue(noteId).createdAtMillis)
        val firstSaveAt = System.currentTimeMillis() + 1
        runBlocking { coordinator.accountWholeNoteFinish(noteId, firstSaveAt) }
        val firstSaved = notes.state.value.documents.getValue(noteId)
        assertEquals(firstSaveAt, firstSaved.lastEditedAtMillis)
        assertEquals(mapOf(first.id to first.samples), firstSaved.materialSavedSamples)
        assertEquals(created, firstSaved.createdAtMillis)
        Thread.sleep(20)

        val service = Robolectric.buildService(RecordingService::class.java).get().apply {
            repository = recordings
            materialSaves = coordinator
            openInput = { FakePcmInput(samplesAvailable = 800) }
        }.also { services += it }
        service.onStartCommand(continueIntent(service, first.id, noteId), 0, 1)
        await("continued segment captured") {
            recordings.state.value.session?.let {
                it.id == first.id && it.phase == RecordingPhase.Recording &&
                    it.samples > first.samples
            } == true
        }
        val continued = requireNotNull(recordings.state.value.session)
        assertEquals(2, continued.currentSegment)
        service.onStartCommand(commandIntent(service, RecordingController.FINISH, first.id), 0, 2)
        await("continued recording completed") {
            recordings.state.value.session?.phase == RecordingPhase.Completed
        }
        val stopped = requireNotNull(recordings.state.value.session)
        val second = notes.state.value.documents.getValue(noteId)
        assertEquals("录音账本保留首次计入时刻", firstSaveAt, second.materialSavedRecordings.getValue(first.id))
        val secondSaveAt = requireNotNull(second.lastEditedAtMillis)
        assertTrue("同会话新增音频后必须再次推进", secondSaveAt > firstSaveAt)
        assertEquals("本次保存时刻必须写入编辑时钟", secondSaveAt, second.lastEditedAtMillis)
        assertEquals(stopped.samples, second.materialSavedSamples.getValue(first.id))
        assertEquals(first.id, stopped.id)
        assertEquals(created, second.createdAtMillis)
        assertEquals(listOf(1, 2), stopped.chunks.map { it.segment }.distinct())
        assertTrue(stopped.samples > first.samples)

        val finishAt = secondSaveAt + 1_000
        runBlocking { coordinator.accountWholeNoteFinish(noteId, finishAt) }
        val finished = notes.state.value.documents.getValue(noteId)
        assertEquals("整篇组包同一份音频不得再次推进", secondSaveAt, finished.lastEditedAtMillis)
        assertEquals(firstSaveAt, finished.materialSavedRecordings.getValue(first.id))
        assertEquals(stopped.samples, finished.materialSavedSamples[first.id])

        val onDisk = NoteFileStore(File(app.noBackupFilesDir, "notes")).read(noteId)
        assertEquals(secondSaveAt, onDisk.lastEditedAtMillis)
        assertEquals(created, onDisk.createdAtMillis)
        assertEquals(mapOf(first.id to firstSaveAt), onDisk.materialSavedRecordings)
        assertEquals(mapOf(first.id to stopped.samples), onDisk.materialSavedSamples)
    }

    private fun recordingService(): RecordingService {
        val recordings = RecordingRepository(app)
        return Robolectric.buildService(RecordingService::class.java).get().apply {
            repository = recordings
            materialSaves = NoteMaterialSaveCoordinator(NoteRepository(app), recordings) { emptyMap() }
        }.also { services += it }
    }

    private fun startIntent(service: RecordingService, noteId: String) =
        Intent(service, RecordingService::class.java)
            .setAction(RecordingController.START)
            .putExtra(RecordingController.NOTE, noteId)

    private fun continueIntent(service: RecordingService, sessionId: String, noteId: String) =
        Intent(service, RecordingService::class.java)
            .setAction(RecordingController.CONTINUE)
            .putExtra(RecordingController.SESSION, sessionId)
            .putExtra(RecordingController.NOTE, noteId)

    private fun commandIntent(service: RecordingService, action: String, sessionId: String) =
        Intent(service, RecordingService::class.java)
            .setAction(action)
            .putExtra(RecordingController.SESSION, sessionId)

    private fun await(description: String, timeoutMillis: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) fail("Timed out waiting for $description")
            Thread.sleep(10)
        }
    }

    private class FakePcmInput(
        @Volatile var failStart: Boolean = false,
        samplesAvailable: Int = 0,
    ) : PcmInput {
        private var samples = samplesAvailable
        @Volatile var closed = false
            private set
        @Volatile var pauseCount = 0
            private set

        override fun start() {
            if (failStart) throw IllegalStateException("Synthetic microphone start failure")
        }

        override fun pause() { pauseCount += 1 }

        override fun read(buffer: ShortArray): Int {
            if (samples <= 0) {
                Thread.sleep(2)
                return 0
            }
            val count = minOf(samples, buffer.size)
            for (index in 0 until count) buffer[index] = 1
            samples -= count
            return count
        }

        override fun close() {
            closed = true
        }
    }
}
