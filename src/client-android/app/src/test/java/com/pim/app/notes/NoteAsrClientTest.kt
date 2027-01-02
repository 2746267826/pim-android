package com.pim.app.notes

import com.pim.app.TestPimApp
import com.pim.core.contract.AiAsrDestinationConsent
import com.pim.core.contract.NoteAsrDestinationDto
import com.pim.core.contract.NoteAsrDestinationsDto
import com.pim.core.contract.NoteAsrDestinationsDtoApiResponse
import com.pim.core.contract.NoteAsrRouteConfigDto
import com.pim.core.contract.NoteAsrRouteConfigDtoApiResponse
import com.pim.core.contract.NoteAsrRouteConsent
import com.pim.core.contract.NoteAsrAttemptDto
import com.pim.core.contract.NoteAsrSegmentDto
import com.pim.core.contract.NoteAsrSegmentDispositionRequest
import com.pim.core.contract.NoteAsrSegmentResultRequest
import com.pim.core.contract.NoteAsrSegmentsDto
import com.pim.core.contract.NoteAsrSegmentsDtoApiResponse
import com.pim.core.contract.NoteAsrSourceDto
import com.pim.core.contract.NoteAsrSourcesSnapshotDto
import com.pim.core.contract.NoteAsrSourcesSnapshotDtoApiResponse
import com.pim.core.contract.NoteAsrTaskDto
import com.pim.core.contract.NoteAsrTaskDtoApiResponse
import com.pim.core.contract.NoteAsrTaskDtoIReadOnlyListApiResponse
import com.pim.core.contract.NoteAsrTranscriptSentenceDto
import com.pim.core.contract.RetryNoteAsrRequest
import com.pim.core.contract.StartNoteAsrRequest
import com.pim.core.network.ApiService
import com.pim.core.network.BoundUploadSession
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteAsrClientTest {
    @get:Rule val temp = TemporaryFolder()

    private val owner = "11111111-1111-4111-8111-111111111111"
    private val binding = BoundUploadSession("https://pim.example", owner)
    private val source = NoteAsrSourceDto(
        createdAt = "2026-10-29T00:00:00Z",
        hasConflict = false,
        isCurrent = true,
        noteId = "33333333-3333-4333-8333-333333333333",
        phase = "Uploaded",
        recordings = 1,
        sampleRate = 16_000,
        title = "固定课堂 A",
        totalSamples = 180 * 16_000L,
        versionId = "44444444-4444-4444-8444-444444444444",
    )
    private val destination = AiAsrDestinationConsent(
        confirmed = true,
        endpoint = "https://asr.example/v1/transcriptions",
        modelId = "55555555-5555-4555-8555-555555555555",
        modelRevision = "66666666-6666-4666-8666-666666666666",
        presetId = "mimo-v2",
        presetVersion = "2026-10-01",
    )
    private val routeConfigRevision = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val routeConsentVersion = "consent-2026-11-01"

    private fun store() = NoteAsrTaskStore.at(temp.root)
    private fun materials() = NoteMaterialStore.at(temp.root)

    private fun intent(): NoteAsrTaskRecord =
        store().createIntent(source, null, binding, "alice", destination, "auto")

    @Test fun lostCreateReceiptIsRecoveredByGetAndImportsTheAuthoritativeRouteSnapshot() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        server.loseStart = true
        val client = client(server)
        try { client.start(record); fail("Expected unknown receipt") } catch (_: IOException) { }
        val pending = store().read(record.taskId)
        assertEquals(NoteAsrIntentPhase.VerificationPending, pending.localPhase)
        assertEquals(1, server.startRequests.size)
        val fetched = client.get(record.taskId)
        assertEquals("cloud-asr", fetched.route)
        assertEquals(routeConfigRevision, fetched.routeConfigRevision)
        assertEquals(routeConsentVersion, fetched.routeConsentVersion)
        val importedAfterLostReceipt = store().read(record.taskId)
        assertEquals(fetched, importedAfterLostReceipt.task)
        assertEquals(NoteAsrIntentPhase.Accepted, importedAfterLostReceipt.localPhase)
    }

    @Test fun segmentPagesRetryWhenServerRevisionChangesDuringReadBeforeLocalImport() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(
            server.task("Succeeded", totalSegments = 3, completedSegments = 3),
            binding, "alice", null,
        )
        val nextRevision = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        server.afterSegmentPageRead = {
            server.advanceRevision(nextRevision)
            server.segmentOverrides[0] = server.segment(0).copy(transcript = "新修订片段")
        }

        val loaded = client(server).segments(record.taskId)

        assertEquals(nextRevision, loaded.task?.revision)
        assertEquals("新修订片段", loaded.segments.single { it.index == 0 }.transcript)
        assertTrue(loaded.segmentsComplete)
        assertEquals(2, server.segmentCalls)
    }

    @Test fun lostCreateReceiptCanExplicitlyReplayTheSameTaskIdWithoutGet() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        server.loseStart = true
        val client = client(server)
        try { client.start(record); fail("Expected unknown receipt") } catch (_: IOException) { }
        val pending = store().read(record.taskId)
        assertEquals(NoteAsrIntentPhase.VerificationPending, pending.localPhase)
        assertEquals(1, server.startRequests.size)
        try { client.replayStart(record.taskId, freshlyConfirmed = false); fail("Fresh page confirmation is required") }
        catch (_: IllegalArgumentException) { }
        assertEquals(1, server.startRequests.size)
        server.loseStart = false
        client.replayStart(record.taskId, freshlyConfirmed = true)
        assertEquals(2, server.startRequests.size)
        assertEquals(record.taskId, server.startRequests[0].taskId)
        assertEquals(record.taskId, server.startRequests[1].taskId)
        assertEquals(NoteAsrIntentPhase.Accepted, store().read(record.taskId).localPhase)
    }

    @Test fun authorizationFailureNeverBecomesUnknownOrSuccessful() = runBlocking {
        val record = intent()
        val server = Server(record.taskId).apply { startStatus = 403 }
        try { client(server).start(record); fail("Expected authorization failure") } catch (_: HttpException) { }
        val after = store().read(record.taskId)
        assertEquals(NoteAsrIntentPhase.NeedsLogin, after.localPhase)
        assertNull(after.task)
        assertFalse(after.canClaimWholeComplete())
    }

    @Test fun missingTaskOnRecheckSupersedesAStaleCachedSuccessView() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(
            server.task("Succeeded", totalSegments = 1, completedSegments = 1),
            binding, "alice", null,
        )
        server.getStatus = 404
        try { client(server).get(record.taskId); fail("Expected missing task") } catch (_: NoteAsrTaskMissingException) { }
        val after = store().read(record.taskId)
        assertEquals(NoteAsrIntentPhase.Unavailable, after.localPhase)
        assertEquals(NoteAsrStatus.Unknown, after.statusView(NoteUploadTarget(binding, "alice")).status)
        assertFalse(after.canClaimWholeComplete())
    }

    @Test fun segmentPaginationLoadsEveryInternalChunk() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Running", totalSegments = 5, completedSegments = 2), binding, "alice", null)
        val loaded = client(server).segments(record.taskId, pageSize = 2)
        assertEquals(listOf(0, 1, 2, 3, 4), loaded.segments.map { it.index })
        assertTrue(loaded.segmentsComplete)
        assertEquals(3, server.segmentCalls)
        assertFalse(loaded.canClaimWholeComplete())
    }

    @Test fun retryPersistsOneRetryIdAndOnlySelectsFailedOrUnknownChunks() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(
            server.task("NeedsAttention", totalSegments = 3, completedSegments = 1),
            binding, "alice", null,
        )
        client(server).segments(record.taskId)
        try { client(server).retry(record.taskId, listOf(0), true); fail("Succeeded chunk must not be retried") }
        catch (_: IllegalArgumentException) { }
        server.loseRetry = true
        try { client(server).retry(record.taskId, listOf(1), true); fail("Expected unknown retry receipt") }
        catch (_: IOException) { }
        val pending = store().read(record.taskId)
        assertEquals(NoteAsrIntentPhase.VerificationPending, pending.pendingRetry?.phase)
        val retryId = pending.pendingRetry!!.retryId
        assertEquals(1, server.retryRequests.size)
        server.loseRetry = false
        client(server).replayRetry(record.taskId, freshlyConfirmed = true)
        assertEquals(2, server.retryRequests.size)
        assertEquals(retryId, server.retryRequests[0].retryId)
        assertEquals(retryId, server.retryRequests[1].retryId)
        assertNull(store().read(record.taskId).pendingRetry)
    }

    @Test fun rejectedRetryIntentDoesNotReuseItsRetryIdForANewAttempt() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(
            server.task("NeedsAttention", totalSegments = 3, completedSegments = 1),
            binding, "alice", null,
        )
        client(server).segments(record.taskId)
        server.retryStatus = 409
        try { client(server).retry(record.taskId, listOf(1), true); fail("Expected rejected retry") }
        catch (_: HttpException) { }
        val rejected = store().read(record.taskId)
        assertEquals(NoteAsrIntentPhase.Rejected, rejected.pendingRetry?.phase)
        val firstRetryId = rejected.pendingRetry!!.retryId
        server.retryStatus = null
        client(server).retry(record.taskId, listOf(1), true)
        assertEquals(2, server.retryRequests.size)
        assertNotEquals(firstRetryId, server.retryRequests[1].retryId)
    }

    @Test fun unconfirmedRetryBlocksNewSelectionUntilExplicitReplayOfTheSameRetryId() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(
            server.task("NeedsAttention", totalSegments = 3, completedSegments = 1),
            binding, "alice", null,
        )
        client(server).segments(record.taskId)
        server.loseRetry = true
        try {
            client(server).retry(record.taskId, listOf(1), true)
            fail("Expected an unknown retry receipt")
        } catch (_: IOException) { }
        val pending = store().read(record.taskId)
        assertTrue(checkNotNull(pending.pendingRetry).requiresExplicitReplay())
        val retryId = checkNotNull(pending.pendingRetry).retryId
        store().update(record.taskId) {
            it.copy(
                pendingRetry = it.pendingRetry?.copy(phase = NoteAsrIntentPhase.Submitting),
                segments = it.segments.map { segment ->
                    if (segment.index == 2) segment.copy(status = "Failed", transcript = null) else segment
                },
                segmentsComplete = false,
            )
        }
        val ambiguous = store().read(record.taskId)
        assertTrue(checkNotNull(ambiguous.pendingRetry).requiresExplicitReplay())

        try {
            client(server).retry(record.taskId, listOf(2), true)
            fail("An unknown retry must block selecting a different slice")
        } catch (_: IllegalArgumentException) { }
        assertEquals(1, server.retryRequests.size)
        val unchanged = store().read(record.taskId)
        assertEquals(retryId, unchanged.pendingRetry?.retryId)
        assertEquals(listOf(1), unchanged.pendingRetry?.segmentIndexes)

        client(server).replayRetry(record.taskId, freshlyConfirmed = true)
        assertEquals(2, server.retryRequests.size)
        assertEquals(retryId, server.retryRequests[1].retryId)
        assertEquals(listOf(1), server.retryRequests[1].segmentIndexes)
        assertNull(store().read(record.taskId).pendingRetry)
    }

    @Test fun stopKeepsSuccessfulSegmentText() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(
            server.task("Running", totalSegments = 2, completedSegments = 1),
            binding, "alice", null,
        )
        val withSegments = client(server).segments(record.taskId)
        assertEquals("成功片文字", withSegments.segments[0].transcript)
        val stopped = client(server).stop(record.taskId)
        assertEquals("Stopped", stopped.task?.phase)
        assertEquals("成功片文字", stopped.segments[0].transcript)
        assertFalse(stopped.canClaimWholeComplete())
    }

    @Test fun unknownRetranscriptionReceiptBlocksResubmissionAndRefreshFindsTheOriginalChildTask() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        server.loseRetranscription = true
        server.applyRetranscriptionBeforeLostReceipt = true
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )

        try {
            client(server).retranscribeSegment(record.taskId, 0, destination, route)
            fail("Expected an unknown child task receipt")
        } catch (_: IOException) { }
        val unknown = store().read(record.taskId)
        val pending = checkNotNull(unknown.pendingRetranscriptionFor(0))
        assertTrue(pending.requiresVerification)
        assertEquals(1, server.retranscriptionRequests.size)
        assertEquals(listOf(record.taskId to 0), server.retranscriptionEntryPoints)
        try {
            client(server).retranscribeSegment(record.taskId, 0, destination, route)
            fail("Unknown retranscription must not submit a second request")
        } catch (_: IllegalArgumentException) { }
        assertEquals(1, server.retranscriptionRequests.size)

        client(server).get(record.taskId)
        val reconciled = client(server).reconcilePendingSegmentOperations(record.taskId)
        assertNull(reconciled.pendingRetranscriptionFor(0))
        assertEquals(pending.retryId, reconciled.segments.single { it.index == 0 }.retranscriptionTaskId)
        assertEquals(pending.retryId, server.retranscriptionRequests.single().retryId)
        assertEquals(listOf(record.taskId to 0), server.retranscriptionEntryPoints)
    }

    @Test fun persistedRetranscriptionIntentCanReplayAfterProcessExitBeforeTheFirstSend() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )
        val savedIntent = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store().read(record.taskId).task).revision,
            destination = destination,
            route = route,
            phase = NoteAsrIntentPhase.Submitting,
            createdAtMillis = 1L,
        )
        store().update(record.taskId) { it.withPendingRetranscription(savedIntent) }

        val recovered = client(server).replayRetranscription(record.taskId, savedIntent.segmentIndex)

        assertEquals(1, server.retranscriptionLookups.count { it == savedIntent.retryId })
        assertTrue(server.retranscriptionLookups.all { it == savedIntent.retryId || it == record.taskId })
        assertEquals(record.taskId, server.retranscriptionLookups.last())
        assertEquals(1, server.retranscriptionRequests.size)
        assertEquals(savedIntent.retryId, server.retranscriptionRequests.single().retryId)
        assertEquals(savedIntent.expectedRevision, server.retranscriptionRequests.single().expectedRevision)
        assertEquals(savedIntent.destination, server.retranscriptionRequests.single().consent)
        assertEquals(savedIntent.route, server.retranscriptionRequests.single().route)
        assertEquals(listOf(savedIntent.segmentIndex), server.retranscriptionRequests.single().segmentIndexes)
        assertEquals(1, server.retranscriptionCreations)
        assertEquals(listOf(record.taskId to savedIntent.segmentIndex), server.retranscriptionEntryPoints)
        assertNull(recovered.pendingRetranscriptionFor(savedIntent.segmentIndex))
        assertEquals(savedIntent.retryId, recovered.segments.single { it.index == savedIntent.segmentIndex }.retranscriptionTaskId)
    }

    @Test fun retranscriptionRecoveryFindsExistingChildWithoutPostingAgain() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )
        val savedIntent = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store().read(record.taskId).task).revision,
            destination = destination,
            route = route,
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1L,
        )
        store().update(record.taskId) { it.withPendingRetranscription(savedIntent) }
        server.acceptedRetranscriptions[savedIntent.retryId] =
            server.task("Queued", totalSegments = 3, completedSegments = 3).copy(
                taskId = savedIntent.retryId, sourceSegmentIndex = savedIntent.segmentIndex,
            )
        server.hideChildLookupOnceFor = savedIntent.retryId
        server.advanceRevision("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        server.segmentOverrides[savedIntent.segmentIndex] = server.segment(savedIntent.segmentIndex).copy(
            status = "Retranscribing",
            retranscriptionStatus = "Queued",
            retranscriptionTaskId = savedIntent.retryId,
        )

        val recovered = client(server).replayRetranscription(record.taskId, savedIntent.segmentIndex)

        assertEquals(1, server.retranscriptionLookups.count { it == savedIntent.retryId })
        assertTrue(server.retranscriptionLookups.all { it == savedIntent.retryId || it == record.taskId })
        assertTrue(server.retranscriptionRequests.isEmpty())
        assertNull(recovered.pendingRetranscriptionFor(savedIntent.segmentIndex))
        assertEquals(savedIntent.retryId, recovered.segments.single { it.index == savedIntent.segmentIndex }.retranscriptionTaskId)
    }

    @Test fun retranscriptionReplayUsesTheSameRetryIdWhenTheChildReadIsTemporarilyMissing() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )
        val savedIntent = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store().read(record.taskId).task).revision,
            destination = destination,
            route = route,
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1L,
        )
        store().update(record.taskId) { it.withPendingRetranscription(savedIntent) }
        server.acceptedRetranscriptions[savedIntent.retryId] =
            server.task("Queued", totalSegments = 3, completedSegments = 3).copy(
                taskId = savedIntent.retryId, sourceSegmentIndex = savedIntent.segmentIndex,
            )
        server.retranscriptionCreations = 1
        server.hideChildLookupOnceFor = savedIntent.retryId

        val recovered = client(server).replayRetranscription(record.taskId, savedIntent.segmentIndex)

        assertEquals(1, server.retranscriptionRequests.size)
        assertEquals(savedIntent.retryId, server.retranscriptionRequests.single().retryId)
        assertEquals(record.taskId, server.retranscriptionEntryPoints.single().first)
        assertEquals(savedIntent.segmentIndex, server.retranscriptionEntryPoints.single().second)
        assertEquals(1, server.retranscriptionCreations)
        assertEquals(setOf(savedIntent.retryId), server.acceptedRetranscriptions.keys)
        assertNull(recovered.pendingRetranscriptionFor(savedIntent.segmentIndex))
        assertEquals(savedIntent.retryId, recovered.segments.single { it.index == savedIntent.segmentIndex }.retranscriptionTaskId)
    }

    @Test fun retranscriptionRecoveryRejectsAChildForAnotherSegmentWithoutPosting() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )
        val savedIntent = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store().read(record.taskId).task).revision,
            destination = destination,
            route = route,
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1L,
        )
        store().update(record.taskId) { it.withPendingRetranscription(savedIntent) }
        server.acceptedRetranscriptions[savedIntent.retryId] =
            server.task("Queued", totalSegments = 3, completedSegments = 3).copy(
                taskId = savedIntent.retryId, sourceSegmentIndex = 2,
            )

        try {
            client(server).replayRetranscription(record.taskId, savedIntent.segmentIndex)
            fail("Recovery must reject a child task attached to another segment")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("片段入口不匹配"))
        }
        assertTrue(server.retranscriptionRequests.isEmpty())
    }

    @Test fun changedOriginalRevisionEndsUnknownRetranscriptionWithoutKeepingItsFence() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )
        val savedIntent = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store().read(record.taskId).task).revision,
            destination = destination,
            route = route,
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1L,
        )
        store().update(record.taskId) { it.withPendingRetranscription(savedIntent) }
        server.advanceRevision("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")

        try {
            client(server).replayRetranscription(record.taskId, savedIntent.segmentIndex)
            fail("An operation from an old task revision must not be resent")
        } catch (_: NoteAsrTaskMissingException) { }

        assertEquals(0, server.retranscriptionRequests.size)
        assertEquals(NoteAsrIntentPhase.Rejected, store().read(record.taskId).pendingRetranscriptionFor(0)?.phase)
        assertTrue(store().read(record.taskId).lastProblem.orEmpty().contains("原任务修订已变化"))
    }

    @Test fun changedOriginalSegmentEntryPointEndsUnknownRetranscriptionWithoutPosting() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val savedIntent = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store().read(record.taskId).task).revision,
            destination = destination,
            route = NoteAsrRouteConsent(
                batchScopeConfirmed = false,
                configRevision = routeConfigRevision,
                confirmed = true,
                consentVersion = routeConsentVersion,
                executionMode = "realtime",
                route = "cloud-asr",
            ),
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1L,
        )
        store().update(record.taskId) { it.withPendingRetranscription(savedIntent) }
        server.segmentOverrides[0] = server.segment(0).copy(
            status = "Failed",
            transcript = null,
            pendingTranscript = null,
        )

        try {
            client(server).replayRetranscription(record.taskId, savedIntent.segmentIndex)
            fail("An operation cannot be replayed after its original segment entry point changes")
        } catch (_: NoteAsrTaskMissingException) { }

        assertTrue(server.retranscriptionRequests.isEmpty())
        assertEquals(NoteAsrIntentPhase.Rejected, store().read(record.taskId).pendingRetranscriptionFor(0)?.phase)
        assertTrue(store().read(record.taskId).lastProblem.orEmpty().contains("原片段入口状态已变化"))
    }

    @Test fun explicitNoContentDispositionSupersedesAnUnknownUnsentRetranscription() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )
        val savedIntent = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store().read(record.taskId).task).revision,
            destination = destination,
            route = route,
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1L,
        )
        store().update(record.taskId) { it.withPendingRetranscription(savedIntent) }
        server.advanceRevision("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        server.segmentOverrides[0] = server.segment(0).copy(status = "NoContent", noContentMarked = true)

        val resolved = client(server).replayRetranscription(record.taskId, savedIntent.segmentIndex)

        assertTrue(resolved.segments.single { it.index == 0 }.isNoContentMarked())
        assertNull(resolved.pendingRetranscriptionFor(0))
        assertTrue(server.retranscriptionRequests.isEmpty())
    }

    @Test fun markingNoContentDuringUnknownRetranscriptionPreservesManualTextAgainstLateCandidate() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        server.segmentOverrides[0] = server.segment(0).copy(
            transcript = "用户保留的手改文字",
            transcriptManuallyModified = true,
        )
        client(server).segments(record.taskId)
        val pending = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store().read(record.taskId).task).revision,
            destination = destination,
            route = NoteAsrRouteConsent(
                batchScopeConfirmed = false,
                configRevision = routeConfigRevision,
                confirmed = true,
                consentVersion = routeConsentVersion,
                executionMode = "realtime",
                route = "cloud-asr",
            ),
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1L,
        )
        store().update(record.taskId) { it.withPendingRetranscription(pending) }

        val marked = client(server).markNoContent(record.taskId, 0)

        assertTrue(marked.segments.single { it.index == 0 }.isNoContentMarked())
        assertEquals("用户保留的手改文字", marked.segments.single { it.index == 0 }.transcript)
        assertEquals(true, marked.segments.single { it.index == 0 }.transcriptManuallyModified)
        assertEquals(1, server.segmentDispositionRequests.size)
        assertEquals(record.taskId, server.segmentDispositionRequests.single().first)
        assertEquals(0, server.segmentDispositionRequests.single().second)
        assertTrue(server.retranscriptionRequests.isEmpty())

        server.segmentOverrides[0] = server.segment(0).copy(
            status = "Succeeded",
            noContentMarked = false,
            transcript = "迟到的候选文字",
            pendingTranscript = "迟到的候选文字",
            transcriptManuallyModified = false,
        )
        val refreshed = client(server).segments(record.taskId)
        val segment = refreshed.segments.single { it.index == 0 }

        assertTrue(segment.isNoContentMarked())
        assertEquals("用户保留的手改文字", segment.transcript)
        assertEquals(true, segment.transcriptManuallyModified)
        assertEquals("迟到的候选文字", segment.pendingTranscript)
        assertEquals(pending.retryId, refreshed.pendingRetranscriptionFor(0)?.retryId)
        assertTrue(server.retranscriptionRequests.isEmpty())
    }

    @Test fun markingAndRestoringNoContentRestoresManualTranscriptAndSentenceProvenance() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(
            server.task("Succeeded", totalSegments = 3, completedSegments = 3),
            binding, "alice", null,
        )
        val sentence = NoteAsrTranscriptSentenceDto(
            endSeconds = 2.0 / 16_000,
            id = "sentence-before-no-content",
            ordinal = 0,
            sourceRequestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            startSeconds = 1.0 / 16_000,
            text = "用户手改文字",
            timestampEstimated = true,
        )
        val original = server.segment(0).copy(
            transcript = sentence.text,
            sentences = listOf(sentence),
            transcriptManuallyModified = true,
            transcriptResultIdentity = "d".repeat(64),
        )
        server.segmentOverrides[0] = original
        val client = client(server)
        client.segments(record.taskId)

        val marked = client.markNoContent(record.taskId, 0)

        assertTrue(marked.segments.single { it.index == 0 }.isNoContentMarked())
        assertEquals(original.transcript, marked.segments.single { it.index == 0 }.transcript)

        val restored = client.restoreNoContent(record.taskId, 0)
        val restoredSegment = restored.segments.single { it.index == 0 }

        assertFalse(restoredSegment.isNoContentMarked())
        assertEquals(original.transcript, restoredSegment.transcript)
        assertEquals(true, restoredSegment.transcriptManuallyModified)
        assertEquals(original.sentences, restoredSegment.sentences)
        assertEquals(original.transcriptResultIdentity, restoredSegment.transcriptResultIdentity)
        assertEquals(2, server.segmentDispositionRequests.size)
    }

    @Test fun markingNoContentKeepsPendingTranscriptAndSentenceCandidateForLaterComparison() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(
            server.task("Succeeded", totalSegments = 3, completedSegments = 3),
            binding, "alice", null,
        )
        val pendingSentence = NoteAsrTranscriptSentenceDto(
            endSeconds = 4.0 / 16_000,
            id = "sentence-pending-before-no-content",
            ordinal = 0,
            sourceRequestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            startSeconds = 2.0 / 16_000,
            text = "待比较的新句子",
            timestampEstimated = true,
        )
        server.segmentOverrides[0] = server.segment(0).copy(
            transcript = "人工保留的当前文字",
            pendingTranscript = pendingSentence.text,
            pendingSentences = listOf(pendingSentence),
            pendingSentenceTimelineHasGaps = true,
            receiptKind = "segment-retranscription",
            transcriptEditing = false,
            transcriptManuallyModified = true,
            transcriptResultIdentity = "pending-candidate-before-no-content",
        )
        val client = client(server)
        client.segments(record.taskId)
        val candidateIdentity = store().read(record.taskId).segments.single { it.index == 0 }
            .transcriptCandidateIdentity()
        val choiceFence = displayedTranscriptFence(record.taskId, 0)
        server.loseTranscriptResult = true
        try {
            client.resolveTranscriptResult(
                record.taskId, 0, "new", choiceFence.first, choiceFence.second,
            )
            fail("Expected an unknown result-choice receipt before the no-content action")
        } catch (_: IOException) { }
        assertTrue(checkNotNull(store().read(record.taskId).pendingTranscriptResult).requiresVerification)

        val marked = client.markNoContent(record.taskId, 0)
        val segment = marked.segments.single { it.index == 0 }

        assertTrue(segment.isNoContentMarked())
        assertEquals("人工保留的当前文字", segment.transcript)
        assertEquals(pendingSentence.text, segment.pendingTranscript)
        assertEquals(listOf(pendingSentence), segment.pendingSentences)
        assertEquals(true, segment.pendingSentenceTimelineHasGaps)
        assertEquals("segment-retranscription", segment.receiptKind)
        assertEquals(true, segment.transcriptManuallyModified)
        assertEquals(candidateIdentity, segment.transcriptCandidateIdentity())
        assertNull(marked.pendingTranscriptResult)
        assertEquals(1, server.transcriptResultRequests.size)

        val refreshed = client.segments(record.taskId).segments.single { it.index == 0 }
        assertTrue(refreshed.isNoContentMarked())
        assertEquals(pendingSentence.text, refreshed.pendingTranscript)
        assertEquals(listOf(pendingSentence), refreshed.pendingSentences)
        assertEquals(candidateIdentity, refreshed.transcriptCandidateIdentity())

        server.omitPendingCandidateWhenRestoringNoContent = true
        val restored = client.restoreNoContent(record.taskId, 0)
        val restoredSegment = restored.segments.single { it.index == 0 }
        assertFalse(restoredSegment.isNoContentMarked())
        assertEquals("人工保留的当前文字", restoredSegment.transcript)
        assertEquals(pendingSentence.text, restoredSegment.pendingTranscript)
        assertEquals(listOf(pendingSentence), restoredSegment.pendingSentences)
        assertEquals(true, restoredSegment.pendingSentenceTimelineHasGaps)
        assertEquals("segment-retranscription", restoredSegment.receiptKind)
        assertEquals(candidateIdentity, restoredSegment.transcriptCandidateIdentity())

        val refreshedAfterRestore = client(server).segments(record.taskId).segments.single { it.index == 0 }
        assertEquals(pendingSentence.text, refreshedAfterRestore.pendingTranscript)
        assertEquals(candidateIdentity, refreshedAfterRestore.transcriptCandidateIdentity())

        server.advanceRevision("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
        client.get(record.taskId)
        val afterRevisionChange = client.segments(record.taskId).segments.single { it.index == 0 }
        assertNull(afterRevisionChange.pendingTranscript)
    }

    @Test fun segmentDispositionChangeDoesNotReleaseSiblingNoContentSnapshot() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        server.segmentOverrides[0] = server.segment(0).copy(
            transcript = "第一段人工保留文字",
            transcriptManuallyModified = true,
        )
        val client = client(server)
        client.segments(record.taskId)

        val firstMarked = client.markNoContent(record.taskId, 0)
        assertTrue(firstMarked.segments.single { it.index == 0 }.isNoContentMarked())

        server.segmentOverrides[0] = server.segment(0).copy(
            transcript = "迟到候选不能解除第一段",
            pendingTranscript = "迟到候选不能解除第一段",
            transcriptManuallyModified = false,
        )
        val secondMarked = client.markNoContent(record.taskId, 1)
        val firstAfterSecondMark = secondMarked.segments.single { it.index == 0 }
        assertTrue(firstAfterSecondMark.isNoContentMarked())
        assertEquals("第一段人工保留文字", firstAfterSecondMark.transcript)
        assertEquals(true, firstAfterSecondMark.transcriptManuallyModified)
        assertEquals("迟到候选不能解除第一段", firstAfterSecondMark.pendingTranscript)
        assertTrue(secondMarked.segments.single { it.index == 1 }.isNoContentMarked())

        val secondRestored = client.restoreNoContent(record.taskId, 1)
        val firstAfterSecondRestore = secondRestored.segments.single { it.index == 0 }
        assertTrue(firstAfterSecondRestore.isNoContentMarked())
        assertEquals("第一段人工保留文字", firstAfterSecondRestore.transcript)
        assertEquals("迟到候选不能解除第一段", firstAfterSecondRestore.pendingTranscript)
        assertFalse(secondRestored.segments.single { it.index == 1 }.isNoContentMarked())
        assertEquals(3, server.segmentDispositionRequests.size)
    }

    @Test fun noContentRestoreDoesNotReattachCandidateAfterTaskRevisionChangesDuringSegmentRead() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        server.segmentOverrides[0] = server.segment(0).copy(
            transcript = "人工保留的当前文字",
            pendingTranscript = "已被服务器采用的候选",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "candidate-before-concurrent-restore",
        )
        val client = client(server)
        client.segments(record.taskId)
        client.markNoContent(record.taskId, 0)

        server.segmentUpdateAfterDispositionRequestNumber = 2
        server.segmentUpdateAfterDispositionRevision = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        server.segmentUpdateAfterDisposition = server.segment(0).copy(
            transcript = "服务器当前文字",
            noContentMarked = false,
            pendingTranscript = null,
            transcriptManuallyModified = false,
            transcriptResultIdentity = null,
        )
        val restored = client.restoreNoContent(record.taskId, 0).segments.single { it.index == 0 }

        assertFalse(restored.isNoContentMarked())
        assertEquals("服务器当前文字", restored.transcript)
        assertNull(restored.pendingTranscript)
        assertNull(restored.transcriptResultIdentity)
    }

    @Test fun retranscriptionVerifiesOriginalTaskAndSegmentEntryPointBeforeSending() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )

        try {
            client(server).retranscribeSegment("44444444-4444-4444-8444-444444444444", 0, destination, route)
            fail("A retranscription cannot use a different original task ID")
        } catch (_: Exception) { }
        assertTrue(server.retranscriptionEntryPoints.isEmpty())

        client(server).retranscribeSegment(record.taskId, 0, destination, route)

        assertEquals(listOf(record.taskId to 0), server.retranscriptionEntryPoints)
        assertEquals(1, server.retranscriptionRequests.size)
        assertEquals(listOf(0), server.retranscriptionRequests.single().segmentIndexes)
    }

    @Test fun persistedPreparedRetranscriptionKeepsItsIdentityUntilOriginalTaskIsChecked() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )
        val originalIntent = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store().read(record.taskId).task).revision,
            destination = destination,
            route = route,
            phase = NoteAsrIntentPhase.Prepared,
            createdAtMillis = 1L,
        )
        store().update(record.taskId) { it.withPendingRetranscription(originalIntent) }

        try {
            client(server).retranscribeSegment(record.taskId, 0, destination, route)
            fail("A persisted operation must not be replaced by a new retry ID")
        } catch (_: IllegalArgumentException) { }

        assertTrue(server.retranscriptionRequests.isEmpty())
        assertEquals(originalIntent.retryId, store().read(record.taskId).pendingRetranscriptionFor(0)?.retryId)
    }

    @Test fun concurrentRetranscriptionClaimsOnlyOneRequestForTheSegment() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        client(server).segments(record.taskId)
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )
        server.holdRetranscriptionReceipt = true
        val firstRequest = async(Dispatchers.IO) {
            client(server).retranscribeSegment(record.taskId, 0, destination, route)
        }
        assertTrue(server.retranscriptionStarted.await(5, TimeUnit.SECONDS))

        try {
            try {
                client(server).retranscribeSegment(record.taskId, 0, destination, route)
                fail("The second concurrent operation must be rejected before submission")
            } catch (_: IllegalArgumentException) { }
            assertEquals(1, server.retranscriptionRequests.size)
        } finally {
            server.releaseRetranscription.countDown()
        }

        firstRequest.await()
        assertEquals(1, server.retranscriptionRequests.size)
    }

    @Test fun unknownRetranscriptionDoesNotBlockAnotherSegmentAndUsesFreshTaskRevision() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        server.segmentOverrides[1] = server.segment(1).copy(status = "Succeeded", awaitingExplicitRetranscription = true)
        client(server).segments(record.taskId)
        server.loseRetranscription = true
        server.applyRetranscriptionBeforeLostReceipt = true
        val route = NoteAsrRouteConsent(
            batchScopeConfirmed = false,
            configRevision = routeConfigRevision,
            confirmed = true,
            consentVersion = routeConsentVersion,
            executionMode = "realtime",
            route = "cloud-asr",
        )

        try {
            client(server).retranscribeSegment(record.taskId, 0, destination, route)
            fail("Expected the first child-task receipt to be unknown")
        } catch (_: IOException) { }

        val first = checkNotNull(store().read(record.taskId).pendingRetranscriptionFor(0))
        assertTrue(first.requiresVerification)
        try {
            client(server).retranscribeSegment(record.taskId, 0, destination, route)
            fail("The same segment must remain fenced while its original child task is running")
        } catch (_: IllegalArgumentException) { }

        client(server).retranscribeSegment(record.taskId, 1, destination, route)

        val requests = server.retranscriptionRequests
        assertEquals(2, requests.size)
        assertEquals(first.expectedRevision, requests[0].expectedRevision)
        assertEquals("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", requests[1].expectedRevision)
        assertEquals(first.retryId, store().read(record.taskId).segments.single { it.index == 0 }.retranscriptionTaskId)
        assertEquals(requests[1].retryId, store().read(record.taskId).segments.single { it.index == 1 }.retranscriptionTaskId)
        assertNull(store().read(record.taskId).pendingRetranscriptionFor(0))
        assertNull(store().read(record.taskId).pendingRetranscriptionFor(1))
    }

    @Test fun unknownTranscriptChoiceReplaysOnlyTheSameRevisionFencedOperationId() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        val pendingSegment = server.segment(0).copy(
            pendingTranscript = "新转写文字",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "result-identity-1",
        )
        server.segmentOverrides[0] = pendingSegment
        client(server).segments(record.taskId)
        val displayedFence = displayedTranscriptFence(record.taskId, 0)
        server.loseTranscriptResult = true

        try {
            client(server).resolveTranscriptResult(
                record.taskId, 0, "new", displayedFence.first, displayedFence.second,
            )
            fail("Expected an unknown result-choice receipt")
        } catch (_: IOException) { }
        val pending = checkNotNull(store().read(record.taskId).pendingTranscriptResult)
        assertTrue(pending.requiresVerification)
        assertEquals("new", pending.choice)
        try {
            client(server).resolveTranscriptResult(
                record.taskId, 0, "current", displayedFence.first, displayedFence.second,
            )
            fail("Unknown receipt must fence out a different choice")
        } catch (_: IllegalArgumentException) { }

        client(server).replayTranscriptResult(record.taskId)
        assertEquals(2, server.transcriptResultRequests.size)
        assertEquals(server.transcriptResultRequests[0].operationId, server.transcriptResultRequests[1].operationId)
        assertEquals(server.transcriptResultRequests[0].expectedRevision, server.transcriptResultRequests[1].expectedRevision)
        assertEquals("new", server.transcriptResultRequests[1].choice)
        val adopted = store().read(record.taskId).segments.single { it.index == 0 }
        assertEquals("新转写文字", adopted.transcript)
        assertNull(adopted.pendingTranscript)
        assertNull(store().read(record.taskId).pendingTranscriptResult)
    }

    @Test fun adoptedTranscriptKeepsEstimatedSentenceTimingAndSourceRequestProvenance() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        val sourceRequestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val adoptedSentence = NoteAsrTranscriptSentenceDto(
            endSeconds = 2.0 / 16_000,
            id = "sentence-adopted-estimated",
            ordinal = 0,
            sourceRequestId = sourceRequestId,
            startSeconds = 1.0 / 16_000,
            text = "采用的句子",
            timestampEstimated = true,
        )
        server.segmentOverrides[0] = server.segment(0).copy(
            transcript = "用户手改原文",
            pendingTranscript = adoptedSentence.text,
            pendingSentences = listOf(adoptedSentence),
            transcriptManuallyModified = true,
            transcriptResultIdentity = "adopted-estimated-candidate",
        )
        val client = client(server)
        client.segments(record.taskId)
        val fence = displayedTranscriptFence(record.taskId, 0)

        client.resolveTranscriptResult(record.taskId, 0, "new", fence.first, fence.second)

        val accepted = store().read(record.taskId).segments.single { it.index == 0 }
        val sentence = checkNotNull(accepted.sentences).single()
        assertEquals("采用的句子", accepted.transcript)
        assertNull(accepted.pendingTranscript)
        assertNull(accepted.pendingSentences)
        assertEquals(sourceRequestId, sentence.sourceRequestId)
        assertEquals(true, sentence.timestampEstimated)
        assertEquals(1L, store().read(record.taskId).sentencePlaybackOffset(accepted, sentence))
    }

    @Test fun unknownKeepCurrentChoiceReplaysItsOperationWithoutReplacingHandwrittenText() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        server.segmentOverrides[0] = server.segment(0).copy(
            transcript = "用户校订后的当前文字",
            pendingTranscript = "模型新结果",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "result-identity-keep-current",
        )
        client(server).segments(record.taskId)
        val displayedFence = displayedTranscriptFence(record.taskId, 0)
        server.loseTranscriptResult = true
        server.applyTranscriptResultBeforeLostReceipt = true

        try {
            client(server).resolveTranscriptResult(
                record.taskId, 0, "current", displayedFence.first, displayedFence.second,
            )
            fail("Expected the keep-current receipt to be unknown")
        } catch (_: IOException) { }
        val pending = checkNotNull(store().read(record.taskId).pendingTranscriptResult)
        assertEquals("current", pending.choice)

        client(server).replayTranscriptResult(record.taskId)

        assertEquals(2, server.transcriptResultRequests.size)
        assertEquals(pending.operationId, server.transcriptResultRequests[1].operationId)
        assertEquals(pending.expectedRevision, server.transcriptResultRequests[1].expectedRevision)
        assertEquals("current", server.transcriptResultRequests[1].choice)
        val restored = store().read(record.taskId).segments.single { it.index == 0 }
        assertEquals("用户校订后的当前文字", restored.transcript)
        assertTrue(restored.transcriptManuallyModified == true)
        assertNull(restored.pendingTranscript)
        assertNull(store().read(record.taskId).pendingTranscriptResult)
    }

    @Test fun refreshingAChangedRevisionDropsUnknownTranscriptChoiceBeforeItCanReplay() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        server.segmentOverrides[0] = server.segment(0).copy(
            pendingTranscript = "待选择的新结果",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "result-identity-revision-fence",
        )
        client(server).segments(record.taskId)
        val displayedFence = displayedTranscriptFence(record.taskId, 0)
        server.loseTranscriptResult = true

        try {
            client(server).resolveTranscriptResult(
                record.taskId, 0, "new", displayedFence.first, displayedFence.second,
            )
            fail("Expected an unknown result-choice receipt")
        } catch (_: IOException) { }
        assertNotNull(store().read(record.taskId).pendingTranscriptResult)

        server.advanceRevision("dddddddd-dddd-4ddd-8ddd-dddddddddddd")
        val refreshedClient = client(server)
        refreshedClient.get(record.taskId)
        val reconciled = refreshedClient.reconcilePendingSegmentOperations(record.taskId)

        assertNull(reconciled.pendingTranscriptResult)
        try {
            refreshedClient.replayTranscriptResult(record.taskId)
            fail("A result choice from a stale task revision must not be replayed")
        } catch (_: NoteAsrTaskMissingException) { }
        assertEquals(1, server.transcriptResultRequests.size)
    }

    @Test fun transcriptChoiceUsesTheLatestTaskRevisionAfterRefreshingSegments() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        server.segmentOverrides[0] = server.segment(0).copy(
            pendingTranscript = "更新后的候选文字",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "result-identity-2",
        )
        val client = client(server)
        client.segments(record.taskId)
        val oldRevision = checkNotNull(store().read(record.taskId).task).revision
        server.advanceRevision("dddddddd-dddd-4ddd-8ddd-dddddddddddd")
        client.get(record.taskId)
        client.segments(record.taskId)
        val currentRevision = checkNotNull(store().read(record.taskId).task).revision
        assertNotEquals(oldRevision, currentRevision)

        val currentFence = displayedTranscriptFence(record.taskId, 0)
        client.resolveTranscriptResult(
            record.taskId, 0, "current", currentFence.first, currentFence.second,
        )

        assertEquals(currentRevision, server.transcriptResultRequests.single().expectedRevision)
        assertNotEquals(oldRevision, server.transcriptResultRequests.single().expectedRevision)
    }

    @Test fun staleDisplayedComparisonCannotChooseAfterCurrentTextChanges() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        server.segmentOverrides[0] = server.segment(0).copy(
            transcript = "初次比较时的手改文字",
            pendingTranscript = "模型候选",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "candidate-with-stable-model-result",
        )
        val client = client(server)
        client.segments(record.taskId)
        val displayedFence = displayedTranscriptFence(record.taskId, 0)

        server.segmentOverrides[0] = server.segment(0).copy(
            transcript = "随后保存的手改文字",
            pendingTranscript = "模型候选",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "candidate-with-stable-model-result",
        )

        try {
            client.resolveTranscriptResult(
                record.taskId, 0, "new", displayedFence.first, displayedFence.second,
            )
            fail("A selection from the previous candidate must be rejected")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("候选转写已变化"))
        }
        assertTrue(server.transcriptResultRequests.isEmpty())
    }

    @Test fun staleDisplayedComparisonCannotAdoptChangedPendingSentenceTimeline() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        val pendingSentences = listOf(
            NoteAsrTranscriptSentenceDto(
                id = "pending-a",
                ordinal = 0,
                startSeconds = 1.0,
                endSeconds = 2.0,
                text = "模型",
            ),
            NoteAsrTranscriptSentenceDto(
                id = "pending-b",
                ordinal = 1,
                startSeconds = 2.0,
                endSeconds = 3.0,
                text = "候选",
            ),
        )
        server.segmentOverrides[0] = server.segment(0).copy(
            pendingTranscript = "模型候选",
            pendingSentences = pendingSentences,
            transcriptManuallyModified = true,
            transcriptResultIdentity = "stable-transcript-result-id",
        )
        val client = client(server)
        client.segments(record.taskId)
        val displayedFence = displayedTranscriptFence(record.taskId, 0)

        server.segmentOverrides[0] = server.segment(0).copy(
            pendingTranscript = "模型候选",
            pendingSentences = pendingSentences.map { sentence ->
                if (sentence.id == "pending-b") sentence.copy(startSeconds = 2.25) else sentence
            },
            transcriptManuallyModified = true,
            transcriptResultIdentity = "stable-transcript-result-id",
        )

        try {
            client.resolveTranscriptResult(
                record.taskId, 0, "new", displayedFence.first, displayedFence.second,
            )
            fail("A displayed candidate cannot adopt a changed sentence timeline")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("候选转写已变化"))
        }
        assertTrue(server.transcriptResultRequests.isEmpty())
    }

    @Test fun unknownUnappliedTranscriptChoiceCannotSwitchToTheOtherChoice() = runBlocking {
        val record = intent()
        val server = Server(record.taskId)
        store().importRemote(server.task("Succeeded", totalSegments = 3, completedSegments = 3), binding, "alice", null)
        server.segmentOverrides[0] = server.segment(0).copy(
            pendingTranscript = "模型候选",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "candidate-locked-choice",
        )
        val client = client(server)
        client.segments(record.taskId)
        val displayedFence = displayedTranscriptFence(record.taskId, 0)
        server.loseTranscriptResult = true

        try {
            client.resolveTranscriptResult(
                record.taskId, 0, "new", displayedFence.first, displayedFence.second,
            )
            fail("Expected an unknown receipt before the server applies the choice")
        } catch (_: IOException) { }

        val pending = checkNotNull(store().read(record.taskId).pendingTranscriptResult)
        assertTrue(pending.requiresVerification)
        try {
            client.resolveTranscriptResult(
                record.taskId, 0, "current", displayedFence.first, displayedFence.second,
            )
            fail("An unknown choice must not be changed to another choice")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("回执仍待核对"))
        }
        assertEquals(1, server.transcriptResultRequests.size)
        assertEquals(pending.operationId, server.transcriptResultRequests.single().operationId)
    }

    @Test fun sourcePaginationDoesNotStopAtTheFirstServerPage() = runBlocking {
        val server = Server(newNoteId()).apply { sourceCount = 55 }
        val (sources, total) = client(server).sources()
        assertEquals(55, total)
        assertEquals(55, sources.size)
        assertEquals(2, server.sourceCalls)
        assertEquals(55, sources.map { it.versionId }.distinct().size)
    }

    @Test fun sourceSnapshotResponseDecodesSnapshotIdAndFeedsTheClient() = runBlocking {
        val payload = """
            {
              "code": 0,
              "data": {
                "items": [
                  {
                    "createdAt": "2026-12-09T00:00:00Z",
                    "hasConflict": false,
                    "isCurrent": true,
                    "noteId": "33333333-3333-4333-8333-333333333333",
                    "phase": "Uploaded",
                    "recordings": 1,
                    "sampleRate": 16000,
                    "title": "snapshot source",
                    "totalSamples": 16000,
                    "versionId": "44444444-4444-4444-8444-444444444444"
                  }
                ],
                "offset": 0,
                "snapshotId": "snapshot-2026-12-09",
                "total": 1
              },
              "message": "ok",
              "timestamp": "2026-12-09T00:00:00Z"
            }
        """.trimIndent()
        val decoded = NoteJson.decodeFromString<NoteAsrSourcesSnapshotDtoApiResponse>(payload)
        assertEquals("snapshot-2026-12-09", decoded.data?.snapshotId)
        val server = Server(newNoteId()).apply { sourceResponse = decoded }

        val (sources, total) = client(server).sources()

        assertEquals(1, total)
        assertEquals("snapshot source", sources.single().title)
        assertEquals(1, server.sourceCalls)
    }

    @Test fun sourcePaginationRejectsAChangedSnapshotId() = runBlocking {
        val server = Server(newNoteId()).apply {
            sourceCount = 55
            sourceSnapshotIdForCall = { call -> if (call == 1) "snapshot-a" else "snapshot-b" }
        }

        try {
            client(server).sources()
            fail("A source page from a different snapshot must not be merged")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message!!.contains("快照"))
        }
        assertEquals(2, server.sourceCalls)
    }

    @Test fun destinationDirectoryUsesOnlyTheGeneratedOwnerScopedDto() = runBlocking {
        val server = Server(newNoteId()).apply {
            destinations = listOf(
                NoteAsrDestinationDto(
                    backgroundProcessingAvailable = true,
                    displayName = "合成 ASR",
                    endpoint = "https://asr.example/v1/transcriptions",
                    languages = listOf("auto", "zh"),
                    model = "mimo-asr",
                    modelId = "55555555-5555-4555-8555-555555555555",
                    modelRevision = "66666666-6666-4666-8666-666666666666",
                    presetId = "mimo-v2",
                    presetVersion = "2026-10-01",
                ),
            )
        }
        val destinations = client(server).destinations()
        assertEquals(1, destinations.size)
        assertEquals("合成 ASR", destinations.single().displayName)
        assertEquals(listOf("auto", "zh"), destinations.single().languages)
    }

    @Test fun localRouteRetrySendsNoCloudConsentAndKeepsNullDestination() = runBlocking {
        val taskId = newNoteId()
        val server = Server(taskId).apply { localRoute = true }
        store().importRemote(
            server.task("NeedsAttention", totalSegments = 2, completedSegments = 0),
            binding,
            "alice",
            null,
        )
        client(server).segments(taskId, 20)

        val retried = client(server).retry(taskId, listOf(1), true)

        assertNull(server.retryRequests.single().consent)
        assertNull(retried.destination)
        assertEquals("local", retried.task?.route)
    }

    @Test fun cloudDestinationUsesSavedNoteAndPersistsTheServerReceipt() = runBlocking {
        val record = intent()
        val server = Server(record.taskId).apply {
            sourceResponse = NoteAsrSourcesSnapshotDtoApiResponse(
                code = 0,
                data = NoteAsrSourcesSnapshotDto(
                    items = listOf(source),
                    offset = 0,
                    snapshotId = "snapshot-cloud-source",
                    total = 1,
                ),
                message = "ok",
                timestamp = "2026-10-29T00:00:00Z",
            )
        }
        val client = client(server)
        val destination = client.destinations().single()
        val source = client.sources().first.single()
        assertEquals(record.versionId, source.versionId)
        assertEquals(record.destination, destination.asAsrConsent())

        val accepted = client.start(record)

        val request = server.startRequests.single()
        assertEquals(record.taskId, request.taskId)
        assertEquals(source.versionId, request.versionId)
        assertEquals(record.destination, request.consent)
        assertEquals("cloud-asr", accepted.task?.route)
        assertEquals(routeConfigRevision, accepted.task?.routeConfigRevision)
        assertEquals(routeConsentVersion, accepted.task?.routeConsentVersion)
        assertEquals(NoteAsrIntentPhase.Accepted, accepted.localPhase)
        assertEquals(accepted, store().read(record.taskId))
    }

    private fun client(server: Server) = NoteAsrClient(
        store(), materials(), server.api, binding, "alice",
    )

    private fun displayedTranscriptFence(taskId: String, segmentIndex: Int): Pair<String, String> {
        val record = store().read(taskId)
        val revision = checkNotNull(record.task).revision
        val segment = checkNotNull(record.segments.firstOrNull { it.index == segmentIndex })
        return revision to segment.transcriptCandidateIdentity()
    }

    private inner class Server(private val taskId: String) {
        var loseStart = false
        var loseRetry = false
        var loseRetranscription = false
        var holdRetranscriptionReceipt = false
        val retranscriptionStarted = CountDownLatch(1)
        val releaseRetranscription = CountDownLatch(1)
        var applyRetranscriptionBeforeLostReceipt = false
        var loseTranscriptResult = false
        var applyTranscriptResultBeforeLostReceipt = false
        var startStatus: Int? = null
        var getStatus: Int? = null
        var retryStatus: Int? = null
        var localRoute = false
        var hideChildLookupOnceFor: String? = null
        var retranscriptionCreations = 0
        var sourceCount = 0
        var sourceCalls = 0
        var sourceResponse: NoteAsrSourcesSnapshotDtoApiResponse? = null
        var sourceSnapshotIdForCall: ((Int) -> String)? = null
        var segmentCalls = 0
        var afterSegmentPageRead: (() -> Unit)? = null
        val retranscriptionRequests = mutableListOf<RetryNoteAsrRequest>()
        val retranscriptionEntryPoints = mutableListOf<Pair<String, Int>>()
        val retranscriptionLookups = mutableListOf<String>()
        val acceptedRetranscriptions = mutableMapOf<String, NoteAsrTaskDto>()
        val segmentDispositionRequests = mutableListOf<Triple<String, Int, NoteAsrSegmentDispositionRequest>>()
        private val noContentPreviousSegments = mutableMapOf<Int, NoteAsrSegmentDto>()
        var omitPendingCandidateWhenRestoringNoContent = false
        var segmentUpdateAfterDispositionRequestNumber: Int? = null
        var segmentUpdateAfterDispositionRevision: String? = null
        var segmentUpdateAfterDisposition: NoteAsrSegmentDto? = null
        val transcriptResultRequests = mutableListOf<NoteAsrSegmentResultRequest>()
        private val appliedTranscriptResultOperations = mutableSetOf<String>()
        val segmentOverrides = mutableMapOf<Int, NoteAsrSegmentDto>()
        var destinations = listOf(
            NoteAsrDestinationDto(
                backgroundProcessingAvailable = true,
                displayName = "合成 ASR",
                endpoint = "https://asr.example/v1/transcriptions",
                languages = listOf("auto"),
                model = "mimo-asr",
                modelId = "55555555-5555-4555-8555-555555555555",
                modelRevision = "66666666-6666-4666-8666-666666666666",
                presetId = "mimo-v2",
                presetVersion = "2026-10-01",
            ),
        )
        val startRequests = mutableListOf<StartNoteAsrRequest>()
        val retryRequests = mutableListOf<RetryNoteAsrRequest>()
        private var revision = "88888888-8888-4888-8888-888888888888"
        private var phase = "Queued"
        private var totalSegments = 3
        private var completedSegments = 0

        fun advanceRevision(value: String) {
            revision = value
        }

        fun task(phase: String, totalSegments: Int, completedSegments: Int): NoteAsrTaskDto {
            this.phase = phase
            this.totalSegments = totalSegments
            this.completedSegments = completedSegments
            return dto()
        }

        private fun dto() = NoteAsrTaskDto(
            backgroundProcessingAvailable = true,
            completedSamples = completedSegments * 60 * 16_000L,
            completedSegments = completedSegments,
            createdAt = "2026-10-29T00:00:00Z",
            destination = if (localRoute) null else destination,
            executionMode = if (localRoute) "realtime" else null,
            failedSegments = if (phase == "NeedsAttention") 1 else 0,
            inputSha256 = "a".repeat(64),
            isCanonicalInitial = false,
            language = "auto",
            manifestSha256 = "b".repeat(64),
            noteId = source.noteId,
            phase = phase,
            revision = revision,
            route = if (localRoute) "local" else "cloud-asr",
            routeConfigRevision = routeConfigRevision,
            routeConsentVersion = routeConsentVersion,
            sampleRate = 16_000,
            stopRequested = phase == "Stopped",
            taskId = taskId,
            totalSamples = totalSegments * 60 * 16_000L,
            totalSegments = totalSegments,
            updatedAt = "2026-10-29T00:01:00Z",
            versionId = source.versionId,
        )

        val api: ApiService = Proxy.newProxyInstance(
            ApiService::class.java.classLoader,
            arrayOf(ApiService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "startNoteAsrTask" -> {
                    val request = args!![0] as StartNoteAsrRequest
                    startRequests += request
                    startStatus?.let { status ->
                        failCall(args, HttpException(Response.error<Any>(status, "".toResponseBody())))
                    } ?: run {
                        if (loseStart) {
                            loseStart = false
                            failCall(args, IOException("synthetic lost create receipt"))
                        } else {
                            phase = "Queued"
                            completedSegments = 0
                            NoteAsrTaskDtoApiResponse(0, dto(), "ok", "2026-10-29T00:00:00Z")
                        }
                    }
                }
                "getNoteAsrTask" -> {
                    val requestedTaskId = args!![0] as String
                    retranscriptionLookups += requestedTaskId
                    val child = acceptedRetranscriptions[requestedTaskId]
                    when {
                        child != null && hideChildLookupOnceFor == requestedTaskId -> {
                            hideChildLookupOnceFor = null
                            failCall(args, HttpException(Response.error<Any>(404, "".toResponseBody())))
                        }
                        child != null -> NoteAsrTaskDtoApiResponse(0, child, "ok", "2026-10-29T00:00:00Z")
                        requestedTaskId != taskId -> failCall(
                            args, HttpException(Response.error<Any>(404, "".toResponseBody())),
                        )
                        getStatus != null -> failCall(
                            args, HttpException(Response.error<Any>(checkNotNull(getStatus), "".toResponseBody())),
                        )
                        else -> NoteAsrTaskDtoApiResponse(0, dto(), "ok", "2026-10-29T00:00:00Z")
                    }
                }
                "getNoteAsrTasks" -> NoteAsrTaskDtoIReadOnlyListApiResponse(
                    0, listOf(dto()), "ok", "2026-10-29T00:00:00Z",
                )
                "getNoteAsrDestinations" -> NoteAsrDestinationsDtoApiResponse(
                    0, NoteAsrDestinationsDto(items = destinations, total = destinations.size),
                    "ok", "2026-10-29T00:00:00Z",
                )
                "getNoteAsrRouteConfig" -> NoteAsrRouteConfigDtoApiResponse(
                    0,
                    NoteAsrRouteConfigDto(
                        cloudConfigured = true,
                        consentVersion = routeConsentVersion,
                        defaultRoute = "cloud-asr",
                        effectiveCloudRoute = "cloud-asr",
                        revision = routeConfigRevision,
                        updatedAt = "2026-10-29T00:00:00Z",
                    ),
                    "ok", "2026-10-29T00:00:00Z",
                )
                "getNoteAsrSources" -> {
                    sourceCalls++
                    val fixed = sourceResponse
                    if (fixed != null) {
                        fixed
                    } else {
                        val offset = args!![0] as Int
                        val limit = args[1] as Int
                        val items = (offset until minOf(offset + limit, sourceCount)).map { index ->
                            source.copy(
                                versionId = java.util.UUID.nameUUIDFromBytes("source-$index".toByteArray()).toString(),
                                title = "source $index",
                            )
                        }
                        NoteAsrSourcesSnapshotDtoApiResponse(
                            0,
                            NoteAsrSourcesSnapshotDto(
                                items = items,
                                offset = offset,
                                snapshotId = sourceSnapshotIdForCall?.invoke(sourceCalls) ?: "snapshot-$sourceCount",
                                total = sourceCount,
                            ),
                            "ok", "2026-10-29T00:00:00Z",
                        )
                    }
                }
                "getNoteAsrSegments" -> {
                    segmentCalls++
                    val updatedSegment = segmentUpdateAfterDisposition
                    if (updatedSegment != null &&
                        segmentDispositionRequests.size == segmentUpdateAfterDispositionRequestNumber) {
                        revision = checkNotNull(segmentUpdateAfterDispositionRevision)
                        segmentOverrides[updatedSegment.index] = updatedSegment
                        segmentUpdateAfterDispositionRequestNumber = null
                        segmentUpdateAfterDispositionRevision = null
                        segmentUpdateAfterDisposition = null
                    }
                    val offset = args!![1] as Int
                    val limit = args[2] as Int
                    val items = (offset until minOf(offset + limit, totalSegments)).map { index ->
                        segmentOverrides[index] ?: segment(index)
                    }
                    NoteAsrSegmentsDtoApiResponse(
                        0, NoteAsrSegmentsDto(items = items, offset = offset, total = totalSegments),
                        "ok", "2026-10-29T00:00:00Z",
                    ).also {
                        afterSegmentPageRead?.also { afterRead ->
                            afterSegmentPageRead = null
                            afterRead()
                        }
                    }
                }
                "stopNoteAsrTask" -> {
                    phase = "Stopped"
                    NoteAsrTaskDtoApiResponse(0, dto(), "ok", "2026-10-29T00:00:00Z")
                }
                "retryNoteAsrTask" -> {
                    val request = args!![1] as RetryNoteAsrRequest
                    retryRequests += request
                    retryStatus?.let { status ->
                        failCall(args, HttpException(Response.error<Any>(status, "".toResponseBody())))
                    } ?: run {
                        if (loseRetry) {
                            loseRetry = false
                            failCall(args, IOException("synthetic lost retry receipt"))
                        } else {
                            revision = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
                            phase = "Queued"
                            NoteAsrTaskDtoApiResponse(0, dto(), "ok", "2026-10-29T00:00:00Z")
                        }
                    }
                }
                "retranscribeNoteAsrSegment" -> {
                    val originalTaskId = args!![0] as String
                    val segmentIndex = args[1] as Int
                    val request = args[2] as RetryNoteAsrRequest
                    retranscriptionEntryPoints += originalTaskId to segmentIndex
                    retranscriptionRequests += request
                    if (holdRetranscriptionReceipt) {
                        retranscriptionStarted.countDown()
                        check(releaseRetranscription.await(5, TimeUnit.SECONDS))
                    }
                    val existingChild = acceptedRetranscriptions[request.retryId]
                    if (existingChild != null) {
                        revision = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
                        segmentOverrides[segmentIndex] = segment(segmentIndex).copy(
                            status = "Retranscribing",
                            retranscriptionStatus = "Queued",
                            retranscriptionTaskId = request.retryId,
                        )
                        NoteAsrTaskDtoApiResponse(0, existingChild, "replayed", "2026-10-29T00:00:00Z")
                    } else if (loseRetranscription) {
                        loseRetranscription = false
                        if (applyRetranscriptionBeforeLostReceipt) {
                            revision = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
                            acceptedRetranscriptions[request.retryId] = dto().copy(
                                taskId = request.retryId, sourceSegmentIndex = segmentIndex,
                            )
                            segmentOverrides[segmentIndex] = segment(segmentIndex).copy(
                                status = "Retranscribing",
                                retranscriptionStatus = "unknown",
                                retranscriptionTaskId = request.retryId,
                            )
                        }
                        failCall(args, IOException("synthetic lost retranscription receipt"))
                    } else {
                        revision = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
                        acceptedRetranscriptions[request.retryId] = dto().copy(
                            taskId = request.retryId, sourceSegmentIndex = segmentIndex,
                        )
                        retranscriptionCreations++
                        segmentOverrides[segmentIndex] = segment(segmentIndex).copy(
                            status = "Retranscribing",
                            retranscriptionStatus = "Queued",
                            retranscriptionTaskId = request.retryId,
                        )
                        NoteAsrTaskDtoApiResponse(
                            0,
                            checkNotNull(acceptedRetranscriptions[request.retryId]),
                            "ok", "2026-10-29T00:00:00Z",
                        )
                    }
                }
                "markNoteAsrSegmentNoContent", "restoreNoteAsrSegmentNoContent" -> {
                    val requestedTaskId = args!![0] as String
                    val segmentIndex = args[1] as Int
                    val request = args[2] as NoteAsrSegmentDispositionRequest
                    segmentDispositionRequests += Triple(requestedTaskId, segmentIndex, request)
                    revision = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
                    val previous = segmentOverrides[segmentIndex] ?: segment(segmentIndex)
                    segmentOverrides[segmentIndex] = if (method.name == "markNoteAsrSegmentNoContent") {
                        noContentPreviousSegments[segmentIndex] = previous
                        previous.copy(
                            status = "NoContent",
                            noContentMarked = true,
                            transcript = null,
                            pendingTranscript = null,
                            sentences = null,
                            transcriptManuallyModified = false,
                            transcriptResultIdentity = null,
                        )
                    } else {
                        val restored = noContentPreviousSegments.remove(segmentIndex)
                            ?.copy(noContentMarked = false)
                            ?: previous.copy(status = "Succeeded", noContentMarked = false)
                        if (omitPendingCandidateWhenRestoringNoContent) {
                            restored.copy(
                                pendingTranscript = null,
                                pendingSentences = null,
                                pendingSentenceTimelineHasGaps = null,
                                pendingSentenceTimelineHasOverlaps = null,
                                pendingSentenceTimelineIssue = null,
                                receiptKind = null,
                                transcriptResultIdentity = null,
                            )
                        } else restored
                    }
                    NoteAsrTaskDtoApiResponse(0, dto(), "ok", "2026-10-29T00:00:00Z")
                }
                "resolveNoteAsrSegmentTranscript" -> {
                    val segmentIndex = args!![1] as Int
                    val request = args[2] as NoteAsrSegmentResultRequest
                    transcriptResultRequests += request
                    if (request.operationId in appliedTranscriptResultOperations) {
                        NoteAsrTaskDtoApiResponse(0, dto(), "replayed", "2026-10-29T00:00:00Z")
                    } else if (loseTranscriptResult) {
                        loseTranscriptResult = false
                        if (applyTranscriptResultBeforeLostReceipt) {
                            val current = segmentOverrides[segmentIndex] ?: segment(segmentIndex)
                            revision = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
                            segmentOverrides[segmentIndex] = if (request.choice == "new") current.copy(
                                transcript = current.pendingTranscript,
                                sentences = current.pendingSentences,
                                pendingTranscript = null,
                                pendingSentences = null,
                                transcriptManuallyModified = false,
                            ) else current.copy(pendingTranscript = null, pendingSentences = null)
                            appliedTranscriptResultOperations += request.operationId
                        }
                        failCall(args, IOException("synthetic lost result-choice receipt"))
                    } else {
                        val current = segmentOverrides[segmentIndex] ?: segment(segmentIndex)
                        revision = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
                        segmentOverrides[segmentIndex] = if (request.choice == "new") current.copy(
                            transcript = current.pendingTranscript,
                            sentences = current.pendingSentences,
                            pendingTranscript = null,
                            pendingSentences = null,
                            transcriptManuallyModified = false,
                        ) else current.copy(pendingTranscript = null, pendingSentences = null)
                        appliedTranscriptResultOperations += request.operationId
                        NoteAsrTaskDtoApiResponse(0, dto(), "ok", "2026-10-29T00:00:00Z")
                    }
                }
                else -> error("Unexpected operation ${method.name}")
            }
        } as ApiService

        fun segment(index: Int): NoteAsrSegmentDto {
            val status = when {
                index == 0 -> "Succeeded"
                index == 1 -> "Failed"
                else -> "Running"
            }
            return NoteAsrSegmentDto(
                attempts = listOf(NoteAsrAttemptDto(
                    errorMessage = if (status == "Failed") "provider failed" else null,
                    requestId = java.util.UUID.nameUUIDFromBytes("attempt-$index".toByteArray()).toString(),
                    status = status,
                )),
                chunkIndex = index,
                index = index,
                recordingId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                recordingOffsetSamples = index * 60 * 16_000L,
                recordingSegment = 1,
                samples = 60 * 16_000L,
                sourceFileIndex = 0,
                sourceOffsetSamples = index * 60 * 16_000L,
                sourcePath = "recordings/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/s0001-c${index.toString().padStart(6, '0')}.wav",
                sourceSha256 = "c".repeat(64),
                status = status,
                timelineOffsetSamples = index * 60 * 16_000L,
                transcript = if (status == "Succeeded") "成功片文字" else null,
            )
        }
    }

    private fun failCall(args: Array<out Any?>, error: Throwable): Any {
        @Suppress("UNCHECKED_CAST")
        (args.last() as Continuation<Any?>).resumeWithException(error)
        return COROUTINE_SUSPENDED
    }
}
