package com.pim.app.notes

import com.pim.app.recording.RecordingSession
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.network.BoundUploadSession
import java.util.Locale

/**
 * One list-card status. It is derived only from local fixed material and the
 * already owner/server-scoped task caches; it never starts or retries work.
 */
internal data class NoteLibraryStatus(
    val upload: String,
    val transcription: String,
    val organization: String,
) {
    val accessibilityLabel: String
        get() = "上传$upload，转写$transcription，整理$organization"
}

internal data class NoteLibraryStatusInputReadiness(
    val ready: Boolean,
    val message: String? = null,
    val failed: Boolean = false,
)

internal fun noteLibraryStatusInputReadiness(
    uploads: NoteUploadsState,
    materials: NoteMaterialsState,
): NoteLibraryStatusInputReadiness = when {
    uploads.loadFailed && materials.loadFailed -> NoteLibraryStatusInputReadiness(
        ready = false,
        message = "上传记录与本机固定材料读取失败，逐篇处理状态暂不可用。",
        failed = true,
    )
    uploads.loadFailed -> NoteLibraryStatusInputReadiness(
        ready = false,
        message = "上传记录读取失败，逐篇处理状态暂不可用。",
        failed = true,
    )
    materials.loadFailed -> NoteLibraryStatusInputReadiness(
        ready = false,
        message = "本机固定材料读取失败，逐篇处理状态暂不可用。",
        failed = true,
    )
    !uploads.loaded && !materials.loaded -> NoteLibraryStatusInputReadiness(
        ready = false,
        message = "正在读取上传记录与本机固定材料…",
    )
    !uploads.loaded -> NoteLibraryStatusInputReadiness(
        ready = false,
        message = "正在读取上传记录…",
    )
    !materials.loaded -> NoteLibraryStatusInputReadiness(
        ready = false,
        message = "正在读取本机固定材料…",
    )
    else -> NoteLibraryStatusInputReadiness(ready = true)
}

/**
 * The newest local material belongs to one exact owner/server binding. When the
 * task cache has no record for that version, the status is explicit rather than
 * claiming that nothing was ever uploaded.
 */
internal fun noteLibraryStatus(
    job: NoteUploadJob?,
    material: NoteMaterialEntry?,
    asr: NoteAsrTaskRecord?,
    artifact: NoteArtifactTaskRecord?,
    targetBinding: BoundUploadSession?,
    server: NoteProcessingEntry?,
): NoteLibraryStatus {
    val jobBoundElsewhere = noteLibraryJobBoundElsewhere(job, targetBinding)
    val upload = when {
        jobBoundElsewhere -> "需原账号"
        job == null && material != null -> "待上传"
        else -> noteLibraryUploadLabel(job)
    }
    val serverAsrLabel = when {
        jobBoundElsewhere -> "需原账号"
        server?.status != null -> noteLibraryChainLabel(server.status.asr.state)
        server?.syncing == true -> "读取中"
        server?.problem != null -> "未读取"
        else -> null
    }
    val asrLabel = when {
        serverAsrLabel != null -> serverAsrLabel
        asr == null -> null
        targetBinding == null -> "需登录查看"
        asr.binding != targetBinding -> "需原账号"
        else -> asr.libraryLabel()
    }
    val serverArtifactLabel = when {
        jobBoundElsewhere -> "需原账号"
        server?.status != null -> noteLibraryChainLabel(server.status.derived.state)
        server?.syncing == true -> "读取中"
        server?.problem != null -> "未读取"
        else -> null
    }
    val artifactLabel = when {
        serverArtifactLabel != null -> serverArtifactLabel
        artifact == null -> null
        targetBinding == null -> "需登录查看"
        artifact.binding != targetBinding -> "需原账号"
        else -> artifact.libraryLabel()
    }
    return NoteLibraryStatus(
        upload = upload,
        transcription = asrLabel ?: "未发起",
        organization = artifactLabel ?: "未发起",
    )
}

internal fun NoteLibraryStatus.summaryLine(): String =
    "上传$upload · 转写$transcription · 整理$organization"

internal fun noteLibraryJobBoundElsewhere(
    job: NoteUploadJob?,
    targetBinding: BoundUploadSession?,
): Boolean = job != null && targetBinding != null &&
    BoundUploadSession(job.serverIdentity, job.ownerId) != targetBinding

internal fun noteLibraryJobMatchesTarget(
    job: NoteUploadJob?,
    target: NoteUploadTarget?,
): Boolean = job != null && target != null &&
    BoundUploadSession(job.serverIdentity, job.ownerId) == target.binding

internal fun noteLibraryJobHasServerVersion(job: NoteUploadJob?): Boolean =
    job != null && (job.phase == NoteUploadPhase.Uploaded || job.phase == NoteUploadPhase.Conflict)

internal fun noteLibraryUploadLabel(job: NoteUploadJob?): String = when (job?.phase) {
    null -> "未发起"
    NoteUploadPhase.Queued -> "等待上传"
    NoteUploadPhase.Uploading -> "上传中"
    NoteUploadPhase.WaitingForNetwork -> "等待网络"
    NoteUploadPhase.Paused -> "已暂停"
    NoteUploadPhase.NeedsLogin -> "需重新登录"
    NoteUploadPhase.Failed -> "上传失败"
    NoteUploadPhase.Uploaded -> "已上传"
    NoteUploadPhase.Conflict -> "有冲突"
}

internal fun noteLibraryChainLabel(state: NoteProcessingChainState): String = when (state) {
    NoteProcessingChainState.NOTAPPLICABLE -> "未发起"
    NoteProcessingChainState.WAITINGFORMATERIAL -> "等待材料"
    NoteProcessingChainState.WAITINGFORASR -> "等待转写"
    NoteProcessingChainState.PENDINGSTART -> "等待开始"
    NoteProcessingChainState.QUEUED -> "已排队"
    NoteProcessingChainState.RUNNING -> "处理中"
    NoteProcessingChainState.SUCCEEDED -> "已完成"
    NoteProcessingChainState.NEEDSATTENTION -> "需核对"
    NoteProcessingChainState.STOPPED -> "已停止"
}

internal fun NoteAsrTaskRecord.libraryLabel(): String = when (
    statusView(NoteUploadTarget(binding = binding, name = ownerName)).status
) {
    NoteAsrStatus.Succeeded -> "已完成"
    NoteAsrStatus.Running -> "转写中"
    NoteAsrStatus.Queued -> "已排队"
    NoteAsrStatus.Prepared -> "待发送"
    NoteAsrStatus.VerificationPending -> "待核对"
    NoteAsrStatus.BindingUnavailable -> "需原账号"
    NoteAsrStatus.NeedsAttention -> "需核对"
    NoteAsrStatus.Stopped -> "已停止"
    NoteAsrStatus.Unknown -> "状态未知"
}

internal fun NoteArtifactTaskRecord.libraryLabel(): String = when {
    remote?.completeRecordArtifactId != null && remote.analysisArtifactId != null -> "已完成"
    remote?.phase == "Running" -> "整理中"
    remote?.phase == "Queued" -> "已排队"
    remote?.phase == "Blocked" -> "受阻断"
    localPhase == NoteArtifactIntentPhase.NeedsLogin -> "需原账号"
    remote == null && localPhase == NoteArtifactIntentPhase.VerificationPending -> "待核对"
    remote == null && localPhase == NoteArtifactIntentPhase.Prepared -> "待发送"
    remote == null -> "状态未知"
    else -> "需核对"
}

/** Total playable local audio for one note; active sessions are included. */
internal fun noteRecordingDurationMillis(sessions: List<RecordingSession>): Long =
    sessions.sumOf { it.durationMillis.coerceAtLeast(0L) }

internal fun libraryDuration(millis: Long): String {
    val totalSeconds = millis.coerceAtLeast(0L) / 1000
    val hours = totalSeconds / 3600
    val minutes = totalSeconds / 60 % 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
}
