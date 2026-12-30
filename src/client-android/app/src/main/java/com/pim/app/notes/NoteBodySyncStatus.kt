package com.pim.app.notes

import androidx.work.NetworkType
import com.pim.core.network.BoundUploadSession

/**
 * The server has no body-sync field. A note body can only be called synced from a
 * complete upload receipt that also names this exact version as the note's current
 * pointer (`phase=Uploaded`, `isCurrent=true`, `currentVersionId=versionId`).
 * A local save or a receipt for an older revision never satisfies that test.
 */
internal enum class NoteBodySyncState {
    Synced,
    InProgress,
    OfflinePending,
    PendingLocalEdit,
    Paused,
    NeedsLogin,
    NeedsRetry,
    Conflict,
    LocalOnly,
    BoundElsewhere,
    Unknown,
}

internal data class NoteBodySyncStatus(
    val state: NoteBodySyncState,
    val label: String,
    val tone: NoteUploadNoticeTone,
    val revision: Long,
    val detail: String? = null,
    val jobId: String? = null,
    val versionId: String? = null,
) {
    val canOpenUploads: Boolean get() = state != NoteBodySyncState.Synced && state != NoteBodySyncState.Unknown

    /** These states can explicitly resume the same durable job without creating a new version. */
    val canRetrySameVersion: Boolean
        get() = jobId != null && state in setOf(
            NoteBodySyncState.OfflinePending,
            NoteBodySyncState.Paused,
            NoteBodySyncState.NeedsLogin,
            NoteBodySyncState.NeedsRetry,
        )
}

internal fun noteBodySyncLabel(state: NoteBodySyncState): String = when (state) {
    NoteBodySyncState.Synced -> "正文已同步"
    NoteBodySyncState.InProgress -> "正在同步正文"
    NoteBodySyncState.OfflinePending -> "离线待同步"
    NoteBodySyncState.PendingLocalEdit -> "正文待同步"
    NoteBodySyncState.Paused -> "同步已暂停"
    NoteBodySyncState.NeedsLogin -> "同步需原账号登录"
    NoteBodySyncState.NeedsRetry -> "同步需重试"
    NoteBodySyncState.Conflict -> "同步冲突 · 需核对版本"
    NoteBodySyncState.LocalOnly -> "仅存本机"
    NoteBodySyncState.BoundElsewhere -> "上传记录属于其他账号或服务器"
    NoteBodySyncState.Unknown -> "同步状态未知"
}

internal fun noteBodySyncTone(state: NoteBodySyncState): NoteUploadNoticeTone = when (state) {
    NoteBodySyncState.Synced -> NoteUploadNoticeTone.Success
    NoteBodySyncState.NeedsRetry, NoteBodySyncState.Conflict -> NoteUploadNoticeTone.Error
    NoteBodySyncState.NeedsLogin, NoteBodySyncState.BoundElsewhere -> NoteUploadNoticeTone.Warning
    else -> NoteUploadNoticeTone.Info
}

/**
 * Whether this job is a complete, current confirmation of its frozen version.
 * `isCurrent` alone is not enough: the server's current pointer must be this
 * version, and the local record must still be in the completed phase.
 */
internal fun NoteUploadJob.confirmsServerCurrentVersion(): Boolean {
    val receipt = serverUpload ?: return false
    return phase == NoteUploadPhase.Uploaded &&
        !receipt.hasConflict &&
        receipt.phase == "Uploaded" &&
        receipt.isCurrent &&
        receipt.currentVersionId == versionId &&
        receipt.versionId == versionId &&
        receipt.noteId == noteId &&
        receipt.files.isNotEmpty() &&
        receipt.files.all { it.isComplete() } &&
        uploadedBytes == totalBytes
}

private fun bodySyncStatus(
    state: NoteBodySyncState,
    revision: Long,
    detail: String? = null,
    job: NoteUploadJob? = null,
): NoteBodySyncStatus = NoteBodySyncStatus(
    state = state,
    label = noteBodySyncLabel(state),
    tone = noteBodySyncTone(state),
    revision = revision,
    detail = detail,
    jobId = job?.id,
    versionId = job?.versionId,
)

/**
 * Maps the current local note body to the latest upload intent for the same
 * note, revision and account/server binding. A late receipt for rN cannot
 * describe rN+1, and another account's job cannot describe this binding.
 */
internal fun noteBodySyncStatus(
    jobs: List<NoteUploadJob>,
    noteId: String,
    revision: Long,
    target: NoteUploadTarget?,
    localDraftPending: Boolean = false,
    jobsLoaded: Boolean = true,
    loadFailed: Boolean = false,
    deviceOffline: Boolean = false,
): NoteBodySyncStatus {
    val binding = target?.binding
        ?: return bodySyncStatus(
            NoteBodySyncState.Unknown,
            revision,
            detail = "登录原账号和服务器后才能核对正文同步",
        )
    if (loadFailed) {
        return bodySyncStatus(
            NoteBodySyncState.Unknown,
            revision,
            detail = "上传记录读取失败，无法确认当前正文是否已同步",
        )
    }
    if (!jobsLoaded) {
        return bodySyncStatus(
            NoteBodySyncState.Unknown,
            revision,
            detail = "正在读取上传记录，暂不能确认正文同步",
        )
    }
    val offline = deviceOffline && noteUploadNetworkType(binding.serverIdentity) == NetworkType.CONNECTED
    val scoped = jobs.filter { job ->
        job.noteId == noteId && BoundUploadSession(job.serverIdentity, job.ownerId) == binding
    }
    val current = latestUploadJobForNote(scoped.filter { it.revision == revision }, noteId)
    if (localDraftPending) {
        return bodySyncStatus(
            if (offline) NoteBodySyncState.OfflinePending else NoteBodySyncState.PendingLocalEdit,
            revision,
            detail = "当前编辑尚未保存到本机，不能视为已同步",
            job = current,
        )
    }
    if (current == null) {
        if (scoped.isNotEmpty()) {
            val olderConfirmed = scoped.any { it.revision < revision && it.confirmsServerCurrentVersion() }
            return bodySyncStatus(
                if (offline) NoteBodySyncState.OfflinePending else NoteBodySyncState.PendingLocalEdit,
                revision,
                detail = if (olderConfirmed) {
                    "服务器确认的是较早的冻结版本；本机 r$revision 尚未上传"
                } else {
                    "本机 r$revision 尚未上传"
                },
            )
        }
        if (jobs.any { it.noteId == noteId }) {
            return bodySyncStatus(
                NoteBodySyncState.BoundElsewhere,
                revision,
                detail = "上传记录属于其他账号或服务器；请切回原目标核对",
            )
        }
        return bodySyncStatus(
            NoteBodySyncState.LocalOnly,
            revision,
            detail = "此账号和服务器尚无该篇正文的上传记录",
        )
    }
    if (current.confirmsServerCurrentVersion()) {
        if (offline) return bodySyncStatus(
            NoteBodySyncState.Unknown,
            revision,
            detail = "设备已断网，暂不能核对云端当前版本",
        )
        return bodySyncStatus(NoteBodySyncState.Synced, revision, job = current)
    }
    val receipt = current.serverUpload
    return when (current.phase) {
        NoteUploadPhase.Conflict -> bodySyncStatus(
            NoteBodySyncState.Conflict,
            revision,
            detail = current.problem ?: "服务器保留了另一版本，请核对后选择",
            job = current,
        )
        NoteUploadPhase.Failed -> bodySyncStatus(
            NoteBodySyncState.NeedsRetry,
            revision,
            detail = current.problem ?: "上次同步未完成，请重试",
            job = current,
        )
        NoteUploadPhase.NeedsLogin -> bodySyncStatus(
            NoteBodySyncState.NeedsLogin,
            revision,
            detail = current.problem ?: "请登录原账号后继续",
            job = current,
        )
        NoteUploadPhase.Paused -> bodySyncStatus(
            NoteBodySyncState.Paused,
            revision,
            detail = current.problem ?: "同步已暂停，请核对后继续",
            job = current,
        )
        NoteUploadPhase.WaitingForNetwork -> bodySyncStatus(
            if (offline) NoteBodySyncState.OfflinePending else NoteBodySyncState.NeedsRetry,
            revision,
            detail = current.problem ?: "等待网络恢复后继续上传",
            job = current,
        )
        NoteUploadPhase.Queued, NoteUploadPhase.Uploading -> bodySyncStatus(
            if (offline) NoteBodySyncState.OfflinePending else NoteBodySyncState.InProgress,
            revision,
            job = current,
        )
        NoteUploadPhase.Uploaded -> bodySyncStatus(
            NoteBodySyncState.NeedsRetry,
            revision,
            detail = when {
                receipt == null -> "服务器整版回执尚未核对"
                receipt.phase != "Uploaded" -> "服务器尚未确认整版；请重新核对回执"
                !receipt.isCurrent || receipt.currentVersionId != current.versionId ->
                    "服务器已接收该版本，但当前指针不是该版本"
                else -> "服务器回执不完整，请重新核对"
            },
            job = current,
        )
    }
}
