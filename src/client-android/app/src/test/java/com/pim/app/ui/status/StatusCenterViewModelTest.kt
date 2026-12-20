package com.pim.app.ui.status

import com.pim.app.mobile.diagnostics.DiagnosticExportException
import com.pim.app.mobile.diagnostics.DiagnosticExportResult
import com.pim.app.mobile.sync.UsageOutboxRecoveryPreview
import com.pim.app.status.LegacyOutboxClaimPromptController
import com.pim.app.status.StatusAcceptedSignal
import com.pim.app.status.StatusActionRoute
import com.pim.app.status.StatusSyncActionRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StatusCenterViewModelTest {

    @Test
    fun manualProbeSuccessShowsCheckingThenCompleted() = runTest {
        val feedback = mutableListOf<StatusActionFeedback?>()

        runProbeWithFeedback(
            probe = {},
            feedbackSetter = { feedback.add(it) }
        )

        assertEquals(
            listOf(StatusActionFeedback.ProbeChecking, StatusActionFeedback.ProbeCompleted),
            feedback
        )
    }

    @Test
    fun probeExceptionShowsCheckingThenFailed() = runTest {
        val feedback = mutableListOf<StatusActionFeedback?>()

        runProbeWithFeedback(
            probe = { throw RuntimeException("probe failed") },
            feedbackSetter = { feedback.add(it) }
        )

        assertEquals(
            listOf(StatusActionFeedback.ProbeChecking, StatusActionFeedback.ProbeFailed),
            feedback
        )
    }

    @Test
    fun syncSubmitExceptionClearsOldAndSetsSyncSubmitFailed() = runTest {
        val feedback = mutableListOf<StatusActionFeedback?>()

        runSyncWithFeedback(
            sync = { throw RuntimeException("enqueue failed") },
            feedbackSetter = { feedback.add(it) }
        )

        assertEquals(
            listOf(null, StatusActionFeedback.SyncSubmitFailed),
            feedback
        )
    }

    @Test
    fun syncSubmitSuccessDoesNotLeaveSyncSubmitFailed() = runTest {
        val feedback = mutableListOf<StatusActionFeedback?>()

        runSyncWithFeedback(
            sync = { /* success */ },
            feedbackSetter = { feedback.add(it) }
        )

        assertEquals(listOf(null), feedback)
    }

    @Test
    fun syncCancellationExceptionIsNotConvertedToFeedback() = runTest {
        val feedback = mutableListOf<StatusActionFeedback?>()

        val result = kotlin.runCatching {
            runSyncWithFeedback(
                sync = { throw CancellationException() },
                feedbackSetter = { feedback.add(it) }
            )
        }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(listOf(null), feedback)
    }

    @Test
    fun syncDoesNotDuplicateAcceptedOrRefresh() = runTest {
        val signal = StatusAcceptedSignal()
        var syncCallCount = 0
        var refreshCount = 0
        val runner = StatusSyncActionRunner(
            syncNow = { _ -> syncCallCount++ },
            refresh = { refreshCount++ },
            acceptedSignal = signal
        )

        runner.run(StatusActionRoute.TriggerSync)

        assertEquals("syncNow runs exactly once", 1, syncCallCount)
        assertEquals("refresh runs exactly once", 1, refreshCount)
        assertTrue("accepted is published after syncNow succeeds", signal.state.value.isAccepted)
    }

    @Test
    fun probeCancellationExceptionIsNotConvertedToFailed() = runTest {
        val feedback = mutableListOf<StatusActionFeedback?>()

        val result = kotlin.runCatching {
            runProbeWithFeedback(
                probe = { throw CancellationException() },
                feedbackSetter = { feedback.add(it) }
            )
        }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(
            listOf(StatusActionFeedback.ProbeChecking),
            feedback
        )
    }

    @Test
    fun exportHelperSuccessWithoutCoordinates() = runTest {
        val file = File("/tmp/test.zip")
        val states = mutableListOf<ExportFeedbackState>()

        runExportWithFeedback(
            includeRecentLocations = false,
            export = { DiagnosticExportResult(file, 0) },
            onState = { states.add(it) }
        )

        assertEquals(2, states.size)
        assertEquals(ExportFeedbackState(isExporting = true), states[0])
        assertEquals(
            ExportFeedbackState(
                isExporting = false,
                feedback = DiagnosticExportFeedback.PackageReady,
                exportedFile = file,
                coordinateCount = 0
            ),
            states[1]
        )
    }

    @Test
    fun exportHelperSuccessWithCoordinates() = runTest {
        val file = File("/tmp/test.zip")
        val states = mutableListOf<ExportFeedbackState>()

        runExportWithFeedback(
            includeRecentLocations = true,
            export = { DiagnosticExportResult(file, 5) },
            onState = { states.add(it) }
        )

        assertEquals(2, states.size)
        assertEquals(ExportFeedbackState(isExporting = true), states[0])
        assertEquals(
            ExportFeedbackState(
                isExporting = false,
                feedback = DiagnosticExportFeedback.PackageReadyWithLocations,
                exportedFile = file,
                coordinateCount = 5
            ),
            states[1]
        )
    }

    @Test
    fun exportHelperInsufficientStorage() = runTest {
        val states = mutableListOf<ExportFeedbackState>()

        runExportWithFeedback(
            includeRecentLocations = false,
            export = { throw DiagnosticExportException("INSUFFICIENT_STORAGE", "no space") },
            onState = { states.add(it) }
        )

        assertEquals(2, states.size)
        assertEquals(ExportFeedbackState(isExporting = true), states[0])
        assertEquals(
            ExportFeedbackState(
                isExporting = false,
                feedback = DiagnosticExportFeedback.InsufficientStorage
            ),
            states[1]
        )
    }

    @Test
    fun exportHelperGeneralException() = runTest {
        val states = mutableListOf<ExportFeedbackState>()

        runExportWithFeedback(
            includeRecentLocations = false,
            export = { throw RuntimeException("generic failure") },
            onState = { states.add(it) }
        )

        assertEquals(2, states.size)
        assertEquals(ExportFeedbackState(isExporting = true), states[0])
        assertEquals(
            ExportFeedbackState(
                isExporting = false,
                feedback = DiagnosticExportFeedback.ExportFailed
            ),
            states[1]
        )
    }

    @Test
    fun exportHelperCancellationExceptionRethrows() = runTest {
        val states = mutableListOf<ExportFeedbackState>()

        val result = kotlin.runCatching {
            runExportWithFeedback(
                includeRecentLocations = false,
                export = { throw CancellationException() },
                onState = { states.add(it) }
            )
        }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(1, states.size)
        assertEquals(ExportFeedbackState(isExporting = true), states[0])
    }

    @Test
    fun beginExportPreventsDuplicateAndClearsPreviousResult() {
        val previousFile = File("/tmp/previous.zip")
        val started = beginDiagnosticExport(
            DiagnosticExportUiState(
                includeRecentLocations = true,
                showLocationConfirmation = true,
                exportedFile = previousFile,
                coordinateCount = 10,
                feedback = DiagnosticExportFeedback.PackageReadyWithLocations
            )
        )

        assertEquals(
            DiagnosticExportUiState(
                includeRecentLocations = true,
                isExporting = true
            ),
            started
        )
        assertEquals(
            null,
            beginDiagnosticExport(DiagnosticExportUiState(isExporting = true))
        )
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun locationExportRequiresALiveConfirmationAndInvalidatesStaleShares() = runTest {
        val calls = mutableListOf<Boolean>()
        val sensitiveFile = File("with-locations.zip")
        val controller = DiagnosticExportController(this) { includeLocations ->
            calls += includeLocations
            DiagnosticExportResult(sensitiveFile, 2)
        }

        controller.confirmLocationExport()
        controller.setIncludeRecentLocations(true)
        controller.requestDiagnosticExport()
        assertTrue(controller.state.value.showLocationConfirmation)
        controller.dismissLocationConfirmation()
        controller.confirmLocationExport()
        runCurrent()
        assertTrue(calls.isEmpty())
        assertEquals(DiagnosticExportUiState(includeRecentLocations = true), controller.state.value)

        controller.requestDiagnosticExport()
        controller.confirmLocationExport()
        controller.setIncludeRecentLocations(false)
        controller.requestDiagnosticExport()
        assertTrue(controller.state.value.isExporting)
        assertTrue(controller.state.value.includeRecentLocations)
        runCurrent()
        assertEquals(sensitiveFile, controller.state.value.exportedFile)
        controller.confirmLocationExport()
        controller.setIncludeRecentLocations(false)
        runCurrent()
        assertEquals(listOf(true), calls)
        assertEquals(DiagnosticExportUiState(), controller.state.value)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun failedExportClearsPreviousShareAndRequiresNewLocationConfirmationForRetry() = runTest {
        var attempts = 0
        val controller = DiagnosticExportController(this) {
            attempts++
            if (attempts == 2) throw DiagnosticExportException("EXPORT_FAILED", "synthetic error")
            DiagnosticExportResult(File("export-$attempts.zip"), 1)
        }
        controller.setIncludeRecentLocations(true)
        repeat(2) {
            controller.requestDiagnosticExport()
            controller.confirmLocationExport()
            runCurrent()
        }

        assertEquals(
            DiagnosticExportUiState(
                includeRecentLocations = true,
                feedback = DiagnosticExportFeedback.ExportFailed
            ),
            controller.state.value
        )
        controller.requestDiagnosticExport()
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(controller.state.value.showLocationConfirmation)
        controller.confirmLocationExport()
        runCurrent()
        assertEquals(File("export-3.zip"), controller.state.value.exportedFile)
        assertEquals(DiagnosticExportFeedback.PackageReadyWithLocations, controller.state.value.feedback)
    }

    @Test
    fun manualSyncControllerRequestWithoutConfirmationSubmitsFalse() = runTest {
        var submittedValue: Boolean? = null
        val controller = ManualSyncController(
            requiresConfirmation = { false },
            submit = { submittedValue = it }
        )

        controller.request()

        assertEquals(false, submittedValue)
        assertFalse(controller.showConfirmation.value)
    }

    @Test
    fun manualSyncControllerRequestWithConfirmationShowsDialog() {
        var submitted = false
        val controller = ManualSyncController(
            requiresConfirmation = { true },
            submit = { submitted = true }
        )

        controller.request()

        assertTrue(controller.showConfirmation.value)
        assertFalse("submit must not be called when confirmation is shown", submitted)
    }

    @Test
    fun manualSyncControllerConfirmHidesAndSubmitsTrue() {
        var submittedValue: Boolean? = null
        val controller = ManualSyncController(
            requiresConfirmation = { true },
            submit = { submittedValue = it }
        )
        controller.request()
        assertTrue(controller.showConfirmation.value)

        controller.confirm()

        assertFalse(controller.showConfirmation.value)
        assertEquals(true, submittedValue)
    }

    @Test
    fun manualSyncControllerDismissHidesWithoutSubmitting() {
        var submitted = false
        val controller = ManualSyncController(
            requiresConfirmation = { true },
            submit = { submitted = true }
        )
        controller.request()
        assertTrue(controller.showConfirmation.value)

        controller.dismiss()

        assertFalse(controller.showConfirmation.value)
        assertFalse("dismiss must not call submit", submitted)
    }

    @Test
    fun manualSyncControllerConfirmWithoutVisibleDialogDoesNotSubmit() {
        var submitCount = 0
        val controller = ManualSyncController(
            requiresConfirmation = { true },
            submit = { submitCount++ }
        )

        controller.confirm()

        assertEquals(0, submitCount)
    }

    @Test
    fun manualSyncControllerRepeatedConfirmSubmitsOnlyOnce() {
        var submitCount = 0
        val controller = ManualSyncController(
            requiresConfirmation = { true },
            submit = { submitCount++ }
        )
        controller.request()

        controller.confirm()
        controller.confirm()

        assertEquals(1, submitCount)
    }

    @Test
    fun legacyClaimPromptConfirmSubmitsClaimInsteadOfNormalSync() = runTest {
        val preview = legacyPreview()
        var normalSubmissions = 0
        var claimedPreview: UsageOutboxRecoveryPreview? = null
        val controller = LegacyOutboxClaimPromptController(
            preview = { preview },
            submitNormal = { normalSubmissions++ },
            submitClaim = { claimedPreview = it }
        )

        controller.requestSync()
        assertEquals(preview, controller.prompt.value)
        assertEquals(0, normalSubmissions)

        controller.confirm()

        assertEquals(preview, claimedPreview)
        assertEquals(0, normalSubmissions)
        assertEquals(null, controller.prompt.value)
    }

    @Test
    fun legacyClaimPromptDismissPreservesQueueWithoutSubmitting() = runTest {
        val preview = legacyPreview()
        var submissions = 0
        val controller = LegacyOutboxClaimPromptController(
            preview = { preview },
            submitNormal = { submissions++ },
            submitClaim = { submissions++ }
        )

        controller.requestSync()
        controller.dismiss()

        assertEquals(0, submissions)
        assertEquals(null, controller.prompt.value)
    }

    @Test
    fun noLegacyClaimPromptFallsThroughToNormalSync() = runTest {
        var normalSubmissions = 0
        var claimSubmissions = 0
        val controller = LegacyOutboxClaimPromptController(
            preview = { null },
            submitNormal = { normalSubmissions++ },
            submitClaim = { claimSubmissions++ }
        )

        controller.requestSync()

        assertEquals(1, normalSubmissions)
        assertEquals(0, claimSubmissions)
        assertEquals(null, controller.prompt.value)
    }

    private fun legacyPreview() = UsageOutboxRecoveryPreview(
        serverIdentity = "https://pim.example",
        ownerId = "11111111-1111-1111-1111-111111111111",
        ownerName = "Owner A",
        pendingCount = 42,
        earliestUtc = 1_000L,
        latestUtc = 9_000L
    )
}
