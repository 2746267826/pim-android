package com.pim.app.recording

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
        AndroidRecordingEndSignalStore.JOB_IDS.forEach { jobId ->
            scheduler.getPendingJob(jobId)?.let { job ->
                assertTrue(
                    "a cleared signal is persisted as an empty generation, not as a stale id",
                    AndroidRecordingEndSignalStore.sessionIds(job.extras).isEmpty(),
                )
            }
        }

        val restarted = RecordingRepository(RecordingFileStore(root, AndroidRecordingEndSignalStore(context)))
        restarted.initialize()
        val savedPlan = restarted.materialPlan(noteId)
        assertEquals(listOf(paused.id), savedPlan.included.map { it.id })
        assertTrue(savedPlan.excluded.isEmpty())
        assertEquals(0, savedPlan.skippedRecordings)
    }

    @Test fun generationProtocolClearsOneSessionAndIgnoresAStaleExecutedJob() {
        val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        val store = AndroidRecordingEndSignalStore(context)
        try {
            store.mark(a)
            store.mark(b)
            val stale = requireNotNull(scheduler.getPendingJob(AndroidRecordingEndSignalStore.JOB_ID))
            val staleGeneration = requireNotNull(AndroidRecordingEndSignalStore.generation(stale.extras))
            val staleIds = AndroidRecordingEndSignalStore.sessionIds(stale.extras)
            assertEquals(setOf(a, b), staleIds)

            store.clear(a)
            assertFalse("a cleared id must not stay readable through an older slot", store.contains(a))
            assertTrue(store.contains(b))
            AndroidRecordingEndSignalStore.JOB_IDS.forEach { jobId ->
                val job = requireNotNull(scheduler.getPendingJob(jobId)) {
                    "both system slots must hold the cleared generation"
                }
                assertEquals(setOf(b), AndroidRecordingEndSignalStore.sessionIds(job.extras))
                assertTrue(
                    AndroidRecordingEndSignalStore.generation(job.extras)!! > staleGeneration,
                )
            }

            assertEquals(
                EndSignalJobReconcile.Done,
                store.reconcileExecutedJob(
                    AndroidRecordingEndSignalStore.JOB_ID,
                    staleGeneration,
                    staleIds,
                ),
            )
            assertFalse("a stale executed job must not replay a cleared id", store.contains(a))
            assertTrue(store.contains(b))
        } finally {
            store.clearAll()
        }
    }

    @Test fun platformCallbackCannotResurrectAConcurrentClear() {
        runPlatformInterleaving(
            mutation = { store, a, _ -> store.clear(a) },
            expectedPresent = emptySet(),
        )
    }

    @Test fun platformCallbackCannotDropAConcurrentMark() {
        runPlatformInterleaving(
            mutation = { store, _, b -> store.mark(b) },
            expectedPresent = setOf("a", "b"),
        )
    }

    private fun runPlatformInterleaving(
        mutation: (RecordingEndSignalStore, String, String) -> Unit,
        expectedPresent: Set<String>,
    ) {
        val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
        val control = BlockingJobScheduler(scheduler)
        val callbackStore = AndroidRecordingEndSignalStore(context, control)
        val mutationStore = AndroidRecordingEndSignalStore(context, control)
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        val executor = Executors.newFixedThreadPool(2)
        try {
            callbackStore.mark(a)
            control.blockNextSchedule(AndroidRecordingEndSignalStore.JOB_ID)
            val callback = executor.submit<EndSignalJobReconcile> {
                callbackStore.reconcileExecutedJob(
                    AndroidRecordingEndSignalStore.JOB_ID,
                    null,
                    null,
                )
            }
            assertTrue(
                "the callback must pause between its system read and its slot write",
                control.awaitScheduleBlocked(),
            )

            val mutationStarted = CountDownLatch(1)
            val mutationThread = AtomicReference<Thread>()
            val mutationFuture = executor.submit {
                mutationThread.set(Thread.currentThread())
                mutationStarted.countDown()
                mutation(mutationStore, a, b)
            }
            assertTrue(mutationStarted.await(5, TimeUnit.SECONDS))
            val blockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (mutationThread.get()?.state != Thread.State.BLOCKED &&
                System.nanoTime() < blockedDeadline
            ) {
                Thread.sleep(10)
            }
            assertEquals(
                "the mutation must be waiting for the callback's shared monitor",
                Thread.State.BLOCKED,
                mutationThread.get()?.state,
            )
            val mutationCompletedBeforeRelease = try {
                mutationFuture.get(1, TimeUnit.SECONDS)
                true
            } catch (_: TimeoutException) {
                false
            }

            control.releaseSchedule()
            assertEquals(EndSignalJobReconcile.Done, callback.get(10, TimeUnit.SECONDS))
            if (!mutationCompletedBeforeRelease) mutationFuture.get(10, TimeUnit.SECONDS)
            assertFalse(
                "a platform mutation must wait for the callback's whole read-modify-write",
                mutationCompletedBeforeRelease,
            )
            val snapshot = AndroidRecordingEndSignalStore(context).snapshot()
            assertTrue(snapshot is RecordingEndSignalSnapshot.Known)
            assertEquals(
                expectedPresent.map { if (it == "a") a else b }.toSet(),
                (snapshot as RecordingEndSignalSnapshot.Known).sessionIds,
            )
        } finally {
            control.releaseSchedule()
            executor.shutdownNow()
            AndroidRecordingEndSignalStore(context).clearAll()
        }
    }

    @Test fun uncheckpointedFirstChunkUsesTheSystemSignalAndRecoveredSamples() {
        val noteId = UUID.randomUUID().toString()
        val isolatedRoot = File(
            context.noBackupFilesDir,
            "c05-end-signal-precheckpoint-${UUID.randomUUID()}",
        ).apply { check(mkdirs()) }
        try {
            val setupStore = RecordingFileStore(isolatedRoot, AndroidRecordingEndSignalStore(context))
            val engine = RecordingEngine(setupStore, noteId = noteId)
            engine.append(
                ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 17 },
                RecordingPolicy.SAMPLE_RATE / 10,
            )
            val session = engine.session
            val manifest = requireNotNull(
                setupStore.archives(recover = false).single { it.id == session.id }.session,
            )
            assertEquals("the durable manifest must still report zero samples", 0L, manifest.samples)
            val audio = setupStore.audioFile(session.id, session.chunks.single())
            val originalBytes = audio.readBytes()
            AndroidRecordingEndSignalStore(context).mark(session.id)

            val cold = RecordingRepository(
                RecordingFileStore(isolatedRoot, AndroidRecordingEndSignalStore(context)),
            )
            cold.initialize()
            val recovered = requireNotNull(cold.state.value.session)
            assertEquals(session.id, recovered.id)
            assertEquals(RecordingPhase.Interrupted, recovered.phase)
            assertEquals(RecordingProblem.Storage, recovered.problem)
            assertTrue(recovered.finalSavePending)
            assertFalse(recovered.materializable)
            assertEquals(RecordingPolicy.SAMPLE_RATE / 10L, recovered.samples)
            val repairedBytes = audio.readBytes()
            assertEquals(originalBytes.size, repairedBytes.size)
            assertArrayEquals(
                "the uncheckpointed PCM payload must survive recovery",
                originalBytes.copyOfRange(44, originalBytes.size),
                repairedBytes.copyOfRange(44, repairedBytes.size),
            )
            PcmWavFile.validate(audio, RecordingPolicy.SAMPLE_RATE / 10L)

            val plan = cold.materialPlan(noteId)
            assertTrue(plan.included.isEmpty())
            assertEquals(listOf(session.id), plan.excluded.map { it.id })
            assertEquals(1, plan.skippedRecordings)
        } finally {
            isolatedRoot.deleteRecursively()
        }
    }

    private class BlockingJobScheduler(
        private val delegate: JobScheduler,
    ) : RecordingEndSignalScheduler {
        private val blockedJob = AtomicInteger(-1)
        private val scheduleBlocked = CountDownLatch(1)
        private val scheduleReleased = CountDownLatch(1)

        fun blockNextSchedule(jobId: Int) = blockedJob.set(jobId)

        fun awaitScheduleBlocked(): Boolean = scheduleBlocked.await(15, TimeUnit.SECONDS)

        fun releaseSchedule() = scheduleReleased.countDown()

        override fun schedule(job: JobInfo): Int {
            if (blockedJob.compareAndSet(job.id, -1)) {
                scheduleBlocked.countDown()
                check(scheduleReleased.await(15, TimeUnit.SECONDS)) {
                    "timed out waiting to release the platform interleaving"
                }
            }
            return delegate.schedule(job)
        }

        override fun cancel(jobId: Int) = delegate.cancel(jobId)

        override fun pending(jobId: Int): JobInfo? = delegate.getPendingJob(jobId)

        override fun allPendingJobs(): List<JobInfo>? = delegate.allPendingJobs
    }
}
