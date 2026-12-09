package com.pim.app.recording

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.notes.NoteMaterialSaveCoordinator
import com.pim.app.notes.NoteRepository
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class RecordingEndSignalReviewRegressionTest {
    private lateinit var app: Application
    private lateinit var base: File
    private lateinit var root: File
    private val services = mutableListOf<RecordingService>()

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        base = File(app.noBackupFilesDir, "c05-review-${UUID.randomUUID()}").apply {
            check(mkdirs())
        }
        root = File(base, "recordings").apply { check(mkdirs()) }
        shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.WAKE_LOCK,
        )
        RecordingNotifications.createChannel(app)
    }

    @After fun tearDown() {
        services.forEach { runCatching { it.onDestroy() } }
        services.clear()
        base.deleteRecursively()
    }

    @Test fun api34JobSchedulerNullOnBinderFailureIsUnknownAndKeepsMaterialExcluded() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(RecordingFileStore(root, signals), noteId, 3)
        signals.mark(paused.id)

        scheduler.binderFailure = true
        assertEquals(
            "API 34 JobSchedulerImpl returns null when its binder call fails",
            RecordingEndSignalSnapshot.Unknown,
            signals.snapshot(),
        )
        assertThrows(IOException::class.java) { signals.mark(UUID.randomUUID().toString()) }

        val cold = RecordingRepository(RecordingFileStore(root, signals))
        cold.initialize()
        val recovered = requireNotNull(cold.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertTrue(recovered.finalSavePending)
        assertFalse(recovered.materializable)
        val plan = cold.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(paused.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)
        assertEquals(setOf(paused.id), scheduler.ids(AndroidRecordingEndSignalStore.JOB_ID_BACKUP))

        scheduler.binderFailure = false
        assertEquals(
            RecordingEndSignalSnapshot.Known(setOf(paused.id)),
            signals.snapshot(),
        )
    }

    @Test fun binderNullForLatestBusinessSlotIsUnknownAndExcludesPausedMaterial() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val store = RecordingFileStore(root, signals)
        val olderNoteId = UUID.randomUUID().toString()
        val noteId = UUID.randomUUID().toString()
        val older = pausedSession(store, olderNoteId, 17)
        val newer = pausedSession(store, noteId, 19)
        signals.mark(older.id)

        val oldGeneration = checkNotNull(
            AndroidRecordingEndSignalStore.generation(
                checkNotNull(scheduler.raw(AndroidRecordingEndSignalStore.JOB_ID)).extras,
            ),
        )
        scheduler.put(
            AndroidRecordingEndSignalStore.buildJob(
                app,
                AndroidRecordingEndSignalStore.JOB_ID_BACKUP,
                setOf(older.id, newer.id),
                oldGeneration + 1,
            ),
        )
        scheduler.nullPendingFor = AndroidRecordingEndSignalStore.JOB_ID_BACKUP
        scheduler.probeReadCount.set(0)

        assertEquals(
            "a missing latest business slot is unknown even when both probes succeed",
            RecordingEndSignalSnapshot.Unknown,
            signals.snapshot(),
        )
        assertEquals("the readable probe was checked before and after the null", 4, scheduler.probeReadCount.get())

        val cold = RecordingRepository(store)
        cold.initialize()
        val archive = cold.state.value.archives.single { it.id == newer.id }
        val projected = requireNotNull(archive.session)
        assertTrue(archive.unavailable)
        assertFalse(archive.damaged)
        assertEquals(RecordingProblem.Storage, projected.problem)
        assertTrue(projected.finalSavePending)
        assertFalse(projected.materializable)
        assertNotEquals(RecordingProblem.ProcessEnded, projected.problem)
        val plan = cold.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(newer.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)
    }

    @Test fun rescanAfterOldArchiveIoFailureDoesNotInterruptLiveSession() {
        val store = RecordingFileStore(root)
        val old = pausedSession(store, UUID.randomUUID().toString(), 23)
        store.manifestReadBlockedForTest = { folder -> folder.name == old.id }
        val repository = RecordingRepository(store)
        repository.initialize()
        assertTrue(repository.state.value.recoveryPending)
        assertTrue(repository.state.value.archives.single { it.id == old.id }.unavailable)

        val noteId = UUID.randomUUID().toString()
        val input = FirstSampleThenBlockingPcmInput()
        val service = recordingService(repository, input)
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        try {
            val live = awaitState("the new recording has samples", repository) {
                it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
            }.session!!
            assertTrue(input.awaitBlocked())
            assertTrue(File(root, live.id).setLastModified(System.currentTimeMillis() + 60_000L))

            repository.initialize()

            val afterRescan = requireNotNull(repository.state.value.session)
            assertEquals(live.id, afterRescan.id)
            assertEquals(RecordingPhase.Recording, afterRescan.phase)
            assertTrue(afterRescan.active)
            val planAttempt = runCatching { repository.materialPlan(noteId) }
            assertTrue("an active recording must not be offered as material", planAttempt.isFailure)
            assertTrue(planAttempt.exceptionOrNull() is IllegalStateException)
            val durable = requireNotNull(
                RecordingFileStore(root).archives(recover = false).single { it.id == live.id }.session,
            )
            assertEquals(RecordingPhase.Recording, durable.phase)
        } finally {
            input.release()
            awaitState("the live recording settles after input release", repository) {
                !it.active && !it.preparing
            }
        }
    }

    @Test fun committedInputInterruptionOutranksOlderFinishSignalWithoutPendingSave() {
        val signals = FakeRecordingEndSignalStore()
        val store = RecordingFileStore(root, signals)
        val repository = RecordingRepository(store)
        val input = CheckpointThenFailingPcmInput()
        val service = recordingService(repository, input)
        val inputOpenCount = AtomicInteger()
        service.openInput = { _ ->
            if (inputOpenCount.incrementAndGet() == 1) input
            else throw IllegalStateException("the synthetic automatic retry cannot reopen input")
        }
        val noteId = UUID.randomUUID().toString()
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        val active = awaitState("the recording reaches a committed checkpoint", repository) {
            it.session?.let { session ->
                session.phase == RecordingPhase.Recording &&
                    session.samples >= RecordingPolicy().checkpointSamples
            } == true && !it.preparing
        }.session!!
        assertTrue("the next input read must be blocked", input.awaitBlocked())

        val notification = RecordingNotifications.build(app, repository.state.value)
        service.onStartCommand(actionIntent(notification, 1), 0, 2)
        assertEquals(setOf(active.id), signals.ids())
        input.release()
        val interrupted = awaitState("the blocked read submits an Input interruption", repository) {
            it.session?.let { session ->
                session.id == active.id && session.phase == RecordingPhase.Interrupted &&
                    session.problem == RecordingProblem.Input && !session.finalSavePending
            } == true && !it.preparing
        }.session!!
        assertTrue(interrupted.materializable)
        assertEquals(2, inputOpenCount.get())

        val cold = RecordingRepository(RecordingFileStore(root, signals))
        cold.initialize()
        val recovered = requireNotNull(cold.state.value.session)
        assertEquals(active.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Input, recovered.problem)
        assertFalse(recovered.finalSavePending)
        assertTrue(recovered.materializable)
        assertEquals(listOf(active.id), cold.materialPlan(noteId).included.map { it.id })
        assertEquals(0, cold.materialPlan(noteId).skippedRecordings)
        assertEquals(setOf(active.id), signals.ids())
    }

    @Test fun wavAttributeIoFailureIsUnavailableAndConfirmedMissingFileIsDamaged() {
        val signals = FakeRecordingEndSignalStore()
        val store = RecordingFileStore(root, signals)
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(store, noteId, 29)
        signals.mark(paused.id)
        val audio = store.audioFile(paused.id, requireNotNull(paused.chunks.singleOrNull()))
        store.wavAttributeResultForTest = { file ->
            if (file.path == audio.path) PcmWavAttributeResult.Unavailable(IOException("EIO while reading WAV attributes"))
            else null
        }

        val repository = RecordingRepository(store)
        repository.initialize()
        val unavailable = repository.state.value.archives.single { it.id == paused.id }
        assertFalse(unavailable.damaged)
        assertTrue(unavailable.unavailable)
        assertTrue(signals.contains(paused.id))
        assertEquals(RecordingPhase.Paused, durableSession(paused.id).phase)
        assertTrue(repository.materialPlan(noteId).included.isEmpty())

        store.wavAttributeResultForTest = null
        repository.initialize()
        val recovered = requireNotNull(repository.state.value.archives.single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertTrue(recovered.finalSavePending)
        assertFalse(recovered.materializable)
        assertTrue(signals.contains(paused.id))
        assertEquals(1, repository.materialPlan(noteId).skippedRecordings)

        val damaged = pausedSession(store, UUID.randomUUID().toString(), 31)
        signals.mark(damaged.id)
        assertTrue(store.audioFile(damaged.id, requireNotNull(damaged.chunks.singleOrNull())).delete())
        val damagedRepository = RecordingRepository(store)
        damagedRepository.initialize()
        val confirmed = damagedRepository.state.value.archives.single { it.id == damaged.id }
        assertTrue(confirmed.damaged)
        assertEquals(RecordingProblem.Damaged, confirmed.session?.problem)
        assertFalse("confirmed missing audio releases its obsolete end signal", signals.contains(damaged.id))
    }

    @Test fun repeatedMarkAfterPartialCommitRetriesBothSlots() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        signals.mark(a)

        scheduler.failScheduleFor = AndroidRecordingEndSignalStore.JOB_ID
        assertThrows(IOException::class.java) { signals.mark(b) }
        assertEquals(
            setOf(a, b),
            scheduler.ids(AndroidRecordingEndSignalStore.JOB_ID_BACKUP),
        )
        assertThrows(
            "a partial first write must not turn the next mark into a no-op",
            IOException::class.java,
        ) { signals.mark(b) }

        scheduler.failScheduleFor = null
        signals.mark(b)
        assertBothSlots(scheduler, setOf(a, b))
    }

    @Test fun repeatedClearAfterPartialCommitRetriesBothSlots() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        signals.mark(a)
        signals.mark(b)

        scheduler.failScheduleFor = AndroidRecordingEndSignalStore.JOB_ID_BACKUP
        assertThrows(IOException::class.java) { signals.clear(a) }
        assertThrows(
            "a partial first clear must not turn the next clear into a no-op",
            IOException::class.java,
        ) { signals.clear(a) }

        scheduler.failScheduleFor = null
        signals.clear(a)
        assertBothSlots(scheduler, setOf(b))
    }

    @Test fun repeatedRetainAfterPartialCommitRetriesBothSlots() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        signals.mark(a)
        signals.mark(b)

        scheduler.failScheduleFor = AndroidRecordingEndSignalStore.JOB_ID_BACKUP
        assertThrows(IOException::class.java) { signals.retain(setOf(b)) }
        assertThrows(
            "a partial first retain must not turn the next retain into a no-op",
            IOException::class.java,
        ) { signals.retain(setOf(b)) }

        scheduler.failScheduleFor = null
        signals.retain(setOf(b))
        assertBothSlots(scheduler, setOf(b))
    }

    @Test fun finishEntryFailureIsNotWashedIntoSuccessByTheConsumer() {
        val signals = FakeRecordingEndSignalStore()
        val store = RecordingFileStore(root, signals)
        val repository = RecordingRepository(store)
        val service = recordingService(repository, FakePcmInput())
        service.onStartCommand(startIntent(service, null), 0, 1)
        awaitState("recording has samples", repository) {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val active = RecordingNotifications.build(app, repository.state.value)
        service.onStartCommand(actionIntent(active, 0), 0, 2)
        val paused = awaitState("recording paused", repository) {
            it.session?.let { session -> session.phase == RecordingPhase.Paused } == true
        }.session!!

        signals.failNextMark = true
        val pausedNotification = RecordingNotifications.build(app, repository.state.value)
        service.onStartCommand(actionIntent(pausedNotification, 1), 0, 3)
        val settled = awaitState("finish action settles", repository) {
            it.session?.let { session -> session.id == paused.id && !session.active } == true &&
                !it.preparing
        }.session!!

        assertEquals(
            "the second consumer call must not turn a rejected entry signal into success",
            RecordingPhase.Interrupted,
            settled.phase,
        )
        assertEquals(RecordingProblem.Storage, settled.problem)
        assertTrue(settled.finalSavePending)
        assertEquals(1, signals.markAttempts.get())
    }

    @Test fun staleExecutedJobCannotResurrectAConcurrentClear() {
        runReconcileInterleaving(
            mutation = { store, a, _ -> store.clear(a) },
            expectedPresent = emptySet(),
        )
    }

    @Test fun staleExecutedJobCannotDropAConcurrentMark() {
        runReconcileInterleaving(
            mutation = { store, _, b -> store.mark(b) },
            expectedPresent = setOf("a", "b"),
        )
    }

    @Test fun retryOutcomeRequestsPlatformRescheduleAndStopKeepsIt() {
        val service = Robolectric.buildService(RecordingEndSignalJobService::class.java).get()
        val platform = FakeJobPlatform(EndSignalJobReconcile.Retry)
        service.platform = platform
        val params = newJobParameters()

        assertTrue(service.onStartJob(params))
        assertTrue(
            "Retry must call jobFinished(params, true), not leave an unfinished job",
            platform.finished,
        )
        assertTrue(platform.wantsReschedule)
        assertTrue("an interrupted retry must remain reschedulable", service.onStopJob(params))
    }

    @Test fun completedReconcileFinishesWithoutRescheduleOrStopRetry() {
        val service = Robolectric.buildService(RecordingEndSignalJobService::class.java).get()
        val platform = FakeJobPlatform(EndSignalJobReconcile.Done)
        service.platform = platform
        val params = newJobParameters()

        assertFalse(service.onStartJob(params))
        assertFalse("a completed reconcile must not call jobFinished", platform.finished)
        assertFalse("a completed reconcile must not request a stop retry", service.onStopJob(params))
    }

    @Test fun manifestPermissionFailureKeepsTheSignalAndConvergesAfterRestore() {
        val signals = FakeRecordingEndSignalStore()
        val store = RecordingFileStore(root, signals)
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(store, noteId, 5)
        signals.mark(paused.id)
        val manifest = File(File(root, paused.id), "manifest.json")
        val original = posixPermissions(manifest)
        assumeTrue("POSIX file permissions are required", original != null)
        Files.setPosixFilePermissions(manifest.toPath(), emptySet())
        assumeTrue(
            "the test process must actually be denied manifest reads",
            runCatching { manifest.inputStream().use { it.read() } }.isFailure,
        )

        val repository = RecordingRepository(store)
        try {
            repository.initialize()
            assertTrue(
                "an EACCES manifest open is not proof that the archive is corrupt",
                signals.contains(paused.id),
            )
            assertTrue(repository.materialPlan(noteId).included.isEmpty())
        } finally {
            restorePermissions(manifest, checkNotNull(original))
        }

        repository.initialize()
        val recovered = requireNotNull(repository.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertTrue(recovered.finalSavePending)
        assertEquals(1, repository.materialPlan(noteId).skippedRecordings)
        assertEquals(
            "继续本次录音",
            RecordingNotifications.build(app, repository.state.value).actions.single().title.toString(),
        )
    }

    @Test fun wavWriteFailureKeepsTheSignalAndConvergesAfterRestore() {
        val signals = FakeRecordingEndSignalStore()
        val store = RecordingFileStore(root, signals)
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(store, noteId, 7)
        signals.mark(paused.id)
        val audio = store.audioFile(paused.id, requireNotNull(paused.chunks.singleOrNull()))
        val originalBytes = audio.readBytes()
        val original = posixPermissions(audio)
        assumeTrue("POSIX file permissions are required", original != null)
        Files.setPosixFilePermissions(audio.toPath(), PosixFilePermissions.fromString("r--r--r--"))
        assumeTrue(
            "the test process must actually be denied WAV read-write access",
            runCatching { RandomAccessFile(audio, "rw").use { } }.isFailure,
        )

        val repository = RecordingRepository(store)
        try {
            repository.initialize()
            assertTrue(
                "a temporary WAV open failure must not release the durable end signal",
                signals.contains(paused.id),
            )
            assertTrue(repository.materialPlan(noteId).included.isEmpty())
        } finally {
            restorePermissions(audio, checkNotNull(original))
        }

        repository.initialize()
        val recovered = requireNotNull(repository.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertTrue(recovered.finalSavePending)
        assertArrayEquals(originalBytes, audio.readBytes())
        PcmWavFile.validate(audio, paused.samples)
        assertEquals(1, repository.materialPlan(noteId).skippedRecordings)
        assertEquals(
            "继续本次录音",
            RecordingNotifications.build(app, repository.state.value).actions.single().title.toString(),
        )
    }

    @Test fun unreadableSessionDirectoryKeepsTheSignalAndConvergesAfterRestore() {
        val signals = FakeRecordingEndSignalStore()
        val store = RecordingFileStore(root, signals)
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(store, noteId, 8)
        signals.mark(paused.id)
        val folder = File(root, paused.id)
        val manifest = File(folder, "manifest.json")
        val original = posixPermissions(folder)
        assumeTrue("POSIX directory permissions are required", original != null)
        Files.setPosixFilePermissions(folder.toPath(), PosixFilePermissions.fromString("--x------"))
        assumeTrue(
            "the manifest must stay readable by name while the directory cannot be listed",
            folder.listFiles() == null &&
                runCatching { manifest.inputStream().use { it.read() } }.isSuccess,
        )

        val repository = RecordingRepository(store)
        try {
            repository.initialize()
            assertTrue(
                "an unlistable session directory is temporary I/O loss, not corruption",
                signals.contains(paused.id),
            )
            assertTrue(repository.materialPlan(noteId).included.isEmpty())
        } finally {
            restorePermissions(folder, checkNotNull(original))
        }

        repository.initialize()
        val recovered = requireNotNull(repository.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertTrue(recovered.finalSavePending)
        assertEquals(1, repository.materialPlan(noteId).skippedRecordings)
        assertEquals(
            "继续本次录音",
            RecordingNotifications.build(app, repository.state.value).actions.single().title.toString(),
        )
    }

    @Test fun unknownSystemStateDoesNotPersistPendingOrPrepareUnsafeContinue() {
        val signals = FakeRecordingEndSignalStore()
        val store = RecordingFileStore(root, signals)
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(store, noteId, 9)
        signals.failRead = true
        val repository = RecordingRepository(store)
        repository.initialize()

        val projected = requireNotNull(repository.state.value.session)
        assertEquals(RecordingProblem.Storage, projected.problem)
        assertTrue(projected.finalSavePending)
        val durable = durableSession(paused.id)
        assertEquals(RecordingPhase.Interrupted, durable.phase)
        assertEquals(RecordingProblem.ProcessEnded, durable.problem)
        assertFalse("Unknown must remain a runtime projection", durable.finalSavePending)

        val attempted = runCatching {
            repository.prepareContinue(paused.id)
            repository.continueAfterInterruption()
        }.exceptionOrNull()
        assertTrue("continue must fail retryably while the signal is unknown", attempted is IOException)
        val after = durableSession(paused.id)
        assertEquals(RecordingProblem.ProcessEnded, after.problem)
        assertFalse(
            "prepareContinue must not persist an inferred finalSavePending identity",
            after.finalSavePending,
        )
    }

    @Test fun sameRepositoryConvergesFromUnknownToKnownEmpty() {
        val signals = FakeRecordingEndSignalStore()
        val store = RecordingFileStore(root, signals)
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(store, noteId, 11)
        signals.failRead = true
        val repository = RecordingRepository(store)
        repository.initialize()
        assertEquals(RecordingProblem.Storage, repository.state.value.session?.problem)

        signals.failRead = false
        repository.initialize()
        val recovered = requireNotNull(repository.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertFalse(recovered.finalSavePending)
        assertTrue(recovered.materializable)
        val plan = repository.materialPlan(noteId)
        assertEquals(listOf(paused.id), plan.included.map { it.id })
        assertEquals(0, plan.skippedRecordings)
    }

    @Test fun sameRepositoryConvergesFromUnknownToKnownSignal() {
        val signals = FakeRecordingEndSignalStore()
        val store = RecordingFileStore(root, signals)
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(store, noteId, 13)
        signals.mark(paused.id)
        signals.failRead = true
        val repository = RecordingRepository(store)
        repository.initialize()
        assertFalse(durableSession(paused.id).finalSavePending)

        signals.failRead = false
        repository.initialize()
        val durable = durableSession(paused.id)
        assertEquals(RecordingPhase.Interrupted, durable.phase)
        assertEquals(RecordingProblem.Storage, durable.problem)
        assertTrue(durable.finalSavePending)
        assertFalse(durable.materializable)
        assertEquals(1, repository.materialPlan(noteId).skippedRecordings)
    }

    @Test fun unreadableRootIsNotPublishedAsInitializedAndRetriesSameRepository() {
        val setupStore = RecordingFileStore(root)
        pausedSession(setupStore, UUID.randomUUID().toString(), 15)
        val listing = ToggleListingFile(root.path).apply { fail = true }
        val repository = RecordingRepository(RecordingFileStore(listing))
        repository.initialize()
        assertFalse(
            "a null directory listing is unknown, not an initialized empty archive",
            repository.state.value.initialized,
        )
        assertTrue(repository.materialPlan(UUID.randomUUID().toString()).included.isEmpty())

        listing.fail = false
        repository.initialize()
        assertTrue(repository.state.value.initialized)
        val recovered = requireNotNull(repository.state.value.session)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertTrue(repository.state.value.archives.isNotEmpty())
    }

    @Test fun missingRootIsInitializedAsAConfirmedEmptyArchive() {
        val missing = File(base, "missing-recordings")
        assertFalse(missing.exists())
        val repository = RecordingRepository(RecordingFileStore(missing))

        repository.initialize()

        assertTrue(
            "a never-created recordings directory is first-run empty, not unreadable",
            repository.state.value.initialized,
        )
        assertTrue(repository.state.value.archives.isEmpty())
        assertTrue(missing.isDirectory)
    }

    @Test fun generationUpperBoundIsRejectedBeforeAnySlotChanges() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        AndroidRecordingEndSignalStore.JOB_IDS.forEach { jobId ->
            scheduler.put(
                AndroidRecordingEndSignalStore.buildJob(
                    app,
                    jobId,
                    setOf(a),
                    Long.MAX_VALUE,
                ),
            )
        }

        assertThrows(IOException::class.java) { signals.mark(b) }
        AndroidRecordingEndSignalStore.JOB_IDS.forEach { jobId ->
            assertEquals(setOf(a), scheduler.ids(jobId))
            assertEquals(
                Long.MAX_VALUE,
                AndroidRecordingEndSignalStore.generation(checkNotNull(scheduler.raw(jobId)).extras),
            )
        }
    }

    private fun runReconcileInterleaving(
        mutation: (RecordingEndSignalStore, String, String) -> Unit,
        expectedPresent: Set<String>,
    ) {
        val scheduler = FakeEndSignalScheduler()
        val callbackStore = AndroidRecordingEndSignalStore(app, scheduler)
        val mutationStore = AndroidRecordingEndSignalStore(app, scheduler)
        val values = listOf(UUID.randomUUID().toString(), UUID.randomUUID().toString())
        val a = values[0]
        val b = values[1]
        callbackStore.mark(a)
        scheduler.cancel(AndroidRecordingEndSignalStore.JOB_ID)
        scheduler.blockNextSchedule(AndroidRecordingEndSignalStore.JOB_ID)

        val executor = Executors.newFixedThreadPool(2)
        try {
            val callback = executor.submit<EndSignalJobReconcile> {
                callbackStore.reconcileExecutedJob(
                    AndroidRecordingEndSignalStore.JOB_ID,
                    1L,
                    setOf(a),
                )
            }
            assertTrue(
                "the callback must pause after reading and before its slot write",
                scheduler.awaitScheduleBlocked(),
            )

            val mutationStarted = CountDownLatch(1)
            val mutationFuture = executor.submit {
                mutationStarted.countDown()
                mutation(mutationStore, a, b)
            }
            assertTrue(mutationStarted.await(5, TimeUnit.SECONDS))
            val completedBeforeCallback = try {
                mutationFuture.get(1, TimeUnit.SECONDS)
                true
            } catch (_: TimeoutException) {
                false
            }

            scheduler.releaseSchedule()
            assertEquals(EndSignalJobReconcile.Done, callback.get(10, TimeUnit.SECONDS))
            if (!completedBeforeCallback) mutationFuture.get(10, TimeUnit.SECONDS)
            assertFalse(
                "a normal mutation must wait for the callback's read-modify-write sequence",
                completedBeforeCallback,
            )

            val snapshot = when (val state = callbackStore.snapshot()) {
                is RecordingEndSignalSnapshot.Known -> state.sessionIds
                RecordingEndSignalSnapshot.Unknown -> throw AssertionError("state must be readable")
            }
            assertEquals(
                expectedPresent.map { if (it == "a") a else b }.toSet(),
                snapshot,
            )
        } finally {
            scheduler.releaseSchedule()
            executor.shutdownNow()
        }
    }

    private fun assertBothSlots(scheduler: FakeEndSignalScheduler, ids: Set<String>) {
        val jobs = AndroidRecordingEndSignalStore.JOB_IDS.map { jobId ->
            checkNotNull(scheduler.raw(jobId)) { "missing system slot $jobId" }
        }
        assertEquals(
            1,
            jobs.map { AndroidRecordingEndSignalStore.generation(it.extras) }.toSet().size,
        )
        jobs.forEach { job ->
            assertEquals(ids, AndroidRecordingEndSignalStore.sessionIds(job.extras))
        }
    }

    private fun durableSession(id: String): RecordingSession =
        requireNotNull(
            RecordingFileStore(root).archives(recover = false)
                .single { it.id == id }
                .session,
        )

    private fun posixPermissions(file: File): Set<PosixFilePermission>? =
        runCatching { Files.getPosixFilePermissions(file.toPath()) }.getOrNull()

    private fun restorePermissions(file: File, permissions: Set<PosixFilePermission>) {
        if (file.exists()) Files.setPosixFilePermissions(file.toPath(), permissions)
    }

    private fun pausedSession(store: RecordingFileStore, noteId: String, value: Int): RecordingSession {
        val engine = RecordingEngine(store, noteId = noteId)
        engine.append(
            ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { value.toShort() },
            RecordingPolicy.SAMPLE_RATE / 10,
        )
        engine.pause()
        return engine.session
    }

    private fun recordingService(repository: RecordingRepository, input: PcmInput): RecordingService =
        Robolectric.buildService(RecordingService::class.java).get().apply {
            this.repository = repository
            materialSaves = NoteMaterialSaveCoordinator(NoteRepository(app), repository) { emptySet<String>() }
            openInput = { input }
        }.also { services += it }

    private fun startIntent(service: RecordingService, noteId: String?): Intent =
        Intent(service, RecordingService::class.java).setAction(RecordingController.START).apply {
            if (noteId != null) putExtra(RecordingController.NOTE, noteId)
        }

    private fun actionIntent(notification: Notification, index: Int): Intent =
        shadowOf(notification.actions[index].actionIntent).savedIntent

    private fun awaitState(
        description: String,
        repository: RecordingRepository,
        timeoutMillis: Long = 15_000,
        predicate: (RecordingState) -> Boolean,
    ): RecordingState = try {
        runBlocking { withTimeout(timeoutMillis) { repository.state.first(predicate) } }
    } catch (error: TimeoutCancellationException) {
        throw AssertionError("Timed out waiting for $description", error)
    }

    private fun newJobParameters(): JobParameters =
        JobParameters::class.java.getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance() as JobParameters

    private class FakeRecordingEndSignalStore : RecordingEndSignalStore {
        private val ids = java.util.Collections.synchronizedSet(linkedSetOf<String>())
        val markAttempts = AtomicInteger()

        @Volatile var failRead = false
        @Volatile var failNextMark = false

        override fun mark(sessionId: String) {
            markAttempts.incrementAndGet()
            if (failNextMark) {
                failNextMark = false
                throw IOException("Synthetic one-shot end signal failure")
            }
            if (failRead) throw IOException("Synthetic system end signal read failure")
            ids.add(sessionId)
        }

        override fun contains(sessionId: String): Boolean {
            if (failRead) throw IOException("Synthetic system end signal read failure")
            return ids.contains(sessionId)
        }

        override fun clear(sessionId: String) {
            if (failRead) throw IOException("Synthetic system end signal read failure")
            ids.remove(sessionId)
        }

        override fun retain(sessionIds: Set<String>) {
            if (failRead) throw IOException("Synthetic system end signal read failure")
            ids.retainAll(sessionIds)
        }

        override fun snapshot(): RecordingEndSignalSnapshot =
            if (failRead) RecordingEndSignalSnapshot.Unknown
            else RecordingEndSignalSnapshot.Known(synchronized(ids) { ids.toSet() })

        fun ids(): Set<String> = synchronized(ids) { ids.toSet() }
    }

    private class FakeEndSignalScheduler : RecordingEndSignalScheduler {
        private val jobs = linkedMapOf<Int, JobInfo>()
        private val blockedJob = AtomicInteger(-1)
        private val scheduleBlocked = CountDownLatch(1)
        private val scheduleReleased = CountDownLatch(1)

        @Volatile var failScheduleFor: Int? = null
        @Volatile var binderFailure = false
        @Volatile var nullPendingFor: Int? = null
        val probeReadCount = AtomicInteger()

        fun blockNextSchedule(jobId: Int) {
            blockedJob.set(jobId)
        }

        fun awaitScheduleBlocked(): Boolean = scheduleBlocked.await(15, TimeUnit.SECONDS)

        fun releaseSchedule() = scheduleReleased.countDown()

        override fun schedule(job: JobInfo): Int {
            if (blockedJob.compareAndSet(job.id, -1)) {
                scheduleBlocked.countDown()
                check(scheduleReleased.await(15, TimeUnit.SECONDS)) {
                    "timed out waiting to release the callback write"
                }
            }
            if (binderFailure) return JobScheduler.RESULT_FAILURE
            if (job.id == failScheduleFor) return JobScheduler.RESULT_FAILURE
            synchronized(jobs) { jobs[job.id] = job }
            return JobScheduler.RESULT_SUCCESS
        }

        override fun cancel(jobId: Int) {
            synchronized(jobs) { jobs.remove(jobId) }
        }

        override fun pending(jobId: Int): JobInfo? {
            if (jobId !in AndroidRecordingEndSignalStore.JOB_IDS) probeReadCount.incrementAndGet()
            if (binderFailure) return null
            if (jobId == nullPendingFor) return null
            return synchronized(jobs) { jobs[jobId] }
        }

        override fun allPendingJobs(): List<JobInfo>? {
            if (binderFailure ||
                nullPendingFor?.let { it in AndroidRecordingEndSignalStore.JOB_IDS } == true
            ) return null
            return synchronized(jobs) { jobs.values.toList() }
        }

        fun put(job: JobInfo) {
            synchronized(jobs) { jobs[job.id] = job }
        }

        fun ids(jobId: Int): Set<String> =
            AndroidRecordingEndSignalStore.sessionIds(synchronized(jobs) { jobs[jobId] }?.extras)

        fun raw(jobId: Int): JobInfo? = synchronized(jobs) { jobs[jobId] }
    }

    private class FakeJobPlatform(
        private val reconcile: EndSignalJobReconcile,
    ) : RecordingEndSignalJobPlatform {
        var finished = false
        var wantsReschedule = false

        override fun reconcile(params: JobParameters): EndSignalJobReconcile = reconcile

        override fun finished(params: JobParameters, wantsReschedule: Boolean) {
            finished = true
            this.wantsReschedule = wantsReschedule
        }
    }

    private class ToggleListingFile(path: String) : File(path) {
        @Volatile var fail: Boolean = false

        override fun exists(): Boolean = true
        override fun isDirectory(): Boolean = true
        override fun listFiles(): Array<File>? = if (fail) null else super.listFiles()
    }

    private class FakePcmInput : PcmInput {
        private var budget = 0
        private var value = 0

        override fun start() = Unit
        override fun pause() = Unit

        override fun read(buffer: ShortArray): Int {
            if (budget == 0) {
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return -1
                }
                budget = RecordingPolicy.SAMPLE_RATE / 10
            }
            val count = minOf(budget, buffer.size)
            budget -= count
            for (index in 0 until count) {
                value = (value + 1) and 0x7FFF
                buffer[index] = value.toShort()
            }
            return count
        }

        override fun close() = Unit
    }

    private class CheckpointThenFailingPcmInput : PcmInput {
        private val blocked = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private var reads = 0
        private var value = 0

        fun awaitBlocked(): Boolean = blocked.await(15, TimeUnit.SECONDS)
        fun release() = released.countDown()

        override fun start() = Unit
        override fun pause() = Unit

        override fun read(buffer: ShortArray): Int {
            reads += 1
            if (reads > 10) {
                blocked.countDown()
                check(released.await(15, TimeUnit.SECONDS)) { "timed out waiting to fail the input" }
                return -1
            }
            val count = minOf(buffer.size, RecordingPolicy.SAMPLE_RATE / 10)
            for (index in 0 until count) {
                value = (value + 1) and 0x7FFF
                buffer[index] = value.toShort()
            }
            return count
        }

        override fun close() = Unit
    }

    private class FirstSampleThenBlockingPcmInput : PcmInput {
        private val blocked = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private var firstRead = true
        private var value = 0

        fun awaitBlocked(): Boolean = blocked.await(15, TimeUnit.SECONDS)
        fun release() = released.countDown()

        override fun start() = Unit
        override fun pause() = Unit

        override fun read(buffer: ShortArray): Int {
            if (firstRead) {
                firstRead = false
                val count = minOf(buffer.size, RecordingPolicy.SAMPLE_RATE / 10)
                for (index in 0 until count) {
                    value = (value + 1) and 0x7FFF
                    buffer[index] = value.toShort()
                }
                return count
            }
            blocked.countDown()
            check(released.await(15, TimeUnit.SECONDS)) { "timed out waiting to release the live recording" }
            return -1
        }

        override fun close() = release()
    }
}
