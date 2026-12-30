package com.pim.app.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteArtifactUiModelsTest {
    @Test
    fun coverageShowsEveryMissingCountAndIssue() {
        val coverage = NoteArtifactCoverageUi(
            textBlocks = 3,
            transcriptSegments = 4,
            completedTranscriptSegments = 2,
            photos = 3,
            completedPhotos = 1,
            inkPreviews = 2,
            completedInkPreviews = 0,
            visionBatches = 5,
            completedVisionBatches = 4,
            serverReportsComplete = true,
            issues = listOf(NoteArtifactIssueUi("ImageMissing", "照片文件不可读")),
        )

        assertFalse(coverage.complete)
        assertEquals(
            listOf(
                "还有 2 段录音转写未完成（共4段）",
                "还有 2 张照片未完成（共3张）",
                "还有 2 份手写内容未完成（共2份）",
                "还有 1 项照片识别未完成（共5项）",
                "照片文件不可读",
            ),
            coverage.gapMessages,
        )
    }

    @Test
    fun inconsistentCompletedCountsCannotBePresentedAsComplete() {
        val coverage = NoteArtifactCoverageUi(
            textBlocks = 1,
            transcriptSegments = 2,
            completedTranscriptSegments = 3,
            photos = 0,
            completedPhotos = 0,
            inkPreviews = 0,
            completedInkPreviews = 0,
            visionBatches = 0,
            completedVisionBatches = 0,
            serverReportsComplete = true,
        )

        assertTrue(coverage.hasCountAnomaly)
        assertFalse(coverage.complete)
        assertEquals(
            listOf("服务器报告的录音转写数量不一致，请刷新确认。"),
            coverage.gapMessages,
        )
    }

    @Test
    fun candidateViewsAndRefreshNeverReplaceDirtyDraftOrItsBase() {
        val draft = dirtyDraft()
        val first = candidate("candidate-1", NoteArtifactCandidateOrigin.ModelOriginal)
            .copy(isServerHead = true)
        val second = candidate("candidate-2", NoteArtifactCandidateOrigin.FollowUpCandidate)
        val editor = NoteArtifactEditorUiState(
            kind = NoteArtifactKind.FullRecord,
            draft = draft,
            candidates = listOf(first, second),
            confirmedHeadCandidateId = first.candidateId,
        )

        val pending = editor.withPendingSelection(second.candidateId)
        assertSame(draft, pending.draft)
        assertEquals("server-base-1", pending.localBaseLabel)
        assertEquals(first.candidateId, pending.confirmedHeadCandidateId)
        assertEquals(second.candidateId, pending.pendingSelectionCandidateId)

        val viewed = pending.withSelectionSettled().withViewedCandidate(second.candidateId)
        assertSame(draft, viewed.draft)
        assertEquals(NoteArtifactContentView.ServerOriginal, viewed.contentView)
        assertEquals("server-base-1", viewed.localBaseLabel)
        assertEquals(first.candidateId, viewed.confirmedHeadCandidateId)

        val refreshed = viewed.withRefreshedCandidates(
            updatedCandidates = listOf(first),
            updatedPendingSelectionCandidateId = null,
            updatedWorkPhase = NoteArtifactWorkPhase.Running,
        )
        assertSame(draft, refreshed.draft)
        assertEquals("server-base-1", refreshed.localBaseLabel)
        assertEquals(NoteArtifactWorkPhase.Running, refreshed.workPhase)
        assertEquals(first.candidateId, refreshed.confirmedHeadCandidateId)
        assertEquals(second.candidateId, refreshed.viewedCandidateId)
        assertEquals(null, refreshed.viewedCandidate)
    }

    @Test
    fun noConfirmedHeadBlocksManualSaveAndDoesNotComeFromCandidateFallback() {
        val onlyCandidate = candidate("candidate-only", NoteArtifactCandidateOrigin.ModelOriginal)
        val editor = NoteArtifactEditorUiState(
            kind = NoteArtifactKind.FullRecord,
            draft = dirtyDraft().copy(dirty = false, text = "saved", savedText = "saved"),
            candidates = listOf(onlyCandidate),
            pendingSelectionCandidateId = onlyCandidate.candidateId,
        )

        assertFalse(editor.canSaveManualRevision)
        assertFalse(editor.canSelectCandidate(onlyCandidate.candidateId))
        assertEquals(null, editor.confirmedHeadCandidateId)

        val settled = editor.withSelectionSettled()
        assertTrue(settled.canSelectCandidate(onlyCandidate.candidateId))
        assertFalse(settled.canSaveManualRevision)
    }

    @Test
    fun replacingOneKindDoesNotChangeTheOtherArtifact() {
        val original = sampleState()
        val analysisEditor = original.analysis.copy(
            draft = dirtyDraft().copy(kind = NoteArtifactKind.Analysis),
            workPhase = NoteArtifactWorkPhase.Unknown,
        )

        val updated = original.withEditor(analysisEditor)

        assertSame(original.fullRecord, updated.fullRecord)
        assertSame(analysisEditor, updated.analysis)
    }

    @Test
    fun recoveryOnlyExcludesSucceededAndRunningAndNeverEnablesWhileTaskRuns() {
        val editor = NoteArtifactEditorUiState(
            kind = NoteArtifactKind.FullRecord,
            taskId = "task-1",
            taskPhase = "NeedsAttention",
            recoverySteps = listOf(
                NoteArtifactRecoveryStepUi("done", "RecordSynthesis", "Succeeded", 1),
                NoteArtifactRecoveryStepUi("running", "RecordSynthesis", "Running", 1),
                NoteArtifactRecoveryStepUi("failed", "RecordSynthesis", "Failed", 2),
                NoteArtifactRecoveryStepUi("blocked", "RecordSynthesis", "Blocked", 1),
                NoteArtifactRecoveryStepUi("cancelled", "RecordSynthesis", "Cancelled", 1),
            ),
        )

        assertEquals(listOf("failed", "blocked", "cancelled"), editor.retryableSteps.map { it.key })
        assertTrue(editor.canRetrySelectedSteps)
        assertFalse(editor.copy(taskPhase = "Running").canRetrySelectedSteps)
        assertFalse(editor.copy(taskPhase = "Blocked").canRetrySelectedSteps)
        val pendingReceipt = editor.copy(taskPhase = "Succeeded", retryReceiptPending = true)
        assertTrue(pendingReceipt.canRecover)
        assertFalse(pendingReceipt.canRetrySelectedSteps)
    }

    private fun dirtyDraft() = NoteArtifactDraft(
        localDraftId = "11111111-1111-4111-8111-111111111111",
        serverIdentity = "https://pim.example",
        ownerId = "22222222-2222-4222-8222-222222222222",
        noteId = "33333333-3333-4333-8333-333333333333",
        materialVersionId = "44444444-4444-4444-8444-444444444444",
        kind = NoteArtifactKind.FullRecord,
        localRevision = 2,
        text = "本机未同步草稿",
        savedText = "上次本机保存",
        dirty = true,
        baseServerArtifactVersionId = "server-base-1",
        expectedServerRevision = "server-revision-1",
        createdAtMillis = 1_000,
        updatedAtMillis = 2_000,
        savedAtMillis = 2_000,
    )

    private fun candidate(
        id: String,
        origin: NoteArtifactCandidateOrigin,
    ) = NoteArtifactCandidateUi(
        candidateId = id,
        serverVersionId = "version-$id",
        origin = origin,
        text = "candidate $id",
        createdAtLabel = "2026-10-29 10:00",
        baseServerArtifactVersionId = "server-base-1",
    )

    private fun sampleState() = NoteArtifactUiState(
        material = NoteArtifactMaterialUi(
            title = "固定材料",
            summary = "1 次录音",
            serverLabel = "https://pim.example",
            ownerLabel = "测试账号",
            noteId = "33333333-3333-4333-8333-333333333333",
            materialVersionId = "44444444-4444-4444-8444-444444444444",
            fixedAtLabel = "2026-10-29 10:00",
        ),
        coverage = NoteArtifactCoverageUi(
            textBlocks = 1,
            transcriptSegments = 1,
            completedTranscriptSegments = 1,
            photos = 0,
            completedPhotos = 0,
            inkPreviews = 0,
            completedInkPreviews = 0,
            visionBatches = 0,
            completedVisionBatches = 0,
            serverReportsComplete = true,
        ),
        fullRecord = NoteArtifactEditorUiState(
            kind = NoteArtifactKind.FullRecord,
            draft = dirtyDraft(),
        ),
        analysis = NoteArtifactEditorUiState(kind = NoteArtifactKind.Analysis),
    )
}
