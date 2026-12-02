package com.pim.app.notes

import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.network.ApiService
import com.pim.core.network.BoundUploadSession
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import timber.log.Timber

internal data class NoteRecordingProtection(
    val activeNoteIds: Set<String> = emptySet(),
    val activeSessionIds: Set<String> = emptySet(),
)

/**
 * Q07/F03 的本机留存编排。只有同时满足以下条件才删除本次固定版本的本机持久副本：
 * 完整 `Uploaded` 回执、服务器重新读回一致、版本仍是当前版、没有冲突/占用/共享引用、
 * 本机笔记仍是该修订且逐字一致。`Conflict` 一律保留；跨设备解决没有权威回执时也保留。
 */
internal class NoteRetentionEngine(
    private val jobs: NoteUploadStore,
    private val materials: NoteMaterialStore,
    private val notes: NoteFileStore,
    private val recordings: com.pim.app.recording.RecordingFileStore,
    private val history: NoteEditHistoryStore,
    private val usage: NoteMaterialUsage,
    private val api: ApiService?,
    private val boundTarget: () -> BoundUploadSession?,
    private val recordingProtection: (String) -> NoteRecordingProtection = { NoteRecordingProtection() },
    private val discardStagedCopy: (File) -> NoteRetentionStaging.DiscardOutcome =
        { NoteRetentionStaging.discard(it) },
    private val deleteBlobFile: (File) -> Boolean = { it.delete() },
    private val deleteHistoryFile: (String) -> Unit = { history.delete(it) },
    /** 隔离验收探针：在最终占用复核之前登记一份晚到占用。 */
    private val beforeRetirement: () -> Unit = {},
) {
    suspend fun attempt(jobId: String): NoteUploadJob = NoteRetentionStaging.withCleanupLock {
        NoteUploadJobLocks.withLock(jobId) {
            val job = jobs.read(jobId)
            when {
                job.retention.state == NoteRetentionState.Cleaned -> job
                job.phase == NoteUploadPhase.Conflict -> protect(
                    job,
                    "存在未解决的版本冲突；按 Q07 裁决保留本机原件，等待明确选版或合并",
                    crossDeviceBlocked = true,
                )
                job.phase != NoteUploadPhase.Uploaded -> job
                else -> tryClean(job)
            }
        }
    }

    private suspend fun tryClean(job: NoteUploadJob): NoteUploadJob {
        if (job.everConflicted && job.localResolutionEvidence == null) {
            return protect(
                job,
                "该版本曾处于冲突；缺少本机明确选版的权威解决回执，不能按远端当前态推断已解决",
                crossDeviceBlocked = true,
            )
        }
        val receipt = job.serverUpload
            ?: return fail(job, "缺少服务器完整回执；本机原件保留")
        if (receipt.phase != "Uploaded" || receipt.hasConflict) {
            return protect(job, "服务器尚未确认无冲突的完整 Uploaded 版本；本机原件保留")
        }
        if (job.uploadedBytes != job.totalBytes || receipt.confirmedBytes() != job.totalBytes ||
            receipt.files.isEmpty() || receipt.files.any { !it.isComplete() }) {
            return fail(job, "服务器逐块回执不完整；本机原件保留")
        }
        if (!receipt.isCurrent || receipt.currentVersionId != job.versionId) {
            return protect(job, "服务器当前版本不是此版本；只看到另一个 current 时保留本机原件")
        }
        peers(job).firstOrNull { peer ->
            peer.phase == NoteUploadPhase.Conflict || peer.serverUpload?.hasConflict == true ||
                (peer.everConflicted && peer.localResolutionEvidence == null)
        }?.let {
            return protect(job, "同一笔记仍有未解决的冲突候选；本机原件保留")
        }
        peers(job).firstOrNull { it.phase in activeUploadPhases }?.let {
            return protect(job, "同一笔记仍有上传任务；本机原件保留")
        }
        if (materials.hasUnreadySibling(job.noteId, job.versionId)) {
            return protect(job, "同一笔记仍有未完成的固定版本；本机原件保留")
        }
        val target = boundTarget()
        if (target == null || target != BoundUploadSession(job.serverIdentity, job.ownerId)) {
            return protect(job, "请登录任务原账号和服务器后再重试清理；本机原件保留")
        }

        val snapshot = runCatching { materials.uploadSnapshot(job.versionId) }.getOrNull()
        if (snapshot == null) {
            if (!materials.hasVersion(job.versionId)) {
                committedStagingResidual(job)?.let { label -> return residualFailure(job, label) }
                if (!notes.exists(job.noteId) && job.retention.pendingRecordingIds.isEmpty() &&
                    job.retention.pendingBlobHashes.isEmpty() && !job.retention.pendingHistoryDelete) {
                    return markCleaned(
                        job,
                        "本机固定副本已不存在",
                        deleted = job.retention.deletedPaths,
                        releasedBytes = job.retention.releasedBytes,
                        failures = emptyList(),
                        cloudVerified = job.retention.cloudVerifiedAtMillis,
                    )
                }
                // 上一次已经删除固定版本目录，只剩正文或录音副本没有删成功；继续按
                // 已核对过的同一任务身份完成剩余副本，不重新猜测版本归属。
                if (job.retention.versionCopyReleased) return tryCleanRemainder(job)
            }
            return fail(job, "固定材料版本无法读取；本机原件保留")
        }
        if (snapshot.versionId != job.versionId || snapshot.noteId != job.noteId ||
            snapshot.revision != job.revision || snapshot.sizeBytes != job.totalBytes ||
            materialDigest(snapshot.inputJson) != job.inputSha256 ||
            materialDigest(snapshot.manifestJson) != job.manifestSha256) {
            return protect(job, "本机固定稿与上传任务身份不一致；本机原件保留")
        }
        val localNote = if (notes.exists(job.noteId)) notes.read(job.noteId) else null
        if (localNote != null) {
            if (localNote.revision != job.revision) {
                return protect(job, "本机笔记已有更新修订 r${localNote.revision}；原件不是已上传的 r${job.revision}")
            }
            if (!materials.matchesPackagedNote(job.versionId, localNote)) {
                return protect(job, "本机原件与已上传固定稿不一致；原件保留")
            }
            val problems = runCatching { materials.verifyLocalSources(job.versionId) }
                .getOrElse { return fail(job, "本机原件校验失败：${it.message ?: "无法读取"}；原件保留") }
            if (problems.isNotEmpty()) {
                return protect(job, "本机原件校验不一致：${problems.take(3).joinToString("；")}；原件保留")
            }
        }

        val protection = recordingProtection(job.noteId)
        if (job.noteId in protection.activeNoteIds) {
            return protect(job, "录音仍在进行或尚未安全封口；本机原件保留")
        }
        if (snapshot.recordings.any { it.id in protection.activeSessionIds }) {
            return protect(job, "该版本的录音仍在进行；本机原件保留")
        }
        val usedKeys = listOf("note:${job.noteId}", "version:${job.versionId}") +
            snapshot.recordings.map { "recording:${it.id}" }
        usage.firstHeld(usedKeys)?.let { key ->
            val reason = when {
                key.startsWith("note:") -> "笔记正在编辑或播放；本机原件保留"
                key.startsWith("version:") -> "固定版本正在导出或处理；本机原件保留"
                else -> "录音正在播放或处理；本机原件保留"
            }
            return protect(job, reason)
        }

        val cloud = runCatching { verifyCloud(job, snapshot) }
            .getOrElse { error ->
                if (error is CancellationException) throw error
                return fail(job, "服务器回执暂时无法重新读取：${error.message ?: "未确认"}；本机原件保留")
            }
        if (!cloud.matches) {
            return protect(
                job,
                if (cloud.currentChanged) "服务器当前版本不是此版本；只看到另一个 current 时保留本机原件"
                else "服务器重新读回与完整 Uploaded 回执不一致；本机原件保留",
            )
        }

        beforeRetirement()
        val retirement = usage.beginRetirement(usedKeys)
            ?: return protect(job, "最终复核时出现播放、导出或编辑占用；本机原件保留")
        return try {
            deleteLocalCopies(job, snapshot, localNote)
        } finally {
            retirement.close()
        }
    }

    /**
     * 固定版本目录已删除、只剩正文或录音副本的续清理。此时不能再读回固定清单，
     * 所以只接受同一任务身份、同一修订，并重新核对服务器完整回执与摘要。
     */
    private suspend fun tryCleanRemainder(job: NoteUploadJob): NoteUploadJob {
        committedStagingResidual(job)?.let { label -> return residualFailure(job, label) }
        val localNote = if (notes.exists(job.noteId)) notes.read(job.noteId) else null
        if (localNote != null && localNote.revision != job.revision) {
            return protect(job, "本机笔记已有更新修订 r${localNote.revision}；不再清理剩余副本")
        }
        peers(job).firstOrNull { peer ->
            peer.phase == NoteUploadPhase.Conflict || peer.serverUpload?.hasConflict == true ||
                (peer.everConflicted && peer.localResolutionEvidence == null)
        }?.let { return protect(job, "同一笔记仍有未解决的冲突候选；本机原件保留") }
        if (materials.hasUnreadySibling(job.noteId, job.versionId)) {
            return protect(job, "同一笔记仍有未完成的固定版本；本机原件保留")
        }
        val protection = recordingProtection(job.noteId)
        if (job.noteId in protection.activeNoteIds) {
            return protect(job, "录音仍在进行或尚未安全封口；本机原件保留")
        }
        val pendingRecordings = job.retention.pendingRecordingIds.filter { recordings.exists(it) }
        if (pendingRecordings.any { it in protection.activeSessionIds }) {
            return protect(job, "该版本的录音仍在进行；本机原件保留")
        }
        val usedKeys = listOf("note:${job.noteId}") +
            pendingRecordings.map { "recording:$it" }
        usage.firstHeld(usedKeys)?.let { key ->
            return protect(
                job,
                if (key.startsWith("note:")) "笔记正在编辑或播放；本机原件保留"
                else "录音正在播放或处理；本机原件保留",
            )
        }
        val cloud = runCatching { verifyCloudReceipt(job) }
            .getOrElse { error ->
                if (error is CancellationException) throw error
                return fail(job, "服务器回执暂时无法重新读取：${error.message ?: "未确认"}；本机原件保留")
            }
        if (!cloud) return protect(job, "服务器重新读回与完整 Uploaded 回执不一致；本机原件保留")

        beforeRetirement()
        val retirement = usage.beginRetirement(usedKeys)
            ?: return protect(job, "最终复核时出现播放、导出或编辑占用；本机原件保留")
        return try {
            finishRemainder(job, localNote, pendingRecordings)
        } finally {
            retirement.close()
        }
    }

    /**
     * 固定版本目录已释放后的续清理。除了正文/录音，还必须继续处理上次未删成功的
     * Blob 与编辑历史，全部成功才进入 `Cleaned`。
     */
    private fun finishRemainder(
        job: NoteUploadJob,
        localNote: NoteDocument?,
        pendingRecordings: List<String>,
    ): NoteUploadJob {
        val shared = materials.recordingIdsReferencedElsewhere(job.versionId)
        val removableRecordings = pendingRecordings.filter { it !in shared }
        val staged = mutableListOf<StagedCopy>()
        val measures = mutableMapOf<StagedCopy, CopyMeasure>()
        try {
            removableRecordings.forEach { id ->
                recordings.stageForCleanup(id)?.let { stagedFile ->
                    val copy = StagedCopy(stagedFile, CopyKind.Recording, id)
                    staged += copy
                    measures[copy] = measure(stagedFile)
                }
            }
            if (localNote != null) notes.stageForCleanup(job.noteId)?.let { stagedFile ->
                val copy = StagedCopy(stagedFile, CopyKind.Note, job.noteId)
                staged += copy
                measures[copy] = measure(stagedFile)
            }
            val blocker = remainderBlocker(job, pendingRecordings, staged)
            if (blocker != null) {
                val restoreIssues = restore(staged)
                return protect(job, blocker + restoreSuffix(restoreIssues))
            }
            val deletion = discardStaged(staged)
            val failure = deletion.failure
            if (failure != null) {
                val restoreIssues = restore(staged.drop(failure.index))
                val failedCopy = staged[failure.index]
                val remainder = staged.drop(failure.index + 1)
                val pending = buildList {
                    if (failedCopy.kind == CopyKind.Recording) add(failedCopy.id)
                    addAll(remainder.filter { it.kind == CopyKind.Recording }.map { it.id })
                }
                val noteRemoved = staged.take(failure.index).any { it.kind == CopyKind.Note } ||
                    (failedCopy.kind == CopyKind.Note && failure.committed)
                val history = finishHistory(job, noteRemoved)
                val blobs = deletePendingVersionBlobs(job)
                return markFailed(
                    job,
                    "本机剩余副本清理未完成：${failure.message}；已提交删除项不回滚，" +
                        "可回滚项已恢复${restoreSuffix(restoreIssues)}；可再次检查",
                    listOf(failure.message) + restoreIssues + listOfNotNull(history.failure) + blobs.failures,
                    versionCopyReleased = true,
                    pendingRecordingIds = pending,
                    pendingBlobHashes = blobs.failedHashes,
                    pendingHistoryDelete = history.pending,
                    deletedPaths = job.retention.deletedPaths +
                        deletion.deleted.sumOf { measures.getValue(it).files } + failure.deletedFiles,
                    releasedBytes = job.retention.releasedBytes +
                        deletion.deleted.sumOf { measures.getValue(it).bytes } + blobs.deletedBytes +
                        failure.deletedBytes,
                )
            }
            val noteRemoved = staged.any { it.kind == CopyKind.Note }
            val history = finishHistory(job, noteRemoved)
            val blobs = deletePendingVersionBlobs(job)
            val failures = listOfNotNull(history.failure) + blobs.failures
            if (failures.isNotEmpty()) {
                return markFailed(
                    job,
                    "服务器已确认整版；本机剩余副本已删除，但部分共享材料或编辑历史暂未清理；可再次检查",
                    failures,
                    versionCopyReleased = true,
                    pendingRecordingIds = emptyList(),
                    pendingBlobHashes = blobs.failedHashes,
                    pendingHistoryDelete = history.pending,
                    deletedPaths = job.retention.deletedPaths + staged.sumOf { measures.getValue(it).files },
                    releasedBytes = job.retention.releasedBytes +
                        staged.sumOf { measures.getValue(it).bytes } + blobs.deletedBytes,
                )
            }
            committedStagingResidual(job)?.let { label -> return residualFailure(job, label) }
            return markCleaned(
                job,
                "服务器已确认整版；上次遗留的正文、录音、共享材料或编辑历史已清理",
                job.retention.deletedPaths + staged.sumOf { measures.getValue(it).files },
                job.retention.releasedBytes +
                    staged.sumOf { measures.getValue(it).bytes } + blobs.deletedBytes,
                emptyList(),
                cloudVerified = System.currentTimeMillis(),
            )
        } catch (error: CancellationException) {
            restore(staged)
            throw error
        } catch (error: Exception) {
            restore(staged)
            return fail(job, "本机剩余副本清理失败：${error.message ?: error.javaClass.simpleName}；原件保留")
        }
    }

    private fun remainderBlocker(
        job: NoteUploadJob,
        pendingRecordings: List<String>,
        staged: List<StagedCopy>,
    ): String? {
        val current = jobs.read(job.id)
        if (current.phase != NoteUploadPhase.Uploaded || current.serverUpload?.hasConflict == true) {
            return "上传任务在清理期间发生变化；本机原件已恢复"
        }
        if (peers(job).any { it.phase == NoteUploadPhase.Conflict || it.serverUpload?.hasConflict == true }) {
            return "清理期间出现冲突候选；本机原件已恢复"
        }
        if (boundTarget() != BoundUploadSession(job.serverIdentity, job.ownerId)) {
            return "清理期间账号或服务器变化；本机原件已恢复"
        }
        if (materials.hasUnreadySibling(job.noteId, job.versionId)) {
            return "清理期间出现未完成的固定版本；本机原件已恢复"
        }
        if (usage.firstHeld(listOf("note:${job.noteId}") + pendingRecordings.map { "recording:$it" }) != null) {
            return "清理期间出现播放、导出或编辑占用；本机原件已恢复"
        }
        changedLocalNote(job, staged)?.let { return it }
        val protection = recordingProtection(job.noteId)
        if (job.noteId in protection.activeNoteIds || pendingRecordings.any { it in protection.activeSessionIds }) {
            return "清理期间录音仍在进行；本机原件已恢复"
        }
        return null
    }

    /**
     * 正式目录可能已被暂存改名移走；同时检查正式路径和暂存中的 note.json，
     * 任一 revision 不再是任务修订都拒绝删除，避免把 verifyCloud 期间保存的新稿删掉。
     */
    private fun changedLocalNote(job: NoteUploadJob, staged: List<StagedCopy>): String? {
        if (notes.exists(job.noteId)) {
            val live = runCatching { notes.read(job.noteId) }.getOrNull()
                ?: return "清理期间本机笔记无法读取；本机原件已恢复"
            if (live.revision != job.revision) {
                return "清理期间本机笔记出现新修订 r${live.revision}；本机原件已恢复"
            }
        }
        val stagedNote = staged.firstOrNull { it.kind == CopyKind.Note } ?: return null
        val document = runCatching { notes.readStagedForCleanup(stagedNote.file) }.getOrNull()
            ?: return "清理期间暂存正文无法复核；本机原件已恢复"
        if (document.revision != job.revision) {
            return "清理期间本机笔记出现新修订 r${document.revision}；本机原件已恢复"
        }
        return null
    }

    private fun deleteLocalCopies(
        job: NoteUploadJob,
        snapshot: NoteUploadSnapshot,
        localNote: NoteDocument?,
    ): NoteUploadJob {
        val sharedRecordings = materials.recordingIdsReferencedElsewhere(job.versionId)
        val staged = mutableListOf<StagedCopy>()
        val measures = mutableMapOf<StagedCopy, CopyMeasure>()
        try {
            // 先暂存固定版本和录音，正文最后暂存/删除；任何一步失败时优先保住正文原件。
            materials.stageVersionForCleanup(job.versionId)?.let { stagedFile ->
                val copy = StagedCopy(stagedFile, CopyKind.Version, job.versionId)
                staged += copy
                measures[copy] = measure(stagedFile)
            }
            snapshot.recordings
                .filter { it.id !in sharedRecordings && it.id !in recordingProtection(job.noteId).activeSessionIds }
                .forEach { session ->
                    recordings.stageForCleanup(session.id)?.let { stagedFile ->
                        val copy = StagedCopy(stagedFile, CopyKind.Recording, session.id)
                        staged += copy
                        measures[copy] = measure(stagedFile)
                    }
                }
            if (localNote != null) {
                notes.stageForCleanup(job.noteId)?.let { stagedFile ->
                    val copy = StagedCopy(stagedFile, CopyKind.Note, job.noteId)
                    staged += copy
                    measures[copy] = measure(stagedFile)
                }
            }
            // 改名之后再做一次占用/冲突检查。发现变化就完整恢复，不赌竞态窗口。
            val blocker = remainderBlocker(job, snapshot.recordings.map { it.id }, staged) ?: run {
                val versionHeld = usage.firstHeld(listOf("version:${job.versionId}"))
                if (versionHeld != null) "清理期间固定版本被导出或处理；本机原件已恢复" else null
            }
            if (blocker != null) {
                val restoreIssues = restore(staged)
                return protect(job, blocker + restoreSuffix(restoreIssues))
            }
            val deletion = discardStaged(staged)
            val failure = deletion.failure
            if (failure != null) {
                val restoreIssues = restore(staged.drop(failure.index))
                val failedCopy = staged[failure.index]
                val versionReleased = staged.take(failure.index).any { it.kind == CopyKind.Version } ||
                    (failedCopy.kind == CopyKind.Version && failure.committed)
                val pendingRecordings = buildList {
                    if (failedCopy.kind == CopyKind.Recording) add(failedCopy.id)
                    addAll(staged.drop(failure.index + 1).filter { it.kind == CopyKind.Recording }.map { it.id })
                }
                val noteRemoved = staged.take(failure.index).any { it.kind == CopyKind.Note } ||
                    (failedCopy.kind == CopyKind.Note && failure.committed)
                val history = finishHistory(job, noteRemoved)
                val blobs = if (versionReleased) deleteVersionBlobs(job, snapshot) else BlobCleanupResult()
                return markFailed(
                    job,
                    "本机清理未完成：${failure.message}；已提交删除项不回滚，" +
                        "可回滚项已恢复${restoreSuffix(restoreIssues)}；可再次检查",
                    listOf(failure.message) + restoreIssues +
                        listOfNotNull(history.failure) + blobs.failures,
                    versionCopyReleased = versionReleased,
                    pendingRecordingIds = pendingRecordings,
                    pendingBlobHashes = blobs.failedHashes,
                    pendingHistoryDelete = history.pending,
                    deletedPaths = job.retention.deletedPaths +
                        deletion.deleted.sumOf { measures.getValue(it).files } + failure.deletedFiles,
                    releasedBytes = job.retention.releasedBytes +
                        deletion.deleted.sumOf { measures.getValue(it).bytes } + blobs.deletedBytes +
                        failure.deletedBytes,
                )
            }
            val noteRemoved = staged.any { it.kind == CopyKind.Note }
            val history = finishHistory(job, noteRemoved)
            val blobs = deleteVersionBlobs(job, snapshot)
            val failures = listOfNotNull(history.failure) + blobs.failures
            if (failures.isNotEmpty()) {
                return markFailed(
                    job,
                    "服务器已确认整版；本机固定副本已删除，但部分共享材料或编辑历史暂未清理；可再次检查",
                    failures,
                    versionCopyReleased = true,
                    pendingRecordingIds = emptyList(),
                    pendingBlobHashes = blobs.failedHashes,
                    pendingHistoryDelete = history.pending,
                    deletedPaths = job.retention.deletedPaths +
                        staged.sumOf { measures.getValue(it).files },
                    releasedBytes = job.retention.releasedBytes +
                        staged.sumOf { measures.getValue(it).bytes } + blobs.deletedBytes,
                )
            }
            committedStagingResidual(job)?.let { label -> return residualFailure(job, label) }
            return markCleaned(
                job,
                "服务器已确认整版；本机固定副本已清理",
                job.retention.deletedPaths + staged.sumOf { measures.getValue(it).files },
                job.retention.releasedBytes +
                    staged.sumOf { measures.getValue(it).bytes } + blobs.deletedBytes,
                emptyList(),
                cloudVerified = System.currentTimeMillis(),
            )
        } catch (error: CancellationException) {
            restore(staged)
            throw error
        } catch (error: Exception) {
            restore(staged)
            return fail(job, "本机清理失败：${error.message ?: error.javaClass.simpleName}；原件保留", retryable = true)
        }
    }

    private fun deleteVersionBlobs(job: NoteUploadJob, snapshot: NoteUploadSnapshot): BlobCleanupResult {
        return materials.deleteUnreferencedBlobsForVersion(
            job.versionId,
            snapshot.files.map { it.sha256 },
            deleteBlobFile,
        )
    }

    private fun deletePendingVersionBlobs(job: NoteUploadJob): BlobCleanupResult {
        if (job.retention.pendingBlobHashes.isEmpty()) return BlobCleanupResult()
        return materials.deleteUnreferencedBlobsForVersion(
            job.versionId,
            job.retention.pendingBlobHashes,
            deleteBlobFile,
        )
    }

    private data class HistoryCleanup(val failure: String?, val pending: Boolean)

    /** 只有正文已不再是完整本机副本时才删除编辑历史；失败保持可重试标记。 */
    private fun finishHistory(job: NoteUploadJob, noteRemoved: Boolean): HistoryCleanup {
        if (!noteRemoved && !job.retention.pendingHistoryDelete) return HistoryCleanup(null, false)
        val error = runCatching { deleteHistoryFile(job.noteId) }.exceptionOrNull()
            ?: return HistoryCleanup(null, false)
        return HistoryCleanup(
            "编辑历史暂未清理：${error.message ?: error.javaClass.simpleName}",
            pending = true,
        )
    }

    private data class DiscardFailure(
        val index: Int,
        val message: String,
        val committed: Boolean,
        val kind: CopyKind,
        val deletedFiles: Int = 0,
        val deletedBytes: Long = 0,
    )

    private data class DiscardAttempt(
        val failure: DiscardFailure?,
        val deleted: List<StagedCopy>,
    )

    /** 按暂存顺序删除；返回已完整删除的副本和第一个失败项。 */
    private fun discardStaged(staged: List<StagedCopy>): DiscardAttempt {
        val deleted = mutableListOf<StagedCopy>()
        staged.forEachIndexed { index, copy ->
            when (val outcome = discardStagedCopy(copy.file)) {
                NoteRetentionStaging.DiscardOutcome.Deleted -> deleted += copy
                is NoteRetentionStaging.DiscardOutcome.NotDeleted ->
                    return DiscardAttempt(
                        DiscardFailure(index, "${copyLabel(copy.kind)}删除未提交：${outcome.reason}", false, copy.kind),
                        deleted,
                    )
                is NoteRetentionStaging.DiscardOutcome.Incomplete ->
                    return DiscardAttempt(
                        DiscardFailure(
                            index,
                            "${copyLabel(copy.kind)}删除已提交但未完成：${outcome.reason}",
                            true,
                            copy.kind,
                            deletedFiles = outcome.deletedFiles,
                            deletedBytes = outcome.deletedBytes,
                        ),
                        deleted,
                    )
            }
        }
        return DiscardAttempt(null, deleted)
    }

    private data class CopyMeasure(val bytes: Long, val files: Int)

    private fun measure(root: File): CopyMeasure {
        var bytes = 0L
        var files = 0
        root.walkTopDown().forEach { file ->
            if (file.isFile) {
                files++
                bytes += runCatching { file.length() }.getOrDefault(0L)
            }
        }
        return CopyMeasure(bytes, files)
    }

    private data class CloudCheck(val matches: Boolean, val currentChanged: Boolean = false)

    private suspend fun verifyCloud(job: NoteUploadJob, snapshot: NoteUploadSnapshot): CloudCheck {
        val service = api ?: throw IOException("当前无法访问服务器")
        val response = service.getNoteMaterialVersion(job.versionId)
        val version = response.data
        if (response.code != 0 || version == null) throw IOException(response.message.ifBlank { "未确认" })
        return CloudCheck(
            matches = matchesCloud(job, snapshot, version),
            currentChanged = !version.upload.isCurrent || version.upload.currentVersionId != job.versionId,
        )
    }

    private suspend fun verifyCloudReceipt(job: NoteUploadJob): Boolean {
        val service = api ?: throw IOException("当前无法访问服务器")
        val response = service.getNoteMaterialVersion(job.versionId)
        val version = response.data
        if (response.code != 0 || version == null) throw IOException(response.message.ifBlank { "未确认" })
        return matchesReceipt(job, version)
    }

    private fun matchesReceipt(job: NoteUploadJob, version: NoteMaterialVersionDto): Boolean {
        val upload = version.upload
        val saved = job.serverUpload ?: return false
        if (upload.versionId != job.versionId || upload.noteId != job.noteId ||
            upload.baseVersionId != job.baseVersionId) return false
        if (materialDigest(version.inputJson) != job.inputSha256 ||
            materialDigest(version.manifestJson) != job.manifestSha256) return false
        if (upload.phase != "Uploaded" || upload.hasConflict ||
            !upload.isCurrent || upload.currentVersionId != job.versionId) return false
        if (upload.files.size != saved.files.size) return false
        return upload.files.zip(saved.files).all { (remote, prior) ->
            remote.index == prior.index && remote.path == prior.path && remote.kind == prior.kind &&
                remote.sha256 == prior.sha256 && remote.sizeBytes == prior.sizeBytes && remote.isComplete()
        }
    }

    private fun matchesCloud(job: NoteUploadJob, snapshot: NoteUploadSnapshot, version: NoteMaterialVersionDto): Boolean {
        val upload = version.upload
        if (upload.versionId != job.versionId || upload.noteId != job.noteId ||
            upload.baseVersionId != job.baseVersionId) return false
        if (materialDigest(version.inputJson) != job.inputSha256 ||
            materialDigest(version.manifestJson) != job.manifestSha256) return false
        if (upload.phase != "Uploaded" || upload.hasConflict ||
            !upload.isCurrent || upload.currentVersionId != job.versionId) return false
        if (upload.files.size != snapshot.files.size) return false
        return upload.files.indices.all { index ->
            val remote = upload.files[index]
            val local = snapshot.files[index]
            remote.index == index && remote.path == local.path && remote.kind == local.kind.name &&
                remote.sha256 == local.sha256 && remote.sizeBytes == local.sizeBytes && remote.isComplete()
        }
    }

    private fun peers(job: NoteUploadJob): List<NoteUploadJob> = jobs.jobs().filter {
        it.id != job.id && it.noteId == job.noteId &&
            it.serverIdentity == job.serverIdentity && it.ownerId == job.ownerId
    }

    /**
     * `.deleting` 已经提交删除，不能再当成可回滚原件；只要对应对象仍有残件，任何入口都
     * 不得把任务记成 `Cleaned`。恢复失败的具体对象和原因由仓库层写入任务。
     */
    private fun committedStagingResidual(job: NoteUploadJob): String? {
        if (notes.hasCommittedDeletionForCleanup(job.noteId)) return "正文"
        if (materials.hasCommittedDeletionForCleanup(job.versionId)) return "固定版本"
        if (job.retention.pendingRecordingIds.any { recordings.hasCommittedDeletionForCleanup(it) }) {
            return "录音"
        }
        return null
    }

    private fun residualFailure(job: NoteUploadJob, label: String): NoteUploadJob = fail(
        job,
        "已提交删除的${label}暂存副本仍有文件无法删除；不会恢复为完整原件；可再次检查",
    )

    private fun protect(job: NoteUploadJob, reason: String, crossDeviceBlocked: Boolean = false): NoteUploadJob =
        updateRetention(job, NoteRetentionState.Protected, reason, crossDeviceBlocked = crossDeviceBlocked)

    private fun fail(job: NoteUploadJob, reason: String, retryable: Boolean = true): NoteUploadJob =
        updateRetention(
            job,
            if (retryable) NoteRetentionState.Failed else NoteRetentionState.Protected,
            reason,
        )

    private fun markFailed(
        job: NoteUploadJob,
        reason: String,
        failures: List<String>,
        versionCopyReleased: Boolean = job.retention.versionCopyReleased,
        pendingRecordingIds: List<String> = job.retention.pendingRecordingIds,
        pendingBlobHashes: List<String> = job.retention.pendingBlobHashes,
        pendingHistoryDelete: Boolean = job.retention.pendingHistoryDelete,
        deletedPaths: Int = job.retention.deletedPaths,
        releasedBytes: Long = job.retention.releasedBytes,
    ): NoteUploadJob = updateRetention(
        job,
        NoteRetentionState.Failed,
        reason,
        deletedPaths = deletedPaths,
        releasedBytes = releasedBytes,
        failures = failures,
        versionCopyReleased = versionCopyReleased,
        pendingRecordingIds = pendingRecordingIds,
        pendingBlobHashes = pendingBlobHashes,
        pendingHistoryDelete = pendingHistoryDelete,
    )

    private fun markCleaned(
        job: NoteUploadJob,
        reason: String,
        deleted: Int,
        releasedBytes: Long,
        failures: List<String>,
        cloudVerified: Long? = null,
    ): NoteUploadJob = updateRetention(
        job,
        NoteRetentionState.Cleaned,
        reason,
        cloudVerified = cloudVerified,
        deletedPaths = deleted,
        releasedBytes = releasedBytes,
        failures = failures,
        versionCopyReleased = false,
        pendingRecordingIds = emptyList(),
        pendingBlobHashes = emptyList(),
        pendingHistoryDelete = false,
    )

    private fun updateRetention(
        job: NoteUploadJob,
        state: NoteRetentionState,
        reason: String,
        cloudVerified: Long? = job.retention.cloudVerifiedAtMillis,
        deletedPaths: Int = job.retention.deletedPaths,
        releasedBytes: Long = job.retention.releasedBytes,
        failures: List<String> = job.retention.failures,
        crossDeviceBlocked: Boolean = job.retention.crossDeviceResolutionBlocked,
        versionCopyReleased: Boolean = job.retention.versionCopyReleased,
        pendingRecordingIds: List<String> = job.retention.pendingRecordingIds,
        pendingBlobHashes: List<String> = job.retention.pendingBlobHashes,
        pendingHistoryDelete: Boolean = job.retention.pendingHistoryDelete,
    ): NoteUploadJob = jobs.update(job.id) {
        it.copy(
            retention = NoteRetentionInfo(
                state = state,
                reason = reason,
                attempts = (it.retention.attempts + 1).coerceAtMost(10_000),
                updatedAtMillis = System.currentTimeMillis(),
                cloudVerifiedAtMillis = cloudVerified,
                deletedPaths = deletedPaths,
                releasedBytes = releasedBytes,
                failures = failures.take(32),
                crossDeviceResolutionBlocked = crossDeviceBlocked,
                versionCopyReleased = versionCopyReleased,
                pendingRecordingIds = pendingRecordingIds.take(64),
                pendingBlobHashes = pendingBlobHashes.take(2_000),
                pendingHistoryDelete = pendingHistoryDelete,
            ),
        )
    }.also { updated ->
        val detail = "job=${updated.id} version=${updated.versionId} note=${updated.noteId} " +
            "state=$state attempts=${updated.retention.attempts} deleted=${updated.retention.deletedPaths} " +
            "bytes=${updated.retention.releasedBytes} reason=${reason.take(300)}"
        when (state) {
            NoteRetentionState.Cleaned -> Timber.i("Note retention cleaned $detail")
            NoteRetentionState.Protected -> Timber.i("Note retention protected $detail")
            NoteRetentionState.Failed -> Timber.w(
                "Note retention failed $detail failures=${failures.take(8).joinToString(" | ").take(800)}",
            )
            NoteRetentionState.Pending -> Unit
        }
    }

    private fun restore(staged: List<StagedCopy>): List<String> {
        val issues = mutableListOf<String>()
        staged.asReversed().forEach { copy ->
            val outcome = runCatching {
                when (copy.kind) {
                    CopyKind.Note -> notes.restoreStagedForCleanup(copy.file)
                    CopyKind.Version -> materials.restoreStagedForCleanup(copy.file)
                    CopyKind.Recording -> recordings.restoreStagedForCleanup(copy.file)
                }
            }.getOrElse { error ->
                NoteRetentionStaging.RestoreOutcome.Failed(error.message ?: error.javaClass.simpleName)
            }
            when (outcome) {
                NoteRetentionStaging.RestoreOutcome.Restored -> Unit
                NoteRetentionStaging.RestoreOutcome.NotRestorable ->
                    issues += "${copyLabel(copy.kind)}暂存已提交删除，未当作完整原件恢复"
                NoteRetentionStaging.RestoreOutcome.PreservedBoth ->
                    issues += "${copyLabel(copy.kind)}同名稿已存在，两份均已保留"
                is NoteRetentionStaging.RestoreOutcome.Failed ->
                    issues += "${copyLabel(copy.kind)}恢复失败：${outcome.reason}"
            }
        }
        return issues
    }

    private fun restoreSuffix(issues: List<String>): String =
        if (issues.isEmpty()) "" else "；${issues.take(3).joinToString("；")}"

    private fun copyLabel(kind: CopyKind): String = when (kind) {
        CopyKind.Note -> "正文"
        CopyKind.Version -> "固定版本"
        CopyKind.Recording -> "录音"
    }

    private enum class CopyKind { Note, Version, Recording }
    private data class StagedCopy(val file: File, val kind: CopyKind, val id: String)

    private companion object {
        val activeUploadPhases = setOf(
            NoteUploadPhase.Queued,
            NoteUploadPhase.Uploading,
            NoteUploadPhase.WaitingForNetwork,
            NoteUploadPhase.Paused,
            NoteUploadPhase.NeedsLogin,
            NoteUploadPhase.Failed,
        )
    }
}
