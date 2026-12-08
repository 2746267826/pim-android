package com.pim.app.recording

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.notes.NoteMaterialSaveCoordinator
import com.pim.app.notes.NoteRepository
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class RecordingNotificationActionsTest {
    private lateinit var app: Application
    private lateinit var root: File
    private lateinit var ownerFailureRoot: File
    private lateinit var store: RecordingFileStore
    private lateinit var recordings: RecordingRepository
    private val services = mutableListOf<RecordingService>()

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        root = File(app.noBackupFilesDir, "recordings")
        ownerFailureRoot = File(root.parentFile, ".recording-final-save-failures")
        root.deleteRecursively()
        ownerFailureRoot.deleteRecursively()
        File(app.noBackupFilesDir, "notes").deleteRecursively()
        shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.WAKE_LOCK,
        )
        RecordingNotifications.createChannel(app)
        store = RecordingFileStore(root)
        recordings = RecordingRepository(store)
    }

    @After fun tearDown() {
        store.commitManifestForTest = null
        services.forEach { runCatching { it.onDestroy() } }
        services.clear()
        root.deleteRecursively()
        ownerFailureRoot.deleteRecursively()
        File(app.noBackupFilesDir, "notes").deleteRecursively()
    }

    @Test fun notificationPauseResumeAndFinishDriveTheSameActiveSessionToASavedManifest() {
        val fake = FakePcmInput()
        val service = recordingService(fake)
        service.onStartCommand(startIntent(service, noteId = null), 0, 1)
        awaitState("first samples captured") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val first = requireNotNull(recordings.state.value.session)

        val activeNotification = RecordingNotifications.build(app, recordings.state.value)
        assertEquals(listOf("暂停", "结束录音"), activeNotification.actions.map { it.title.toString() })
        val pause = actionIntent(activeNotification, 0)
        assertEquals(RecordingController.PAUSE, pause.action)
        assertEquals(first.id, pause.getStringExtra(RecordingController.SESSION))

        service.onStartCommand(pause, 0, 2)
        val paused = awaitState("same session paused") {
            it.session?.let { session -> session.id == first.id && session.phase == RecordingPhase.Paused } == true
        }.session!!
        assertEquals(1, fake.pauseCount.get())

        val pausedNotification = RecordingNotifications.build(app, recordings.state.value)
        assertEquals(listOf("继续", "结束录音"), pausedNotification.actions.map { it.title.toString() })
        val resume = actionIntent(pausedNotification, 0)
        assertEquals(RecordingController.RESUME, resume.action)
        assertEquals(first.id, resume.getStringExtra(RecordingController.SESSION))
        val pausedSamples = paused.samples

        service.onStartCommand(resume, 0, 3)
        val resumed = awaitState("same session resumed") {
            it.session?.let { session ->
                session.id == first.id && session.phase == RecordingPhase.Recording &&
                    session.samples > pausedSamples
            } == true
        }.session!!
        assertEquals(1, resumed.currentSegment)
        assertEquals(2, fake.startCount.get())

        val resumedNotification = RecordingNotifications.build(app, recordings.state.value)
        val finish = actionIntent(resumedNotification, 1)
        assertEquals(RecordingController.FINISH, finish.action)
        assertEquals(first.id, finish.getStringExtra(RecordingController.SESSION))
        service.onStartCommand(finish, 0, 4)
        val saved = awaitState("notification finish saved the same session") {
            it.session?.let { session -> session.id == first.id && session.phase == RecordingPhase.Completed } == true
        }.session!!

        val archived = requireNotNull(store.archives(recover = false).single().session)
        assertEquals(saved.id, archived.id)
        assertEquals(RecordingPhase.Completed, archived.phase)
        assertEquals(saved.samples, archived.samples)
        assertEquals(
            archived.chunks.sumOf { 44L + it.samples * 2 },
            archived.chunks.sumOf { store.audioFile(archived.id, it).length() },
        )
        assertEquals(1, root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun staleRandomAndCompletedNotificationIntentsCannotControlALaterSession() {
        val firstFake = FakePcmInput()
        val firstService = recordingService(firstFake)
        firstService.onStartCommand(startIntent(firstService, noteId = null), 0, 1)
        awaitState("first session active") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val first = requireNotNull(recordings.state.value.session)
        val firstActive = RecordingNotifications.build(app, recordings.state.value)
        val pauseFirst = actionIntent(firstActive, 0)
        val finishFirst = actionIntent(firstActive, 1)
        firstService.onStartCommand(pauseFirst, 0, 2)
        awaitState("first session paused") {
            it.session?.let { session -> session.id == first.id && session.phase == RecordingPhase.Paused } == true
        }
        val firstPaused = RecordingNotifications.build(app, recordings.state.value)
        val resumeFirst = actionIntent(firstPaused, 0)
        val finishFirstPaused = actionIntent(firstPaused, 1)
        firstService.onStartCommand(resumeFirst, 0, 3)
        awaitState("first session resumed") {
            it.session?.let { session -> session.id == first.id && session.phase == RecordingPhase.Recording } == true
        }
        firstService.onStartCommand(finishFirstPaused, 0, 4)
        awaitState("first session completed") {
            it.session?.let { session -> session.id == first.id && session.phase == RecordingPhase.Completed } == true
        }
        assertEquals(2, firstFake.startCount.get())
        assertEquals(1, firstFake.pauseCount.get())

        val random = RecordingSession(
            UUID.randomUUID().toString(),
            1,
            chunks = listOf(RecordingChunk(1, 1, 1600)),
        )
        val randomActive = RecordingNotifications.build(app, RecordingState(random))
        val randomPaused = RecordingNotifications.build(app, RecordingState(random.copy(phase = RecordingPhase.Paused)))
        val randomPause = actionIntent(randomActive, 0)
        val randomResume = actionIntent(randomPaused, 0)
        val randomFinish = actionIntent(randomActive, 1)

        val laterFake = FakePcmInput()
        val laterService = recordingService(laterFake)
        laterService.onStartCommand(startIntent(laterService, noteId = null), 0, 1)
        awaitState("later session active") {
            it.session?.let { session -> session.id != first.id && session.active && session.samples > 0 } == true &&
                !it.preparing
        }
        val later = requireNotNull(recordings.state.value.session)
        assertNotEquals(first.id, later.id)
        val laterActive = RecordingNotifications.build(app, recordings.state.value)
        val pauseLater = actionIntent(laterActive, 0)

        laterService.onStartCommand(finishFirst, 0, 10)
        laterService.onStartCommand(randomFinish, 0, 11)
        laterService.onStartCommand(finishFirstPaused, 0, 12)
        laterService.onStartCommand(pauseLater, 0, 13)
        awaitState("stale finishes did not end the later session") {
            it.session?.let { session -> session.id == later.id && session.phase == RecordingPhase.Paused } == true
        }
        assertEquals(1, laterFake.pauseCount.get())

        val laterPaused = RecordingNotifications.build(app, recordings.state.value)
        val finishLater = actionIntent(laterPaused, 1)
        laterService.onStartCommand(resumeFirst, 0, 14)
        laterService.onStartCommand(randomResume, 0, 15)
        laterService.onStartCommand(resumeFirst, 0, 16)
        laterService.onStartCommand(finishLater, 0, 17)
        awaitState("later session completed without a stale resume") {
            it.session?.let { session -> session.id == later.id && session.phase == RecordingPhase.Completed } == true
        }
        assertEquals(1, laterFake.startCount.get())

        val finalFake = FakePcmInput()
        val finalService = recordingService(finalFake)
        finalService.onStartCommand(startIntent(finalService, noteId = null), 0, 1)
        awaitState("final session active") {
            it.session?.let { session -> session.id !in setOf(first.id, later.id) && session.active && session.samples > 0 } == true &&
                !it.preparing
        }
        val final = requireNotNull(recordings.state.value.session)
        val finalActive = RecordingNotifications.build(app, recordings.state.value)
        val finishFinal = actionIntent(finalActive, 1)

        finalService.onStartCommand(pauseFirst, 0, 20)
        finalService.onStartCommand(randomPause, 0, 21)
        finalService.onStartCommand(finishFinal, 0, 22)
        awaitState("final session completed without a stale pause") {
            it.session?.let { session -> session.id == final.id && session.phase == RecordingPhase.Completed } == true
        }
        assertEquals(0, finalFake.pauseCount.get())
        assertEquals(1, finalFake.startCount.get())
        val archived = store.archives(recover = false)
        assertEquals(3, archived.size)
        assertEquals(
            setOf(first.id, later.id, final.id),
            archived.mapNotNull { it.session }.map { it.id }.toSet(),
        )
        assertTrue(archived.all { it.session?.phase == RecordingPhase.Completed })
    }

    @Test fun lockScreenPublicVersionCarriesOnlyGenericStatusDurationAndSegment() {
        val session = RecordingSession(
            "private-session-identity",
            1,
            currentSegment = 2,
            chunks = listOf(
                RecordingChunk(1, 1, 16_000L * 60),
                RecordingChunk(2, 1, 16_000L * 30),
            ),
            noteId = "private-note-secret",
        )
        val expected = listOf(
            RecordingPhase.Recording to "正在录音",
            RecordingPhase.Paused to "录音已暂停",
            RecordingPhase.Interrupted to "录音已中断",
        )
        for ((phase, title) in expected) {
            val state = RecordingState(
                session.copy(phase = phase, problem = if (phase == RecordingPhase.Interrupted) RecordingProblem.Input else null),
                problem = if (phase == RecordingPhase.Interrupted) RecordingProblem.Input else null,
            )
            val full = RecordingNotifications.build(app, state)
            val public = requireNotNull(full.publicVersion)

            assertEquals(title, public.extras.getString("android.title"))
            assertEquals("00:01:30 · 内部第 2 段", public.extras.getString("android.text"))
            assertTrue(public.actions.orEmpty().isEmpty())
            assertNull(public.contentIntent)
            val exposed = public.extras.toString()
            assertFalse(exposed.contains(session.id))
            assertFalse(exposed.contains("private-note-secret"))
            assertFalse(exposed.contains("token"))
            assertFalse(exposed.contains("GraphEventId"))
        }
        val active = RecordingNotifications.build(app, RecordingState(session))
        assertEquals(listOf("暂停", "结束录音"), active.actions.map { it.title.toString() })
        assertTrue(active.publicVersion!!.actions.orEmpty().isEmpty())
    }

    @Test fun finalManifestSaveFailureKeepsOriginalWavAndTheSameSessionRetryEntry() {
        val noteId = UUID.randomUUID().toString()
        val fake = FakePcmInput()
        val service = recordingService(fake)
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        awaitState("recording has samples") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val activeNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(activeNotification, 0), 0, 2)
        val paused = awaitState("recording paused before finalization") {
            it.session?.let { session -> session.phase == RecordingPhase.Paused } == true
        }.session!!

        val audio = requireNotNull(recordings.audioFiles(paused).singleOrNull())
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        assertEquals(originalSamples, wavSamples(originalBytes))
        PcmWavFile.validate(audio, originalSamples)

        val droppedCommits = AtomicInteger()
        store.commitManifestForTest = { atomic, stream ->
            droppedCommits.incrementAndGet()
            stream.close()
            File(atomic.baseFile.path + ".new").delete()
        }

        val pausedNotification = RecordingNotifications.build(app, recordings.state.value)
        val finish = actionIntent(pausedNotification, 1)
        service.onStartCommand(finish, 0, 3)
        val failed = awaitState("final manifest save failure became observable") {
            it.session?.let { session ->
                session.id == paused.id &&
                    session.phase in setOf(RecordingPhase.Interrupted, RecordingPhase.Completed) &&
                    !it.preparing
            } == true
        }.session!!
        assertTrue("the commit fault must be exercised", droppedCommits.get() >= 2)
        assertEquals(paused.id, failed.id)
        assertEquals(RecordingPhase.Interrupted, failed.phase)
        assertEquals(RecordingProblem.Storage, failed.problem)
        assertEquals(RecordingProblem.Storage, recordings.state.value.problem)
        assertFalse(failed.materializable)
        assertFalse(recordings.state.value.active)

        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals(originalSamples, wavSamples(audio.readBytes()))
        PcmWavFile.validate(audio, originalSamples)

        val failureNotification = RecordingNotifications.build(app, recordings.state.value)
        assertEquals("录音已中断", failureNotification.extras.getString("android.title"))
        val failureText = requireNotNull(failureNotification.extras.getString("android.text"))
        assertTrue(failureText.contains(RecordingProblem.Storage.message))
        assertTrue(failureText.contains("可继续本次录音"))
        assertFalse(failureText.contains("已保存"))
        val retry = failureNotification.actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))
        assertEquals(paused.id, retryIntent.data?.lastPathSegment)

        val plan = recordings.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(paused.id), plan.excluded.map { it.id })
        assertTrue(recordings.materialSessions(noteId).isEmpty())

        store.commitManifestForTest = null
        val retryFake = FakePcmInput()
        val retryService = recordingService(retryFake)
        retryService.onStartCommand(retryIntent, 0, 1)
        val resumed = awaitState("retry reopens the same recording as the next internal segment") {
            it.session?.let { session ->
                session.id == paused.id && session.phase == RecordingPhase.Recording &&
                    session.currentSegment == 2 && session.samples > originalSamples
            } == true && !it.preparing
        }.session!!
        assertEquals(1, retryFake.startCount.get())

        val retryNotification = RecordingNotifications.build(app, recordings.state.value)
        retryService.onStartCommand(actionIntent(retryNotification, 1), 0, 2)
        val saved = awaitState("retry finishes the same recording") {
            it.session?.let { session -> session.id == paused.id && session.phase == RecordingPhase.Completed } == true
        }.session!!
        val archived = requireNotNull(store.archives(recover = false).single().session)
        assertEquals(saved.id, archived.id)
        assertEquals(RecordingPhase.Completed, archived.phase)
        assertTrue(archived.samples > originalSamples)
        val originalChunk = requireNotNull(archived.chunks.firstOrNull { it.segment == 1 && it.samples > 0 })
        assertArrayEquals(originalBytes, store.audioFile(archived.id, originalChunk).readBytes())
        assertEquals(1, root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun finalSaveFailureSurvivesRestartAndOnlyRetryMakesItMaterializable() {
        val noteId = UUID.randomUUID().toString()
        val fake = FakePcmInput()
        val service = recordingService(fake)
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        awaitState("recording has samples before the failed final save") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val activeNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(activeNotification, 0), 0, 2)
        val paused = awaitState("recording paused before the failed final save") {
            it.session?.let { session -> session.phase == RecordingPhase.Paused } == true
        }.session!!

        val audio = requireNotNull(recordings.audioFiles(paused).singleOrNull())
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)

        val droppedCommits = AtomicInteger()
        store.commitManifestForTest = { atomic, stream ->
            droppedCommits.incrementAndGet()
            stream.close()
            File(atomic.baseFile.path + ".new").delete()
        }
        val pausedNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(pausedNotification, 1), 0, 3)
        val failed = awaitState("failed final save is observable before restart") {
            it.session?.let { session ->
                session.id == paused.id &&
                    session.phase in setOf(RecordingPhase.Interrupted, RecordingPhase.Completed) &&
                    !it.preparing
            } == true
        }.session!!
        assertTrue("the commit fault must be exercised", droppedCommits.get() >= 2)
        assertEquals(paused.id, failed.id)
        assertEquals(RecordingPhase.Interrupted, failed.phase)
        assertEquals(RecordingProblem.Storage, failed.problem)
        store.commitManifestForTest = null

        val restartedStore = RecordingFileStore(root)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recovered = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertEquals(RecordingProblem.Storage, restarted.state.value.problem)
        assertTrue("the same session must remain retryable", recovered.canContinue)
        assertEquals(originalSamples, recovered.samples)
        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals(originalSamples, wavSamples(audio.readBytes()))
        PcmWavFile.validate(audio, originalSamples)

        val beforeRetry = restarted.materialPlan(noteId)
        assertTrue("a failed final save must not enter the whole-note material plan", beforeRetry.included.isEmpty())
        assertEquals(listOf(paused.id), beforeRetry.excluded.map { it.id })
        assertEquals(1, beforeRetry.skippedRecordings)
        assertTrue(restarted.materialSessions(noteId).isEmpty())

        val failureNotification = RecordingNotifications.build(app, restarted.state.value)
        assertEquals("录音已中断", failureNotification.extras.getString("android.title"))
        val failureText = requireNotNull(failureNotification.extras.getString("android.text"))
        assertTrue(failureText.contains(RecordingProblem.Storage.message))
        assertTrue(failureText.contains("可继续本次录音"))
        val retry = failureNotification.actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))
        assertEquals(paused.id, retryIntent.data?.lastPathSegment)

        val retryFake = FakePcmInput()
        val retryService = recordingService(retryFake, restarted)
        retryService.onStartCommand(retryIntent, 0, 1)
        awaitState("restarted retry reopens the same session", repository = restarted) {
            it.session?.let { session ->
                session.id == paused.id && session.phase == RecordingPhase.Recording &&
                    session.currentSegment == 2 && session.samples > originalSamples
            } == true && !it.preparing
        }
        val retryNotification = RecordingNotifications.build(app, restarted.state.value)
        retryService.onStartCommand(actionIntent(retryNotification, 1), 0, 2)
        val saved = awaitState("restarted retry finishes and saves", repository = restarted) {
            it.session?.let { session -> session.id == paused.id && session.phase == RecordingPhase.Completed } == true
        }.session!!

        val afterRetry = restarted.materialPlan(noteId)
        assertEquals(listOf(paused.id), afterRetry.included.map { it.id })
        assertTrue(afterRetry.excluded.isEmpty())
        assertEquals(listOf(paused.id), restarted.materialSessions(noteId).map { it.id })
        val archived = requireNotNull(restartedStore.archives(recover = false).single().session)
        assertEquals(saved.id, archived.id)
        assertEquals(RecordingPhase.Completed, archived.phase)
        assertNull(archived.problem)
        assertArrayEquals(
            originalBytes,
            restartedStore.audioFile(
                archived.id,
                requireNotNull(archived.chunks.firstOrNull { it.segment == 1 && it.samples > 0 }),
            ).readBytes(),
        )
    }

    @Test fun retryInterruptedBeforeSuccessKeepsFailedSessionExcludedAcrossRestarts() {
        val noteId = UUID.randomUUID().toString()
        val service = recordingService(FakePcmInput())
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        awaitState("recording has samples before the failed final save") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val activeNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(activeNotification, 0), 0, 2)
        val paused = awaitState("recording paused before the failed final save") {
            it.session?.let { session -> session.phase == RecordingPhase.Paused } == true
        }.session!!

        val audio = requireNotNull(recordings.audioFiles(paused).singleOrNull())
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)

        val droppedCommits = AtomicInteger()
        store.commitManifestForTest = { atomic, stream ->
            droppedCommits.incrementAndGet()
            stream.close()
            File(atomic.baseFile.path + ".new").delete()
        }
        val pausedNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(pausedNotification, 1), 0, 3)
        val failed = awaitState("initial final save failure is observable") {
            it.session?.let { session ->
                session.id == paused.id &&
                    session.phase == RecordingPhase.Interrupted &&
                    session.problem == RecordingProblem.Storage &&
                    !it.preparing
            } == true
        }.session!!
        assertTrue("the commit fault must be exercised", droppedCommits.get() >= 2)
        assertEquals(paused.id, failed.id)
        store.commitManifestForTest = null

        val restartedStore = RecordingFileStore(root)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recovered = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        val beforeRetry = restarted.materialPlan(noteId)
        assertTrue(beforeRetry.included.isEmpty())
        assertEquals(listOf(paused.id), beforeRetry.excluded.map { it.id })
        assertEquals(1, beforeRetry.skippedRecordings)

        val retryNotification = RecordingNotifications.build(app, restarted.state.value)
        val retry = retryNotification.actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))

        val failing = FailingReadPcmInput()
        val failingService = recordingService(failing, restarted)
        failingService.onStartCommand(retryIntent, 0, 1)
        val interrupted = awaitState("the retry itself is interrupted by input", repository = restarted) {
            it.session?.let { session ->
                session.id == paused.id &&
                    session.phase == RecordingPhase.Interrupted &&
                    session.problem == RecordingProblem.Input &&
                    !it.preparing
            } == true
        }.session!!
        assertEquals(2, failing.startCount.get())
        assertTrue(interrupted.canContinue)
        assertFalse(interrupted.materializable)
        assertEquals(originalSamples, interrupted.chunks.filter { it.segment == 1 }.sumOf { it.samples })

        val firstBaseline = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(paused.id, firstBaseline.id)
        assertEquals(RecordingPhase.Interrupted, firstBaseline.phase)
        assertEquals(RecordingProblem.Input, firstBaseline.problem)
        assertFalse(firstBaseline.materializable)
        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals(originalSamples, wavSamples(audio.readBytes()))
        PcmWavFile.validate(audio, originalSamples)

        val firstNotification = RecordingNotifications.build(app, restarted.state.value)
        assertEquals("录音已中断", firstNotification.extras.getString("android.title"))
        val firstText = requireNotNull(firstNotification.extras.getString("android.text"))
        assertTrue(firstText.contains(RecordingProblem.Input.message))
        assertTrue(firstText.contains("可继续本次录音"))
        assertFalse(firstText.contains("录音已保存"))
        val firstRetry = firstNotification.actions.single()
        assertEquals("继续本次录音", firstRetry.title.toString())
        assertEquals(
            paused.id,
            shadowOf(firstRetry.actionIntent).savedIntent.getStringExtra(RecordingController.SESSION),
        )

        val sidecar = File(File(root, paused.id), "final-save-failure")
        assertTrue("the pending retry sidecar must survive an Input interruption", sidecar.isFile)
        assertEquals("Input", markerProblem(sidecar))

        val afterInterruption = restarted.materialPlan(noteId)
        assertTrue(afterInterruption.included.isEmpty())
        assertEquals(listOf(paused.id), afterInterruption.excluded.map { it.id })
        assertEquals(1, afterInterruption.skippedRecordings)
        assertTrue(restarted.materialSessions(noteId).isEmpty())

        val secondStore = RecordingFileStore(root)
        val second = RecordingRepository(secondStore)
        second.initialize()
        val afterRestart = requireNotNull(second.state.value.session)
        assertEquals(paused.id, afterRestart.id)
        assertEquals(RecordingPhase.Interrupted, afterRestart.phase)
        assertEquals(RecordingProblem.Input, afterRestart.problem)
        assertTrue(afterRestart.canContinue)
        assertFalse(afterRestart.materializable)
        assertEquals(originalSamples, afterRestart.chunks.filter { it.segment == 1 }.sumOf { it.samples })
        assertArrayEquals(originalBytes, audio.readBytes())
        assertTrue(sidecar.isFile)
        assertEquals("Input", markerProblem(sidecar))

        val secondBaseline = requireNotNull(secondStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Interrupted, secondBaseline.phase)
        assertEquals(RecordingProblem.Input, secondBaseline.problem)
        assertFalse(secondBaseline.materializable)
        val afterRestartPlan = second.materialPlan(noteId)
        assertTrue(afterRestartPlan.included.isEmpty())
        assertEquals(listOf(paused.id), afterRestartPlan.excluded.map { it.id })
        assertEquals(1, afterRestartPlan.skippedRecordings)
        assertTrue(second.materialSessions(noteId).isEmpty())

        val secondRetry = RecordingNotifications.build(app, second.state.value).actions.single()
        assertEquals("继续本次录音", secondRetry.title.toString())
        val secondRetryIntent = shadowOf(secondRetry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, secondRetryIntent.action)
        assertEquals(paused.id, secondRetryIntent.getStringExtra(RecordingController.SESSION))

        val goodService = recordingService(FakePcmInput(), second)
        goodService.onStartCommand(secondRetryIntent, 0, 1)
        awaitState("the retried recording is active again", repository = second) {
            it.session?.let { session ->
                session.id == paused.id && session.phase == RecordingPhase.Recording &&
                    session.samples > originalSamples
            } == true && !it.preparing
        }
        val activeAgain = RecordingNotifications.build(app, second.state.value)
        goodService.onStartCommand(actionIntent(activeAgain, 1), 0, 2)
        val completed = awaitState("the retried recording is completed and saved", repository = second) {
            it.session?.let { session -> session.id == paused.id && session.phase == RecordingPhase.Completed } == true
        }.session!!
        assertEquals(paused.id, completed.id)
        listOf(
            File(File(root, paused.id), "final-save-failure"),
            File(File(root, paused.id), "final-save-failure.recovery"),
            File(root, ".final-save-failure-${paused.id}"),
        ).forEach { assertFalse(it.exists()) }

        val finalBaseline = requireNotNull(secondStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Completed, finalBaseline.phase)
        assertNull(finalBaseline.problem)
        assertTrue(finalBaseline.samples > originalSamples)
        assertArrayEquals(
            originalBytes,
            secondStore.audioFile(
                finalBaseline.id,
                requireNotNull(finalBaseline.chunks.firstOrNull { it.segment == 1 && it.samples > 0 }),
            ).readBytes(),
        )
        val finalPlan = second.materialPlan(noteId)
        assertEquals(listOf(paused.id), finalPlan.included.map { it.id })
        assertTrue(finalPlan.excluded.isEmpty())
        assertEquals(0, finalPlan.skippedRecordings)
        assertEquals(listOf(paused.id), second.materialSessions(noteId).map { it.id })
        assertEquals("录音已保存", RecordingNotifications.build(app, second.state.value).extras.getString("android.title"))
    }

    @Test fun sidecarCreationFailureStillKeepsTerminalSaveFailureVisibleAcrossRestart() {
        val noteId = UUID.randomUUID().toString()
        val service = recordingService(FakePcmInput())
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        awaitState("recording has samples before the failed final save") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val activeNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(activeNotification, 0), 0, 2)
        val paused = awaitState("recording paused before the failed final save") {
            it.session?.let { session -> session.phase == RecordingPhase.Paused } == true
        }.session!!

        val audio = requireNotNull(recordings.audioFiles(paused).singleOrNull())
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)

        val blockedSidecar = File(File(root, paused.id), "final-save-failure")
        assertTrue("the sidecar path must start as an absent file", !blockedSidecar.exists())
        assertTrue("the sidecar path must be blocked by a directory", blockedSidecar.mkdirs())

        val droppedCommits = AtomicInteger()
        store.commitManifestForTest = { atomic, stream ->
            droppedCommits.incrementAndGet()
            stream.close()
            File(atomic.baseFile.path + ".new").delete()
        }
        val pausedNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(pausedNotification, 1), 0, 3)
        val failed = awaitState("final save failure is observable in memory") {
            it.session?.let { session ->
                session.id == paused.id &&
                    session.phase == RecordingPhase.Interrupted &&
                    session.problem == RecordingProblem.Storage &&
                    !it.preparing
            } == true
        }.session!!
        assertEquals(paused.id, failed.id)
        assertTrue("both manifest commit attempts must be exercised", droppedCommits.get() >= 2)

        store.commitManifestForTest = null
        assertTrue("the blocking directory must be removable", blockedSidecar.delete())
        assertFalse(blockedSidecar.exists())

        val failureMarkers = listOf(
            blockedSidecar,
            File(File(root, paused.id), "final-save-failure.recovery"),
            File(root, ".final-save-failure-${paused.id}"),
        ).filter { it.isFile }
        assertTrue("a durable final-save failure marker must survive the blocked sidecar path", failureMarkers.isNotEmpty())

        val restartedStore = RecordingFileStore(root)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recovered = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertEquals(RecordingProblem.Storage, restarted.state.value.problem)
        assertTrue("the same session must remain retryable", recovered.canContinue)
        assertFalse(recovered.materializable)
        assertEquals(originalSamples, recovered.samples)
        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals(originalSamples, wavSamples(audio.readBytes()))
        PcmWavFile.validate(audio, originalSamples)

        val baseline = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(paused.id, baseline.id)
        assertEquals(RecordingPhase.Interrupted, baseline.phase)
        assertEquals(RecordingProblem.Storage, baseline.problem)
        assertFalse(baseline.materializable)
        val plan = restarted.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(paused.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)
        assertTrue(restarted.materialSessions(noteId).isEmpty())

        val failureNotification = RecordingNotifications.build(app, restarted.state.value)
        assertEquals("录音已中断", failureNotification.extras.getString("android.title"))
        val failureText = requireNotNull(failureNotification.extras.getString("android.text"))
        assertTrue(failureText.contains(RecordingProblem.Storage.message))
        assertTrue(failureText.contains("可继续本次录音"))
        assertFalse(failureText.contains("已保存"))
        val retry = failureNotification.actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))

        val retryService = recordingService(FakePcmInput(), restarted)
        retryService.onStartCommand(retryIntent, 0, 1)
        awaitState("the recovered session is retried", repository = restarted) {
            it.session?.let { session ->
                session.id == paused.id && session.phase == RecordingPhase.Recording &&
                    session.samples > originalSamples
            } == true && !it.preparing
        }
        val retryNotification = RecordingNotifications.build(app, restarted.state.value)
        retryService.onStartCommand(actionIntent(retryNotification, 1), 0, 2)
        val saved = awaitState("the recovered session is completed and saved", repository = restarted) {
            it.session?.let { session -> session.id == paused.id && session.phase == RecordingPhase.Completed } == true
        }.session!!
        assertEquals(paused.id, saved.id)
        assertTrue("a successful retry must clear the pending identity", failureMarkers.none { it.exists() })

        val savedBaseline = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Completed, savedBaseline.phase)
        assertNull(savedBaseline.problem)
        assertTrue(savedBaseline.samples > originalSamples)
        assertArrayEquals(
            originalBytes,
            restartedStore.audioFile(
                savedBaseline.id,
                requireNotNull(savedBaseline.chunks.firstOrNull { it.segment == 1 && it.samples > 0 }),
            ).readBytes(),
        )
        val savedPlan = restarted.materialPlan(noteId)
        assertEquals(listOf(paused.id), savedPlan.included.map { it.id })
        assertTrue(savedPlan.excluded.isEmpty())
        assertEquals(0, savedPlan.skippedRecordings)
        assertEquals("录音已保存", RecordingNotifications.build(app, restarted.state.value).extras.getString("android.title"))
    }

    @Test fun sharedStorageCreationFailureStillKeepsFinalSaveFailureAcrossRestart() {
        val noteId = UUID.randomUUID().toString()
        val service = recordingService(FakePcmInput())
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        awaitState("recording has samples before the shared-storage failure") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val activeNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(activeNotification, 0), 0, 2)
        val paused = awaitState("recording paused before the shared-storage failure") {
            it.session?.let { session -> session.phase == RecordingPhase.Paused } == true
        }.session!!

        val audio = requireNotNull(recordings.audioFiles(paused).singleOrNull())
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)

        val canonical = File(File(root, paused.id), "final-save-failure")
        val recovery = File(File(root, paused.id), "final-save-failure.recovery")
        val rootMarker = File(root, ".final-save-failure-${paused.id}")
        listOf(canonical, recovery, rootMarker).forEach { marker ->
            assertFalse("${marker.name} must start absent", marker.exists())
            assertTrue("${marker.name} must be blocked as a directory", marker.mkdirs())
        }

        val droppedCommits = AtomicInteger()
        store.commitManifestForTest = { atomic, stream ->
            droppedCommits.incrementAndGet()
            stream.close()
            File(atomic.baseFile.path + ".new").delete()
        }
        val pausedNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(pausedNotification, 1), 0, 3)
        val failed = awaitState("final save failure is observable while every root marker is blocked") {
            it.session?.let { session ->
                session.id == paused.id &&
                    session.phase == RecordingPhase.Interrupted &&
                    session.problem == RecordingProblem.Storage &&
                    !it.preparing
            } == true
        }.session!!
        assertEquals(paused.id, failed.id)
        assertTrue("both manifest commit attempts must be exercised", droppedCommits.get() >= 2)
        store.commitManifestForTest = null

        listOf(canonical, recovery, rootMarker).forEach { marker ->
            assertTrue("${marker.name} must remain the blocked tenant path", marker.isDirectory)
            assertTrue("${marker.name} must be removable to restore storage", marker.delete())
        }

        val restartedStore = RecordingFileStore(root)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recovered = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertEquals(RecordingProblem.Storage, restarted.state.value.problem)
        assertTrue("the same session must remain retryable", recovered.canContinue)
        assertFalse("a final-save failure must not become materializable", recovered.materializable)
        assertEquals(originalSamples, recovered.samples)
        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals(originalSamples, wavSamples(audio.readBytes()))
        PcmWavFile.validate(audio, originalSamples)

        val ownerMarker = File(ownerFailureRoot, paused.id)
        assertTrue("a root-external owner sidecar must survive all tenant marker blockers", ownerMarker.isFile)
        assertEquals("Storage", markerProblem(ownerMarker))

        val beforeRetry = restarted.materialPlan(noteId)
        assertTrue(beforeRetry.included.isEmpty())
        assertEquals(listOf(paused.id), beforeRetry.excluded.map { it.id })
        assertEquals(1, beforeRetry.skippedRecordings)
        assertTrue(restarted.materialSessions(noteId).isEmpty())

        val failureNotification = RecordingNotifications.build(app, restarted.state.value)
        assertEquals("录音已中断", failureNotification.extras.getString("android.title"))
        val failureText = requireNotNull(failureNotification.extras.getString("android.text"))
        assertTrue(failureText.contains(RecordingProblem.Storage.message))
        assertTrue(failureText.contains("可继续本次录音"))
        assertFalse(failureText.contains("已保存"))
        val retry = failureNotification.actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))

        val retryService = recordingService(FakePcmInput(), restarted)
        retryService.onStartCommand(retryIntent, 0, 1)
        awaitState("the owner-sidecar session is retried", repository = restarted) {
            it.session?.let { session ->
                session.id == paused.id && session.phase == RecordingPhase.Recording &&
                    session.samples > originalSamples
            } == true && !it.preparing
        }
        val retryNotification = RecordingNotifications.build(app, restarted.state.value)
        retryService.onStartCommand(actionIntent(retryNotification, 1), 0, 2)
        val completed = awaitState("the owner-sidecar session is completed and saved", repository = restarted) {
            it.session?.let { session -> session.id == paused.id && session.phase == RecordingPhase.Completed } == true
        }.session!!
        assertEquals(paused.id, completed.id)
        listOf(
            canonical,
            recovery,
            rootMarker,
            ownerMarker,
        ).forEach { marker -> assertFalse("${marker.name} must be cleared after Completed", marker.exists()) }

        val savedBaseline = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Completed, savedBaseline.phase)
        assertNull(savedBaseline.problem)
        assertTrue(savedBaseline.samples > originalSamples)
        assertArrayEquals(
            originalBytes,
            restartedStore.audioFile(
                savedBaseline.id,
                requireNotNull(savedBaseline.chunks.firstOrNull { it.segment == 1 && it.samples > 0 }),
            ).readBytes(),
        )
        val savedPlan = restarted.materialPlan(noteId)
        assertEquals(listOf(paused.id), savedPlan.included.map { it.id })
        assertTrue(savedPlan.excluded.isEmpty())
        assertEquals(0, savedPlan.skippedRecordings)
        assertEquals(listOf(paused.id), restarted.materialSessions(noteId).map { it.id })
        assertEquals("录音已保存", RecordingNotifications.build(app, restarted.state.value).extras.getString("android.title"))
    }

    @Test fun allWritesBlockedFinalSaveStaysRecoverableAndExcludedAcrossRestart() {
        val noteId = UUID.randomUUID().toString()
        val signals = useEndSignals()
        val service = recordingService(FakePcmInput())
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        awaitState("recording has samples before the fully blocked final save") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val activeNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(activeNotification, 0), 0, 2)
        val paused = awaitState("recording paused before the fully blocked final save") {
            it.session?.let { session -> session.phase == RecordingPhase.Paused } == true
        }.session!!

        val audio = requireNotNull(recordings.audioFiles(paused).singleOrNull())
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)

        val canonical = File(File(root, paused.id), "final-save-failure")
        val recovery = File(File(root, paused.id), "final-save-failure.recovery")
        val rootMarker = File(root, ".final-save-failure-${paused.id}")
        val ownerMarker = File(ownerFailureRoot, paused.id)
        val blockedMarkers = listOf(canonical, recovery, rootMarker, ownerMarker)
        blockedMarkers.forEach { marker ->
            assertFalse("${marker.name} must start absent", marker.exists())
            assertTrue("${marker.name} must be blocked as a directory", marker.mkdirs())
        }
        val sessionIntent = File(File(root, paused.id), "final-save-intent")
        val ownerIntent = File(ownerFailureRoot, "${paused.id}.intent")
        val blockedIntents = listOf(sessionIntent, ownerIntent)
        blockedIntents.forEach { intent ->
            assertFalse("${intent.name} must start absent", intent.exists())
            assertTrue("${intent.name} must be blocked as a directory", intent.mkdirs())
        }

        val droppedCommits = AtomicInteger()
        store.commitManifestForTest = { atomic, stream ->
            droppedCommits.incrementAndGet()
            stream.close()
            File(atomic.baseFile.path + ".new").delete()
        }
        val pausedNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(pausedNotification, 1), 0, 3)
        val failed = awaitState("final save failure is observable while every write target is blocked") {
            it.session?.let { session ->
                session.id == paused.id &&
                    session.phase == RecordingPhase.Interrupted &&
                    session.problem == RecordingProblem.Storage &&
                    !it.preparing
            } == true
        }.session!!
        assertEquals(paused.id, failed.id)
        assertEquals(
            "the end action must be committed to the system signal before finalization",
            setOf(paused.id),
            signals.ids(),
        )
        assertTrue("both manifest commit attempts must be exercised", droppedCommits.get() >= 2)
        store.commitManifestForTest = null

        blockedMarkers.forEach { marker ->
            assertTrue("${marker.name} must remain the blocked path", marker.isDirectory)
            assertTrue("${marker.name} must be removable to restore storage", marker.delete())
        }
        assertTrue("no failure marker may have been created during the outage", blockedMarkers.none { it.isFile })
        blockedIntents.forEach { intent ->
            assertTrue("${intent.name} must remain the blocked path", intent.isDirectory)
            assertTrue("${intent.name} must be removable to restore storage", intent.delete())
        }
        assertTrue("no finalization intent may have been created during the outage", blockedIntents.none { it.exists() })
        val durableFiles = File(root, paused.id).listFiles().orEmpty().map { it.name }.sorted()
        val ownerFiles = ownerFailureRoot.listFiles().orEmpty().map { it.name }.sorted()
        assertTrue("durable manifest missing: $durableFiles", durableFiles.contains("manifest.json"))
        assertTrue("durable WAV missing: $durableFiles", durableFiles.any { it.endsWith(".wav") })
        assertTrue("failure marker or intent remained: $ownerFiles", ownerFiles.none { it.endsWith(".intent") || it == paused.id })
        val lastDurablePause = requireNotNull(
            RecordingFileStore(root).archives(recover = false).single { it.id == paused.id }.session,
        )
        assertEquals(RecordingPhase.Paused, lastDurablePause.phase)
        assertNull(lastDurablePause.problem)
        assertFalse(lastDurablePause.finalSavePending)
        println(
            "C05 unpersistable end intent leaves the same paused disk state: " +
                "files=$durableFiles " +
                "ownerFiles=$ownerFiles " +
                "manifest=${File(File(root, paused.id), "manifest.json").readText(Charsets.UTF_8)}",
        )

        val restartedStore = RecordingFileStore(root, signals)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recovered = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertEquals(RecordingProblem.Storage, restarted.state.value.problem)
        assertTrue("the same session must remain retryable", recovered.canContinue)
        assertTrue("an unfinished final save stays pending", recovered.finalSavePending)
        assertFalse("a final-save failure must not become materializable", recovered.materializable)
        assertEquals(originalSamples, recovered.samples)
        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals(originalSamples, wavSamples(audio.readBytes()))
        PcmWavFile.validate(audio, originalSamples)
        assertTrue("the system end signal must survive the restart", signals.contains(paused.id))

        val baseline = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(paused.id, baseline.id)
        assertEquals(RecordingPhase.Interrupted, baseline.phase)
        assertEquals(RecordingProblem.Storage, baseline.problem)
        assertTrue(baseline.finalSavePending)
        assertFalse(baseline.materializable)
        assertTrue(
            "recovery must persist a durable failure marker once storage returns",
            blockedMarkers.any { it.isFile },
        )

        val beforeRetry = restarted.materialPlan(noteId)
        assertTrue(beforeRetry.included.isEmpty())
        assertEquals(listOf(paused.id), beforeRetry.excluded.map { it.id })
        assertEquals(1, beforeRetry.skippedRecordings)
        assertTrue(restarted.materialSessions(noteId).isEmpty())

        val secondStore = RecordingFileStore(root, signals)
        val second = RecordingRepository(secondStore)
        second.initialize()
        val afterRestart = requireNotNull(second.state.value.session)
        assertEquals(paused.id, afterRestart.id)
        assertEquals(RecordingPhase.Interrupted, afterRestart.phase)
        assertEquals(RecordingProblem.Storage, afterRestart.problem)
        assertTrue(afterRestart.finalSavePending)
        assertFalse(afterRestart.materializable)
        val afterRestartPlan = second.materialPlan(noteId)
        assertTrue(afterRestartPlan.included.isEmpty())
        assertEquals(listOf(paused.id), afterRestartPlan.excluded.map { it.id })
        assertEquals(1, afterRestartPlan.skippedRecordings)

        val failureNotification = RecordingNotifications.build(app, second.state.value)
        assertEquals("录音已中断", failureNotification.extras.getString("android.title"))
        val failureText = requireNotNull(failureNotification.extras.getString("android.text"))
        assertTrue(failureText.contains(RecordingProblem.Storage.message))
        assertTrue(failureText.contains("可继续本次录音"))
        assertFalse(failureText.contains("录音已保存"))
        val retry = failureNotification.actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))

        val retryService = recordingService(FakePcmInput(), second)
        retryService.onStartCommand(retryIntent, 0, 1)
        awaitState("the all-writes-blocked session is retried", repository = second) {
            it.session?.let { session ->
                session.id == paused.id && session.phase == RecordingPhase.Recording &&
                    session.samples > originalSamples
            } == true && !it.preparing
        }
        val retryNotification = RecordingNotifications.build(app, second.state.value)
        retryService.onStartCommand(actionIntent(retryNotification, 1), 0, 2)
        val completed = awaitState("the all-writes-blocked session is completed and saved", repository = second) {
            it.session?.let { session -> session.id == paused.id && session.phase == RecordingPhase.Completed } == true
        }.session!!
        assertEquals(paused.id, completed.id)
        blockedMarkers.forEach { marker -> assertFalse("${marker.name} must be cleared after Completed", marker.exists()) }

        val savedBaseline = requireNotNull(secondStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Completed, savedBaseline.phase)
        assertNull(savedBaseline.problem)
        assertFalse(savedBaseline.finalSavePending)
        assertTrue(savedBaseline.samples > originalSamples)
        assertArrayEquals(
            originalBytes,
            secondStore.audioFile(
                savedBaseline.id,
                requireNotNull(savedBaseline.chunks.firstOrNull { it.segment == 1 && it.samples > 0 }),
            ).readBytes(),
        )
        val savedPlan = second.materialPlan(noteId)
        assertEquals(listOf(paused.id), savedPlan.included.map { it.id })
        assertTrue(savedPlan.excluded.isEmpty())
        assertEquals(0, savedPlan.skippedRecordings)
        assertEquals(listOf(paused.id), second.materialSessions(noteId).map { it.id })
        assertEquals("录音已保存", RecordingNotifications.build(app, second.state.value).extras.getString("android.title"))
        assertEquals("Completed must clear the system end signal", emptySet<String>(), signals.ids())
    }

    @Test fun committedCompletedManifestIgnoresAndClearsStaleEndSignal() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val engine = RecordingEngine(store, noteId = noteId)
        engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 7 }, RecordingPolicy.SAMPLE_RATE / 10)
        signals.mark(engine.session.id)
        signals.failClear = true
        engine.finish()
        signals.failClear = false

        val completed = engine.session
        assertEquals(RecordingPhase.Completed, completed.phase)
        assertNull(completed.problem)
        assertTrue(completed.materializable)
        assertTrue(
            "a failed signal clear must leave the committed Completed manifest readable",
            signals.contains(completed.id),
        )

        val restartedStore = RecordingFileStore(root, signals)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recovered = requireNotNull(restarted.state.value.session)
        assertEquals(completed.id, recovered.id)
        assertEquals(RecordingPhase.Completed, recovered.phase)
        assertNull(recovered.problem)
        assertFalse(recovered.finalSavePending)
        assertTrue("a stale end signal must not downgrade a committed Completed manifest", recovered.materializable)
        assertFalse("a fresh recovery must retry and clear the stale signal", signals.contains(completed.id))

        val plan = restarted.materialPlan(noteId)
        assertEquals(listOf(completed.id), plan.included.map { it.id })
        assertTrue(plan.excluded.isEmpty())
        assertEquals(0, plan.skippedRecordings)
    }

    @Test fun committedInterruptedManifestKeepsItsOwnReasonOverEndSignal() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val engine = RecordingEngine(store, noteId = noteId)
        engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 4 }, RecordingPolicy.SAMPLE_RATE / 10)
        engine.pause()
        val paused = engine.session
        store.save(
            paused.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.Input,
                finalSavePending = true,
            ),
        )
        signals.mark(paused.id)

        val restartedStore = RecordingFileStore(root, signals)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recovered = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals("the committed Input reason must outrank the older end signal", RecordingProblem.Input, recovered.problem)
        assertTrue(recovered.finalSavePending)
        assertFalse(recovered.materializable)

        val beforeRetry = restarted.materialPlan(noteId)
        assertTrue(beforeRetry.included.isEmpty())
        assertEquals(listOf(paused.id), beforeRetry.excluded.map { it.id })
        assertEquals(1, beforeRetry.skippedRecordings)
        val notificationText = requireNotNull(
            RecordingNotifications.build(app, restarted.state.value).extras.getString("android.text"),
        )
        assertTrue(notificationText.contains(RecordingProblem.Input.message))
        assertFalse(notificationText.contains(RecordingProblem.Storage.message))

        val retry = RecordingEngine.reopen(restartedStore, recovered)
        retry.reopenInterrupted()
        retry.append(ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 6 }, RecordingPolicy.SAMPLE_RATE / 10)
        retry.finish()
        val completed = requireNotNull(restartedStore.archives(recover = false).single().session)
        assertEquals(RecordingPhase.Completed, completed.phase)
        assertNull(completed.problem)
        assertFalse(completed.finalSavePending)
        assertTrue(completed.materializable)
        assertFalse("Completed must clear the end signal", signals.contains(paused.id))
        val savedPlan = restarted.materialPlan(noteId)
        assertEquals(listOf(paused.id), savedPlan.included.map { it.id })
        assertEquals(0, savedPlan.skippedRecordings)
    }

    @Test fun staleForeignAndCompletedEndSignalsDoNotAffectAnotherSession() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val signaled = pausedSession(store, noteId, 3)
        val ordinary = pausedSession(store, noteId, 5)
        val completedEngine = RecordingEngine(store, noteId = noteId)
        completedEngine.append(
            ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 9 },
            RecordingPolicy.SAMPLE_RATE / 10,
        )
        completedEngine.finish()
        val completed = completedEngine.session
        val foreign = UUID.randomUUID().toString()

        signals.mark(signaled.id)
        signals.mark(completed.id)
        signals.mark(foreign)

        val restartedStore = RecordingFileStore(root, signals)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val archives = restartedStore.archives(recover = false).associateBy { it.id }

        val signaledRecovered = requireNotNull(archives.getValue(signaled.id).session)
        assertEquals(RecordingPhase.Interrupted, signaledRecovered.phase)
        assertEquals(RecordingProblem.Storage, signaledRecovered.problem)
        assertTrue(signaledRecovered.finalSavePending)
        assertFalse(signaledRecovered.materializable)

        val ordinaryRecovered = requireNotNull(archives.getValue(ordinary.id).session)
        assertEquals(RecordingPhase.Interrupted, ordinaryRecovered.phase)
        assertEquals(RecordingProblem.ProcessEnded, ordinaryRecovered.problem)
        assertFalse(ordinaryRecovered.finalSavePending)
        assertTrue(ordinaryRecovered.materializable)

        val completedRecovered = requireNotNull(archives.getValue(completed.id).session)
        assertEquals(RecordingPhase.Completed, completedRecovered.phase)
        assertTrue(completedRecovered.materializable)

        assertEquals(
            "only the unresolved same-session signal may remain",
            setOf(signaled.id),
            signals.ids(),
        )

        val plan = restarted.materialPlan(noteId)
        assertEquals(setOf(ordinary.id, completed.id), plan.included.map { it.id }.toSet())
        assertEquals(listOf(signaled.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)
    }

    @Test fun endSignalSubmissionFailureIsVisibleAndNeverClaimsSaved() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val service = recordingService(FakePcmInput())
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        awaitState("recording has samples before a failed end signal") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val activeNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(activeNotification, 0), 0, 2)
        val paused = awaitState("recording paused before a failed end signal") {
            it.session?.let { session -> session.phase == RecordingPhase.Paused } == true
        }.session!!
        val audio = requireNotNull(recordings.audioFiles(paused).singleOrNull())
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)

        signals.failMark = true
        val pausedNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(pausedNotification, 1), 0, 3)
        val failed = awaitState("the finish action settles after a rejected end signal") {
            it.session?.let { session ->
                session.id == paused.id && !session.active && !it.preparing
            } == true
        }.session!!
        assertEquals(RecordingPhase.Interrupted, failed.phase)
        assertEquals(RecordingProblem.Storage, failed.problem)
        assertEquals(paused.id, failed.id)
        assertTrue(signals.markAttempts.get() >= 1)
        assertTrue("a rejected system signal must not be published as durable", signals.ids().isEmpty())
        assertEquals(RecordingProblem.Storage, recordings.state.value.problem)
        assertFalse(failed.materializable)
        assertEquals(originalSamples, failed.samples)
        assertArrayEquals(originalBytes, audio.readBytes())
        PcmWavFile.validate(audio, originalSamples)

        val notification = RecordingNotifications.build(app, recordings.state.value)
        assertEquals("录音已中断", notification.extras.getString("android.title"))
        val text = requireNotNull(notification.extras.getString("android.text"))
        assertTrue(text.contains(RecordingProblem.Storage.message))
        assertFalse(text.contains("录音已保存"))
        val retry = notification.actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))

        val durable = requireNotNull(store.archives(recover = false).single().session)
        assertEquals(RecordingPhase.Interrupted, durable.phase)
        assertEquals(RecordingProblem.Storage, durable.problem)
        assertTrue(durable.finalSavePending)
        assertFalse(durable.materializable)
    }

    @Test fun emptyAndDamagedArchivesDoNotRetainEndSignalsAcrossColdStarts() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val emptyEngine = RecordingEngine(store, noteId = noteId)
        val emptyId = emptyEngine.session.id
        signals.mark(emptyId)
        emptyEngine.finish()
        val empty = requireNotNull(store.archives(recover = false).single { it.id == emptyId }.session)
        assertEquals(RecordingPhase.Interrupted, empty.phase)
        assertEquals(RecordingProblem.Empty, empty.problem)
        assertTrue(
            "an empty archive has no retry path, so its end signal must not be retained",
            signals.ids().isEmpty(),
        )

        // A signal left behind by an older build/process must not survive a fresh read either.
        signals.mark(emptyId)
        val emptyRestarted = RecordingRepository(RecordingFileStore(root, signals))
        emptyRestarted.initialize()
        assertEquals(RecordingProblem.Empty, emptyRestarted.state.value.session?.problem)
        assertTrue("a cold start must prune the empty archive's stale signal", signals.ids().isEmpty())
        assertTrue(emptyRestarted.materialPlan(noteId).included.isEmpty())
        assertEquals(1, emptyRestarted.materialPlan(noteId).skippedRecordings)

        val broken = pausedSession(store, noteId, 8)
        signals.mark(broken.id)
        File(File(root, broken.id), broken.chunks.single().fileName).delete()
        val damagedRepo = RecordingRepository(RecordingFileStore(root, signals))
        damagedRepo.initialize()
        val damaged = requireNotNull(damagedRepo.state.value.archives.firstOrNull { it.id == broken.id })
        assertTrue(damaged.damaged)
        assertTrue(
            "a damaged archive has no retry path, so its end signal must not be retained",
            signals.ids().isEmpty(),
        )
    }

    @Test fun finishAtServiceEntryPersistsEndSignalBeforeTheQueuedConsumerRuns() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val input = CheckpointThenBlockingPcmInput()
        val service = recordingService(input)
        try {
            service.onStartCommand(startIntent(service, noteId), 0, 1)
            val active = awaitState("the first checkpoint is durable before the finish action") {
                it.session?.let { session ->
                    session.phase == RecordingPhase.Recording &&
                        session.samples >= RecordingPolicy().checkpointSamples
                } == true && !it.preparing
            }.session!!
            assertTrue("the capture thread must block in read()", input.awaitBlocked())
            val audio = requireNotNull(recordings.audioFiles(active).singleOrNull())
            val originalBytes = audio.readBytes()
            val originalSamples = active.samples
            PcmWavFile.validate(audio, originalSamples)

            val notification = RecordingNotifications.build(app, recordings.state.value)
            service.onStartCommand(actionIntent(notification, 1), 0, 2)
            assertEquals(
                "the finish action must be committed before the queued consumer runs",
                setOf(active.id),
                signals.ids(),
            )

            val cold = RecordingRepository(RecordingFileStore(root, signals))
            cold.initialize()
            val recovered = requireNotNull(cold.state.value.session)
            assertEquals(active.id, recovered.id)
            assertEquals(RecordingPhase.Interrupted, recovered.phase)
            assertEquals(RecordingProblem.Storage, recovered.problem)
            assertTrue(recovered.finalSavePending)
            assertFalse(recovered.materializable)
            assertEquals(originalSamples, recovered.samples)
            assertArrayEquals(originalBytes, audio.readBytes())
            PcmWavFile.validate(audio, originalSamples)
            val plan = cold.materialPlan(noteId)
            assertTrue(plan.included.isEmpty())
            assertEquals(listOf(active.id), plan.excluded.map { it.id })
            assertEquals(1, plan.skippedRecordings)
            assertEquals(
                "继续本次录音",
                RecordingNotifications.build(app, cold.state.value).actions.single().title.toString(),
            )
        } finally {
            input.release()
            runCatching {
                awaitState("the blocked capture finalizes", timeoutMillis = 5_000L) {
                    it.session?.active != true && !it.preparing
                }
            }
            service.onDestroy()
        }
    }

    @Test fun finishAtServiceEntryRejectsStaleActionsAndIsIdempotent() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val input = CheckpointThenBlockingPcmInput()
        val service = recordingService(input)
        try {
            service.onStartCommand(startIntent(service, noteId), 0, 1)
            val active = awaitState("the entry-boundary recording reaches a checkpoint") {
                it.session?.let { session ->
                    session.phase == RecordingPhase.Recording &&
                        session.samples >= RecordingPolicy().checkpointSamples
                } == true && !it.preparing
            }.session!!
            assertTrue(input.awaitBlocked())
            val notification = RecordingNotifications.build(app, recordings.state.value)
            val finish = actionIntent(notification, 1)
            service.onStartCommand(finish, 0, 2)
            service.onStartCommand(finish, 0, 3)
            assertEquals(setOf(active.id), signals.ids())
            assertEquals("duplicate finish must not add a second durable signal", 1, signals.addAttempts.get())

            service.onStartCommand(
                Intent(finish).putExtra(RecordingController.SESSION, UUID.randomUUID().toString()),
                0,
                4,
            )
            val completedEngine = RecordingEngine(store, noteId = noteId)
            completedEngine.append(
                ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 3 },
                RecordingPolicy.SAMPLE_RATE / 10,
            )
            completedEngine.finish()
            val completed = completedEngine.session
            assertEquals(RecordingPhase.Completed, completed.phase)
            service.onStartCommand(
                Intent(finish).putExtra(RecordingController.SESSION, completed.id),
                0,
                5,
            )
            assertEquals(setOf(active.id), signals.ids())
            assertEquals(RecordingPhase.Recording, recordings.state.value.session?.phase)
        } finally {
            input.release()
            runCatching {
                awaitState("the blocked capture finalizes", timeoutMillis = 5_000L) {
                    it.session?.active != true && !it.preparing
                }
            }
            service.onDestroy()
        }
    }

    @Test fun firstPcmCheckpointRecoveryUsesRecoveredWavSamplesForTheEndSignal() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val engine = RecordingEngine(store, noteId = noteId)
        engine.append(
            ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 7 },
            RecordingPolicy.SAMPLE_RATE / 10,
        )
        val session = engine.session
        val manifest = requireNotNull(store.archives(recover = false).single { it.id == session.id }.session)
        assertEquals("the durable checkpoint must still report zero samples", 0, manifest.samples)
        val audio = store.audioFile(session.id, session.chunks.single())
        val originalBytes = audio.readBytes()
        val originalSamples = session.samples
        signals.mark(session.id)

        val cold = RecordingRepository(RecordingFileStore(root, signals))
        cold.initialize()
        val recovered = requireNotNull(cold.state.value.session)
        assertEquals(session.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertTrue(recovered.finalSavePending)
        assertFalse(recovered.materializable)
        assertEquals(originalSamples, recovered.samples)
        val repairedBytes = audio.readBytes()
        assertArrayEquals(
            "the uncheckpointed PCM payload must survive recovery",
            originalBytes.copyOfRange(44, originalBytes.size),
            repairedBytes.copyOfRange(44, repairedBytes.size),
        )
        PcmWavFile.validate(audio, originalSamples)
        val archived = requireNotNull(cold.state.value.archives.firstOrNull { it.id == session.id }?.session)
        assertEquals(RecordingProblem.Storage, archived.problem)
        assertTrue(archived.finalSavePending)
        val plan = cold.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(session.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)

        val pausedRoot = rootChild("paused")
        val pausedSignals = FakeRecordingEndSignalStore()
        val pausedStore = RecordingFileStore(pausedRoot, pausedSignals)
        val pausedEngine = RecordingEngine(pausedStore, noteId = noteId)
        pausedEngine.append(
            ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 5 },
            RecordingPolicy.SAMPLE_RATE / 10,
        )
        pausedEngine.pause()
        val paused = pausedEngine.session
        pausedSignals.mark(paused.id)
        val pausedCold = RecordingRepository(RecordingFileStore(pausedRoot, pausedSignals))
        pausedCold.initialize()
        val pausedRecovered = requireNotNull(
            pausedCold.state.value.archives.firstOrNull { it.id == paused.id }?.session,
        )
        assertEquals(RecordingPhase.Interrupted, pausedRecovered.phase)
        assertEquals(RecordingProblem.Storage, pausedRecovered.problem)
        assertTrue(pausedRecovered.finalSavePending)
        assertFalse(pausedRecovered.materializable)
        assertEquals(1, pausedCold.materialPlan(noteId).skippedRecordings)
    }

    @Test fun emptyDamagedAndOrdinaryArchivesKeepSignalCleanupBoundaries() {
        val noteId = UUID.randomUUID().toString()

        val emptyRoot = rootChild("empty")
        val emptySignals = FakeRecordingEndSignalStore()
        val emptyStore = RecordingFileStore(emptyRoot, emptySignals)
        val empty = emptyStore.create(System.currentTimeMillis(), noteId)
        emptySignals.mark(empty.id)
        val emptyCold = RecordingRepository(RecordingFileStore(emptyRoot, emptySignals))
        emptyCold.initialize()
        assertTrue("an empty archive must release its end signal", emptySignals.ids().isEmpty())
        val emptySession = requireNotNull(emptyCold.state.value.session)
        assertEquals(RecordingPhase.Interrupted, emptySession.phase)
        assertFalse(emptySession.materializable)

        val damagedRoot = rootChild("damaged")
        val damagedSignals = FakeRecordingEndSignalStore()
        val damagedStore = RecordingFileStore(damagedRoot, damagedSignals)
        val damagedEngine = RecordingEngine(damagedStore, noteId = noteId)
        damagedEngine.append(
            ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 6 },
            RecordingPolicy.SAMPLE_RATE / 10,
        )
        damagedEngine.pause()
        val damagedSession = damagedEngine.session
        damagedSignals.mark(damagedSession.id)
        assertTrue(
            File(File(damagedRoot, damagedSession.id), damagedSession.chunks.single().fileName).delete(),
        )
        val damagedCold = RecordingRepository(RecordingFileStore(damagedRoot, damagedSignals))
        damagedCold.initialize()
        val damaged = requireNotNull(damagedCold.state.value.archives.firstOrNull { it.id == damagedSession.id })
        assertTrue(damaged.damaged)
        assertTrue("a damaged archive must release its end signal", damagedSignals.ids().isEmpty())

        val ordinaryRoot = rootChild("ordinary")
        val ordinaryStore = RecordingFileStore(ordinaryRoot)
        val ordinaryEngine = RecordingEngine(ordinaryStore, noteId = noteId)
        ordinaryEngine.append(
            ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 8 },
            RecordingPolicy.SAMPLE_RATE / 10,
        )
        ordinaryEngine.pause()
        val ordinary = ordinaryEngine.session
        val ordinaryCold = RecordingRepository(RecordingFileStore(ordinaryRoot))
        ordinaryCold.initialize()
        val ordinaryRecovered = requireNotNull(ordinaryCold.state.value.session)
        assertEquals(ordinary.id, ordinaryRecovered.id)
        assertEquals(RecordingPhase.Interrupted, ordinaryRecovered.phase)
        assertEquals(RecordingProblem.ProcessEnded, ordinaryRecovered.problem)
        assertFalse(ordinaryRecovered.finalSavePending)
        assertTrue(ordinaryRecovered.materializable)
        assertEquals(listOf(ordinary.id), ordinaryCold.materialPlan(noteId).included.map { it.id })
    }

    @Test fun endSignalProtocolRejectsPartialWritesAndPartialClears() {
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        signals.mark(a)
        scheduler.failScheduleFor = AndroidRecordingEndSignalStore.JOB_ID
        assertThrows(IOException::class.java) { signals.mark(b) }
        assertEquals(setOf(a, b), knownIds(signals.snapshot()))
        scheduler.failScheduleFor = null

        val clearScheduler = FakeEndSignalScheduler()
        val clearSignals = AndroidRecordingEndSignalStore(app, clearScheduler)
        clearSignals.mark(a)
        clearSignals.mark(b)
        clearScheduler.failScheduleFor = AndroidRecordingEndSignalStore.JOB_ID_BACKUP
        assertThrows(IOException::class.java) { clearSignals.clear(a) }
        assertFalse("a partial clear must not keep A readable", clearSignals.contains(a))
        assertTrue(clearSignals.contains(b))
    }

    @Test fun staleEndSignalGenerationCannotKeepAClearedIdReadable() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        scheduler.put(
            AndroidRecordingEndSignalStore.buildJob(
                app, AndroidRecordingEndSignalStore.JOB_ID, setOf(a, b), 1L,
            ),
        )
        scheduler.put(
            AndroidRecordingEndSignalStore.buildJob(
                app, AndroidRecordingEndSignalStore.JOB_ID_BACKUP, setOf(b), 2L,
            ),
        )
        assertFalse("only the newest generation may be read", signals.contains(a))
        assertTrue(signals.contains(b))
    }

    @Test fun staleEndSignalJobReplayCannotEraseANewerGeneration() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        scheduler.put(
            AndroidRecordingEndSignalStore.buildJob(
                app, AndroidRecordingEndSignalStore.JOB_ID, setOf(a), 1L,
            ),
        )
        scheduler.put(
            AndroidRecordingEndSignalStore.buildJob(
                app, AndroidRecordingEndSignalStore.JOB_ID_BACKUP, setOf(a, b), 2L,
            ),
        )
        scheduler.cancel(AndroidRecordingEndSignalStore.JOB_ID)
        assertEquals(
            EndSignalJobReconcile.Done,
            signals.reconcileExecutedJob(AndroidRecordingEndSignalStore.JOB_ID, 1L, setOf(a)),
        )
        assertTrue("a stale executed job must not erase B", signals.contains(b))
        assertEquals(setOf(a, b), scheduler.ids(AndroidRecordingEndSignalStore.JOB_ID))
        assertEquals(setOf(a, b), scheduler.ids(AndroidRecordingEndSignalStore.JOB_ID_BACKUP))
        scheduler.cancel(AndroidRecordingEndSignalStore.JOB_ID)
        assertEquals(
            EndSignalJobReconcile.Done,
            signals.reconcileExecutedJob(AndroidRecordingEndSignalStore.JOB_ID, 1L, setOf(a)),
        )
        assertTrue(signals.contains(a))
        assertTrue(signals.contains(b))
    }

    @Test fun singleSlotEndSignalReRegistrationFailureIsRetryable() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val a = UUID.randomUUID().toString()
        scheduler.put(
            AndroidRecordingEndSignalStore.buildJob(
                app, AndroidRecordingEndSignalStore.JOB_ID, setOf(a), 1L,
            ),
        )
        scheduler.failScheduleFor = AndroidRecordingEndSignalStore.JOB_ID_BACKUP
        assertEquals(
            EndSignalJobReconcile.Retry,
            signals.reconcileExecutedJob(AndroidRecordingEndSignalStore.JOB_ID, 1L, setOf(a)),
        )
        assertEquals(setOf(a), scheduler.ids(AndroidRecordingEndSignalStore.JOB_ID))
    }

    @Test fun unreadableSystemEndSignalStateKeepsNonTerminalSessionsExcluded() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(store, noteId, 9)
        val audio = requireNotNull(recordings.audioFiles(paused).singleOrNull())
        val originalBytes = audio.readBytes()
        signals.mark(paused.id)
        signals.failRead = true

        val restarted = RecordingRepository(RecordingFileStore(root, signals))
        restarted.initialize()
        val recovered = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertTrue(recovered.finalSavePending)
        assertFalse(recovered.materializable)
        assertArrayEquals(originalBytes, audio.readBytes())
        val plan = restarted.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(paused.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)
        assertThrows(IOException::class.java) { signals.mark(UUID.randomUUID().toString()) }
        assertThrows(IOException::class.java) { signals.clear(paused.id) }

        signals.failRead = false
        val readable = RecordingRepository(RecordingFileStore(root, signals))
        readable.initialize()
        val readableRecovered = requireNotNull(readable.state.value.session)
        assertEquals(paused.id, readableRecovered.id)
        assertEquals(RecordingProblem.Storage, readableRecovered.problem)
        assertTrue(readableRecovered.finalSavePending)
        assertFalse(readableRecovered.materializable)
        assertEquals(1, readable.materialPlan(noteId).skippedRecordings)
    }

    @Test fun partiallyUnreadableEndSignalSlotsAreUnknownAndRejectWrites() {
        val scheduler = FakeEndSignalScheduler()
        val signals = AndroidRecordingEndSignalStore(app, scheduler)
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        scheduler.put(
            AndroidRecordingEndSignalStore.buildJob(app, AndroidRecordingEndSignalStore.JOB_ID, setOf(a), 1L),
        )
        scheduler.put(
            AndroidRecordingEndSignalStore.buildJob(
                app, AndroidRecordingEndSignalStore.JOB_ID_BACKUP, setOf(b), 1L,
            ),
        )
        scheduler.failQueryFor = AndroidRecordingEndSignalStore.JOB_ID_BACKUP
        assertEquals(RecordingEndSignalSnapshot.Unknown, signals.snapshot())
        assertThrows(IOException::class.java) { signals.mark(a) }
        assertThrows(IOException::class.java) { signals.clear(a) }
        assertEquals(setOf(a), scheduler.ids(AndroidRecordingEndSignalStore.JOB_ID))
        assertEquals(setOf(b), scheduler.ids(AndroidRecordingEndSignalStore.JOB_ID_BACKUP))
    }

    @Test fun archiveListingFailureKeepsSignalsUntilTheRootIsReadable() {
        val signals = useEndSignals()
        val noteId = UUID.randomUUID().toString()
        val paused = pausedSession(store, noteId, 11)
        signals.mark(paused.id)
        val listing = ToggleListingFile(root.path)
        listing.fail = true
        val repo = RecordingRepository(RecordingFileStore(listing, signals))
        repo.initialize()
        assertEquals(
            "an unreadable archive listing must not prune the signal",
            setOf(paused.id),
            signals.ids(),
        )

        listing.fail = false
        val plan = repo.materialPlan(noteId)
        assertTrue(plan.included.isEmpty())
        assertEquals(listOf(paused.id), plan.excluded.map { it.id })
        assertEquals(1, plan.skippedRecordings)
    }

    @Test fun permanentlyUndecodableArchiveDirectoriesReleaseEndSignalCapacity() {
        val signals = useEndSignals()
        signals.capacity = 32
        repeat(32) {
            val id = UUID.randomUUID().toString()
            File(root, id).apply { check(mkdirs()) }
            File(File(root, id), "manifest.json").writeText("{not-json", Charsets.UTF_8)
            signals.mark(id)
        }
        assertEquals(32, signals.ids().size)
        val repo = RecordingRepository(RecordingFileStore(root, signals))
        repo.initialize()
        assertTrue("undecodable archive directories must release their signals", signals.ids().isEmpty())
        val fresh = UUID.randomUUID().toString()
        signals.mark(fresh)
        assertEquals(setOf(fresh), signals.ids())
    }

    @Test fun newerFailureReasonBeatsOlderReadableMarkerAcrossRestart() {
        val noteId = UUID.randomUUID().toString()
        val setupStore = RecordingFileStore(root)
        val setupEngine = RecordingEngine(setupStore, noteId = noteId)
        setupEngine.append(ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 1 }, RecordingPolicy.SAMPLE_RATE / 10)
        setupEngine.pause()
        val paused = setupEngine.session

        val audio = setupStore.audioFile(paused.id, requireNotNull(paused.chunks.singleOrNull()))
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)

        val canonical = File(File(root, paused.id), "final-save-failure")
        canonical.writeText("Storage\n", Charsets.UTF_8)

        val firstStore = RecordingFileStore(root)
        val first = RecordingRepository(firstStore)
        first.initialize()
        val recoveredStorage = requireNotNull(first.state.value.session)
        assertEquals(paused.id, recoveredStorage.id)
        assertEquals(RecordingPhase.Interrupted, recoveredStorage.phase)
        assertEquals(RecordingProblem.Storage, recoveredStorage.problem)
        assertTrue(recoveredStorage.canContinue)
        assertTrue(recoveredStorage.finalSavePending)
        assertFalse(recoveredStorage.materializable)

        firstStore.markerWriteBlockedForTest = { marker -> marker == canonical }
        val retry = RecordingNotifications.build(app, first.state.value).actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))

        val failingService = recordingService(FailingReadPcmInput(), first)
        failingService.onStartCommand(retryIntent, 0, 1)
        val interrupted = awaitState("the retry is interrupted by input after the old marker", repository = first) {
            it.session?.let { session ->
                session.id == paused.id &&
                    session.phase == RecordingPhase.Interrupted &&
                    session.problem == RecordingProblem.Input &&
                    !it.preparing
            } == true
        }.session!!
        assertEquals(paused.id, interrupted.id)
        assertTrue(interrupted.canContinue)
        assertFalse(interrupted.materializable)
        assertEquals(originalSamples, interrupted.chunks.filter { it.segment == 1 }.sumOf { it.samples })

        val inputBaseline = requireNotNull(firstStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(paused.id, inputBaseline.id)
        assertEquals(RecordingPhase.Interrupted, inputBaseline.phase)
        assertEquals(RecordingProblem.Input, inputBaseline.problem)
        assertTrue(inputBaseline.finalSavePending)
        assertFalse(inputBaseline.materializable)
        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals("Storage", canonical.readText(Charsets.UTF_8).lineSequence().first())
        val newerMarkers = listOf(
            File(File(root, paused.id), "final-save-failure.recovery"),
            File(root, ".final-save-failure-${paused.id}"),
            File(ownerFailureRoot, paused.id),
        ).filter { it.isFile }
        assertTrue(
            "a newer fallback marker must carry Input",
            newerMarkers.any { it.readText(Charsets.UTF_8).lineSequence().first() == "Input" },
        )

        val inputPlan = first.materialPlan(noteId)
        assertTrue(inputPlan.included.isEmpty())
        assertEquals(listOf(paused.id), inputPlan.excluded.map { it.id })
        assertEquals(1, inputPlan.skippedRecordings)

        val restartedStore = RecordingFileStore(root)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recoveredInput = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recoveredInput.id)
        assertEquals(RecordingPhase.Interrupted, recoveredInput.phase)
        assertEquals(RecordingProblem.Input, recoveredInput.problem)
        assertEquals(RecordingProblem.Input, restarted.state.value.problem)
        assertTrue(recoveredInput.canContinue)
        assertTrue(recoveredInput.finalSavePending)
        assertFalse(recoveredInput.materializable)
        assertEquals(originalSamples, recoveredInput.samples)
        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals(originalSamples, wavSamples(audio.readBytes()))
        PcmWavFile.validate(audio, originalSamples)

        val persistedInput = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Interrupted, persistedInput.phase)
        assertEquals(RecordingProblem.Input, persistedInput.problem)
        assertTrue(persistedInput.finalSavePending)
        assertFalse(persistedInput.materializable)
        val restartedPlan = restarted.materialPlan(noteId)
        assertTrue(restartedPlan.included.isEmpty())
        assertEquals(listOf(paused.id), restartedPlan.excluded.map { it.id })
        assertEquals(1, restartedPlan.skippedRecordings)

        val inputNotification = RecordingNotifications.build(app, restarted.state.value)
        assertEquals("录音已中断", inputNotification.extras.getString("android.title"))
        val inputText = requireNotNull(inputNotification.extras.getString("android.text"))
        assertTrue(inputText.contains(RecordingProblem.Input.message))
        assertFalse(inputText.contains(RecordingProblem.Storage.message))
        assertFalse(inputText.contains("录音已保存"))
        val nextRetry = inputNotification.actions.single()
        assertEquals("继续本次录音", nextRetry.title.toString())
        val nextRetryIntent = shadowOf(nextRetry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, nextRetryIntent.action)
        assertEquals(paused.id, nextRetryIntent.getStringExtra(RecordingController.SESSION))

        val goodService = recordingService(FakePcmInput(), restarted)
        goodService.onStartCommand(nextRetryIntent, 0, 1)
        awaitState("the input-interrupted session is retried", repository = restarted) {
            it.session?.let { session ->
                session.id == paused.id && session.phase == RecordingPhase.Recording &&
                    session.samples > originalSamples
            } == true && !it.preparing
        }
        val completedNotification = RecordingNotifications.build(app, restarted.state.value)
        goodService.onStartCommand(actionIntent(completedNotification, 1), 0, 2)
        val completed = awaitState("the input-interrupted session is completed and saved", repository = restarted) {
            it.session?.let { session -> session.id == paused.id && session.phase == RecordingPhase.Completed } == true
        }.session!!
        assertEquals(paused.id, completed.id)
        listOf(
            canonical,
            File(File(root, paused.id), "final-save-failure.recovery"),
            File(root, ".final-save-failure-${paused.id}"),
            File(ownerFailureRoot, paused.id),
        ).forEach { marker -> assertFalse("${marker.name} must be cleared after Completed", marker.exists()) }

        val savedBaseline = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Completed, savedBaseline.phase)
        assertNull(savedBaseline.problem)
        assertFalse(savedBaseline.finalSavePending)
        assertTrue(savedBaseline.samples > originalSamples)
        assertArrayEquals(
            originalBytes,
            restartedStore.audioFile(
                savedBaseline.id,
                requireNotNull(savedBaseline.chunks.firstOrNull { it.segment == 1 && it.samples > 0 }),
            ).readBytes(),
        )
        val savedPlan = restarted.materialPlan(noteId)
        assertEquals(listOf(paused.id), savedPlan.included.map { it.id })
        assertTrue(savedPlan.excluded.isEmpty())
        assertEquals(0, savedPlan.skippedRecordings)
        assertEquals("录音已保存", RecordingNotifications.build(app, restarted.state.value).extras.getString("android.title"))
    }

    @Test fun ordinaryPausedProcessEndDoesNotBecomeFinalSaveFailure() {
        val noteId = UUID.randomUUID().toString()
        val service = recordingService(FakePcmInput())
        service.onStartCommand(startIntent(service, noteId), 0, 1)
        awaitState("recording has samples before an ordinary pause") {
            it.session?.let { session -> session.active && session.samples > 0 } == true && !it.preparing
        }
        val activeNotification = RecordingNotifications.build(app, recordings.state.value)
        service.onStartCommand(actionIntent(activeNotification, 0), 0, 2)
        val paused = awaitState("ordinary pause is persisted") {
            it.session?.let { session ->
                session.phase == RecordingPhase.Paused && session.samples > 0
            } == true
        }.session!!

        val audio = requireNotNull(recordings.audioFiles(paused).singleOrNull())
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)
        listOf(
            File(File(root, paused.id), "final-save-failure"),
            File(File(root, paused.id), "final-save-failure.recovery"),
            File(root, ".final-save-failure-${paused.id}"),
            File(ownerFailureRoot, paused.id),
            File(File(root, paused.id), "final-save-intent"),
            File(ownerFailureRoot, "${paused.id}.intent"),
        ).forEach { path -> assertFalse("${path.name} must not exist for an ordinary pause", path.exists()) }

        val restartedStore = RecordingFileStore(root)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recovered = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recovered.id)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertEquals(RecordingProblem.ProcessEnded, restarted.state.value.problem)
        assertFalse(recovered.finalSavePending)
        assertTrue(recovered.materializable)
        assertEquals(originalSamples, recovered.samples)
        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals(originalSamples, wavSamples(audio.readBytes()))

        val baseline = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Interrupted, baseline.phase)
        assertEquals(RecordingProblem.ProcessEnded, baseline.problem)
        assertFalse(baseline.finalSavePending)
        assertTrue(baseline.materializable)

        val plan = restarted.materialPlan(noteId)
        assertEquals(listOf(paused.id), plan.included.map { it.id })
        assertTrue(plan.excluded.isEmpty())
        assertEquals(0, plan.skippedRecordings)
        assertEquals(listOf(paused.id), restarted.materialSessions(noteId).map { it.id })

        val notification = RecordingNotifications.build(app, restarted.state.value)
        assertEquals("录音已中断", notification.extras.getString("android.title"))
        assertTrue(
            requireNotNull(notification.extras.getString("android.text"))
                .contains(RecordingProblem.ProcessEnded.message),
        )
        val retry = notification.actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))
    }

    @Test fun committedInputManifestWinsWhenEveryFailureMarkerUpdateFails() {
        val noteId = UUID.randomUUID().toString()
        val setupStore = RecordingFileStore(root)
        val setupEngine = RecordingEngine(setupStore, noteId = noteId)
        setupEngine.append(ShortArray(RecordingPolicy.SAMPLE_RATE / 10) { 1 }, RecordingPolicy.SAMPLE_RATE / 10)
        setupEngine.pause()
        val paused = setupEngine.session

        val audio = setupStore.audioFile(paused.id, requireNotNull(paused.chunks.singleOrNull()))
        val originalBytes = audio.readBytes()
        val originalSamples = paused.samples
        PcmWavFile.validate(audio, originalSamples)

        val oldStorageMarker = File(File(root, paused.id), "final-save-failure")
        oldStorageMarker.writeText("Storage\n", Charsets.UTF_8)

        val firstStore = RecordingFileStore(root)
        val first = RecordingRepository(firstStore)
        first.initialize()
        val recoveredStorage = requireNotNull(first.state.value.session)
        assertEquals(paused.id, recoveredStorage.id)
        assertEquals(RecordingPhase.Interrupted, recoveredStorage.phase)
        assertEquals(RecordingProblem.Storage, recoveredStorage.problem)
        assertTrue(recoveredStorage.finalSavePending)
        assertFalse(recoveredStorage.materializable)

        firstStore.markerWriteBlockedForTest = { true }
        val retry = RecordingNotifications.build(app, first.state.value).actions.single()
        assertEquals("继续本次录音", retry.title.toString())
        val retryIntent = shadowOf(retry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, retryIntent.action)
        assertEquals(paused.id, retryIntent.getStringExtra(RecordingController.SESSION))

        val failingService = recordingService(FailingReadPcmInput(), first)
        failingService.onStartCommand(retryIntent, 0, 1)
        val interrupted = awaitState("the retry is interrupted by input while every marker update fails", repository = first) {
            it.session?.let { session ->
                session.id == paused.id &&
                    session.phase == RecordingPhase.Interrupted &&
                    session.problem == RecordingProblem.Input &&
                    !it.preparing
            } == true
        }.session!!
        assertEquals(paused.id, interrupted.id)
        assertTrue(interrupted.finalSavePending)
        assertFalse(interrupted.materializable)

        val committed = requireNotNull(firstStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Interrupted, committed.phase)
        assertEquals(RecordingProblem.Input, committed.problem)
        assertTrue(committed.finalSavePending)
        assertFalse(committed.materializable)
        assertEquals("Storage", markerProblem(oldStorageMarker))
        firstStore.markerWriteBlockedForTest = null

        val restartedStore = RecordingFileStore(root)
        val restarted = RecordingRepository(restartedStore)
        restarted.initialize()
        val recoveredInput = requireNotNull(restarted.state.value.session)
        assertEquals(paused.id, recoveredInput.id)
        assertEquals(RecordingPhase.Interrupted, recoveredInput.phase)
        assertEquals(RecordingProblem.Input, recoveredInput.problem)
        assertEquals(RecordingProblem.Input, restarted.state.value.problem)
        assertTrue(recoveredInput.finalSavePending)
        assertFalse(recoveredInput.materializable)
        assertEquals(originalSamples, recoveredInput.samples)
        assertArrayEquals(originalBytes, audio.readBytes())
        assertEquals(originalSamples, wavSamples(audio.readBytes()))

        val baseline = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Interrupted, baseline.phase)
        assertEquals(RecordingProblem.Input, baseline.problem)
        assertTrue(baseline.finalSavePending)
        assertFalse(baseline.materializable)

        val beforeRetry = restarted.materialPlan(noteId)
        assertTrue(beforeRetry.included.isEmpty())
        assertEquals(listOf(paused.id), beforeRetry.excluded.map { it.id })
        assertEquals(1, beforeRetry.skippedRecordings)
        assertTrue(restarted.materialSessions(noteId).isEmpty())

        val notification = RecordingNotifications.build(app, restarted.state.value)
        val text = requireNotNull(notification.extras.getString("android.text"))
        assertTrue(text.contains(RecordingProblem.Input.message))
        assertFalse(text.contains(RecordingProblem.Storage.message))
        val nextRetry = notification.actions.single()
        assertEquals("继续本次录音", nextRetry.title.toString())
        val nextRetryIntent = shadowOf(nextRetry.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, nextRetryIntent.action)
        assertEquals(paused.id, nextRetryIntent.getStringExtra(RecordingController.SESSION))

        val goodService = recordingService(FakePcmInput(), restarted)
        goodService.onStartCommand(nextRetryIntent, 0, 1)
        awaitState("the committed Input session is retried", repository = restarted) {
            it.session?.let { session ->
                session.id == paused.id && session.phase == RecordingPhase.Recording &&
                    session.samples > originalSamples
            } == true && !it.preparing
        }
        val completedNotification = RecordingNotifications.build(app, restarted.state.value)
        goodService.onStartCommand(actionIntent(completedNotification, 1), 0, 2)
        val completed = awaitState("the committed Input session is completed and saved", repository = restarted) {
            it.session?.let { session -> session.id == paused.id && session.phase == RecordingPhase.Completed } == true
        }.session!!
        assertEquals(paused.id, completed.id)
        assertFalse(oldStorageMarker.exists())

        val savedBaseline = requireNotNull(restartedStore.archives(recover = false).single { it.id == paused.id }.session)
        assertEquals(RecordingPhase.Completed, savedBaseline.phase)
        assertNull(savedBaseline.problem)
        assertFalse(savedBaseline.finalSavePending)
        val savedPlan = restarted.materialPlan(noteId)
        assertEquals(listOf(paused.id), savedPlan.included.map { it.id })
        assertTrue(savedPlan.excluded.isEmpty())
        assertEquals(0, savedPlan.skippedRecordings)
    }

    private fun rootChild(label: String): File =
        File(root, "$label-${UUID.randomUUID()}").apply { check(mkdirs()) }

    private fun knownIds(snapshot: RecordingEndSignalSnapshot): Set<String> = when (snapshot) {
        is RecordingEndSignalSnapshot.Known -> snapshot.sessionIds
        RecordingEndSignalSnapshot.Unknown -> throw AssertionError("the end signal state must be readable")
    }

    private fun useEndSignals(): FakeRecordingEndSignalStore {
        val signals = FakeRecordingEndSignalStore()
        store = RecordingFileStore(root, signals)
        recordings = RecordingRepository(store)
        return signals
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

    private fun recordingService(input: PcmInput): RecordingService =
        recordingService(input, recordings)

    private fun recordingService(input: PcmInput, repository: RecordingRepository): RecordingService =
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

    private fun markerProblem(file: File): String =
        file.readText(Charsets.UTF_8).lineSequence().first()

    private fun wavSamples(bytes: ByteArray): Long =
        ByteBuffer.wrap(bytes, 40, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() / 2

    private fun awaitState(
        description: String,
        timeoutMillis: Long = 15_000,
        repository: RecordingRepository = recordings,
        predicate: (RecordingState) -> Boolean,
    ): RecordingState = try {
        runBlocking { withTimeout(timeoutMillis) { repository.state.first(predicate) } }
    } catch (error: TimeoutCancellationException) {
        throw AssertionError("Timed out waiting for $description", error)
    }

    private class FakeRecordingEndSignalStore : RecordingEndSignalStore {
        private val ids = java.util.Collections.synchronizedSet(linkedSetOf<String>())
        val markAttempts = AtomicInteger()
        val addAttempts = AtomicInteger()

        @Volatile var failMark = false
        @Volatile var failClear = false
        @Volatile var failRead = false
        @Volatile var capacity = Int.MAX_VALUE

        override fun mark(sessionId: String) {
            markAttempts.incrementAndGet()
            if (failMark) throw IOException("Synthetic system end signal failure")
            if (failRead) throw IOException("Synthetic system end signal read failure")
            synchronized(ids) {
                if (sessionId !in ids && ids.size >= capacity) {
                    throw IOException("Synthetic system end signal store is full")
                }
                if (ids.add(sessionId)) addAttempts.incrementAndGet()
            }
        }

        override fun contains(sessionId: String): Boolean {
            if (failRead) throw IOException("Synthetic system end signal read failure")
            return ids.contains(sessionId)
        }

        override fun clear(sessionId: String) {
            if (failClear) throw IOException("Synthetic system end signal clear failure")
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

        @Volatile var failScheduleFor: Int? = null
        @Volatile var failQueryFor: Int? = null

        override fun schedule(job: JobInfo): Int {
            if (job.id == failScheduleFor) return JobScheduler.RESULT_FAILURE
            jobs[job.id] = job
            return JobScheduler.RESULT_SUCCESS
        }

        override fun cancel(jobId: Int) {
            jobs.remove(jobId)
        }

        override fun pending(jobId: Int): JobInfo? {
            if (jobId == failQueryFor) throw IOException("Synthetic JobScheduler query failure")
            return jobs[jobId]
        }

        override fun allPendingJobs(): List<JobInfo>? =
            if (failQueryFor != null) null else jobs.values.toList()

        fun put(job: JobInfo) {
            jobs[job.id] = job
        }

        fun ids(jobId: Int): Set<String> =
            AndroidRecordingEndSignalStore.sessionIds(jobs[jobId]?.extras)

        fun raw(jobId: Int): JobInfo? = jobs[jobId]
    }

    private class ToggleListingFile(path: String) : File(path) {
        @Volatile var fail: Boolean = false

        override fun exists(): Boolean = true
        override fun isDirectory(): Boolean = true
        override fun listFiles(): Array<File>? = if (fail) null else super.listFiles()
    }

    private class CheckpointThenBlockingPcmInput : PcmInput {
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
                try {
                    released.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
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

    private class FakePcmInput : PcmInput {
        private var budget = 0
        private var value = 0
        val startCount = AtomicInteger()
        val pauseCount = AtomicInteger()

        override fun start() {
            startCount.incrementAndGet()
        }

        override fun pause() {
            pauseCount.incrementAndGet()
        }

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

    private class FailingReadPcmInput : PcmInput {
        val startCount = AtomicInteger()

        override fun start() {
            startCount.incrementAndGet()
        }

        override fun pause() = Unit

        override fun read(buffer: ShortArray): Int =
            throw IOException("Synthetic microphone read failure")

        override fun close() = Unit
    }
}
