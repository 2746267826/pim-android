package com.pim.app.recording

import android.app.job.JobScheduler
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingEndSignalPlatformTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var root: File
    private lateinit var signals: AndroidRecordingEndSignalStore

    @Before fun setUp() {
        signals = AndroidRecordingEndSignalStore(context)
        signals.clearAll()
        root = File(context.noBackupFilesDir, "c05-end-signal-${UUID.randomUUID()}").apply {
            check(mkdirs())
        }
    }

    @After fun tearDown() {
        signals.clearAll()
        if (::root.isInitialized) root.deleteRecursively()
    }

    @Test fun persistedSystemJobCarriesEndSignalAcrossFreshAdaptersAndRepositoryColdStart() {
        val noteId = UUID.randomUUID().toString()
        val setupStore = RecordingFileStore(root, AndroidRecordingEndSignalStore(context))
        val engine = RecordingEngine(setupStore, noteId = noteId)
        engine.append(
            ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 11 },
            RecordingPolicy.SAMPLE_RATE / 10,
        )
        engine.pause()
        val paused = engine.session
        val audio = setupStore.audioFile(paused.id, requireNotNull(paused.chunks.singleOrNull()))
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)

        AndroidRecordingEndSignalStore(context).mark(paused.id)

        val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
        AndroidRecordingEndSignalStore.JOB_IDS.forEach { jobId ->
            val job = requireNotNull(scheduler.getPendingJob(jobId)) {
                "persisted system end signal job $jobId must be pending"
            }
            assertTrue(job.isPersisted)
            assertEquals(setOf(paused.id), AndroidRecordingEndSignalStore.sessionIds(job.extras))
        }
        assertTrue(AndroidRecordingEndSignalStore(context).contains(paused.id))

        val coldStore = RecordingFileStore(root, AndroidRecordingEndSignalStore(context))
        val cold = RecordingRepository(coldStore)
        cold.initialize()
        val recovered = requireNotNull(cold.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertTrue(recovered.finalSavePending)
        assertFalse(recovered.materializable)
        assertTrue(recovered.canContinue)
        assertEquals(originalSamples, recovered.samples)
        assertArrayEquals(originalBytes, audio.readBytes())
        PcmWavFile.validate(audio, originalSamples)

        val plan = cold.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(paused.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)
        assertEquals(
            "继续本次录音",
            RecordingNotifications.build(context, cold.state.value).actions.single().title.toString(),
        )

        val retryStore = RecordingFileStore(root, AndroidRecordingEndSignalStore(context))
        val retry = RecordingEngine.reopen(retryStore, recovered)
        retry.reopenInterrupted()
        retry.append(
            ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 13 },
            RecordingPolicy.SAMPLE_RATE / 10,
        )
        retry.finish()

        val completed = requireNotNull(retryStore.archives(recover = false).single().session)
        assertEquals(RecordingPhase.Completed, completed.phase)
        assertNull(completed.problem)
        assertFalse(completed.finalSavePending)
        assertTrue(completed.materializable)
        assertArrayEquals(
            originalBytes,
            retryStore.audioFile(
                completed.id,
                requireNotNull(completed.chunks.firstOrNull { it.segment == 1 && it.samples > 0 }),
            ).readBytes(),
        )
        assertFalse(AndroidRecordingEndSignalStore(context).contains(paused.id))
        assertNull(scheduler.getPendingJob(AndroidRecordingEndSignalStore.JOB_ID))
        assertNull(scheduler.getPendingJob(AndroidRecordingEndSignalStore.JOB_ID_BACKUP))

        val restarted = RecordingRepository(RecordingFileStore(root, AndroidRecordingEndSignalStore(context)))
        restarted.initialize()
        val savedPlan = restarted.materialPlan(noteId)
        assertEquals(listOf(paused.id), savedPlan.included.map { it.id })
        assertTrue(savedPlan.excluded.isEmpty())
        assertEquals(0, savedPlan.skippedRecordings)
    }
}
