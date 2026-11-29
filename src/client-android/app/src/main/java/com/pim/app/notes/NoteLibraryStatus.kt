package com.pim.app.notes

import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingState
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.network.BoundUploadSession
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A02 library projection. Every field is derived from the local document, the
 * exact fixed material version bound to the current owner/server, and the
 * already owner-scoped task caches. It never treats a global queue status as a
 * per-note status and never invents a server "last modified" timestamp.
 */
internal enum class NoteLibraryUploadState {
    NotStarted,
    Waiting,
    Uploading,
    Paused,
    NeedsNetwork,
    NeedsLogin,
    Failed,
    Cancelled,
    Uploaded,
    Conflict,
    OtherOwner,
}

internal enum class NoteLibraryProcessingState {
    NotStarted,
    Loading,
    WaitingMaterial,
    WaitingAsr,
    Queued,
    Running,
    Succeeded,
    NeedsAttention,
    Stopped,
    Unread,
    NeedsLogin,
    NeedsOriginalOwner,
}

internal data class NoteLibraryStatus(
    val upload: NoteLibraryUploadState,
    val transcription: NoteLibraryProcessingState,
    val organization: NoteLibraryProcessingState,
    val uploadingVersionId: String? = null,
    val localTranscriptionLabel: String? = null,
    val localOrganizationLabel: String? = null,
) {
    val accessibleSummary: String
        get() = buildString {
            append("上传${upload.label}，转写${transcription.label}，整理${organization.label}")
            localTranscriptionLabel?.let { append("；本机转写$it") }
            localOrganizationLabel?.let { append("；本机整理$it") }
        }
}

internal data class NoteLibraryInputState(
    val uploadsLoaded: Boolean,
    val materialsLoaded: Boolean,
    val uploadsFailed: Boolean,
    val materialsFailed: Boolean,
) {
    val ready: Boolean get() = uploadsLoaded && materialsLoaded && !uploadsFailed && !materialsFailed

    val message: String?
        get() = when {
            uploadsFailed && materialsFailed -> "上传记录与本机固定材料读取失败，逐篇处理状态暂不可用。"
            uploadsFailed -> "上传记录读取失败，逐篇处理状态暂不可用。"
            materialsFailed -> "本机固定材料读取失败，逐篇处理状态暂不可用。"
            !uploadsLoaded && !materialsLoaded -> "正在读取上传记录与本机固定材料…"
            !uploadsLoaded -> "正在读取上传记录…"
            !materialsLoaded -> "正在读取本机固定材料…"
            else -> null
        }
}

internal fun noteLibraryInputState(
    uploads: NoteUploadsState,
    materials: NoteMaterialsState,
): NoteLibraryInputState = NoteLibraryInputState(
    uploadsLoaded = uploads.loaded,
    materialsLoaded = materials.loaded,
    uploadsFailed = uploads.loadFailed,
    materialsFailed = materials.loadFailed,
)

/**
 * The newest fixed version for a note. Old data may not carry a timestamp, so
 * the deterministic version id breaks ties instead of guessing from queue time.
 */
internal fun latestLibraryMaterial(entries: List<NoteMaterialEntry>, noteId: String): NoteMaterialEntry? =
    entries.filter { it.noteId == noteId }.maxWithOrNull(
        compareBy<NoteMaterialEntry> { it.createdAtMillis ?: Long.MIN_VALUE }.thenBy { it.id },
    )

/**
 * Only the upload task for the version shown on the card is relevant. An old
 * failed revision must not keep a newer, successfully uploaded card red.
 */
internal fun latestLibraryUpload(
    jobs: List<NoteUploadJob>,
    noteId: String,
    versionId: String?,
): NoteUploadJob? = jobs
    .filter { it.noteId == noteId && (versionId == null || it.versionId == versionId) }
    .maxWithOrNull(
        compareBy<NoteUploadJob> { it.createdAtMillis }
            .thenBy { noteLibraryUploadRank(it.phase) }
            .thenBy { it.id },
    )

private fun noteLibraryUploadRank(phase: NoteUploadPhase): Int = when (phase) {
    NoteUploadPhase.Conflict -> 8
    NoteUploadPhase.Failed -> 7
    NoteUploadPhase.Cancelled -> 6
    NoteUploadPhase.NeedsLogin -> 5
    NoteUploadPhase.Paused -> 4
    NoteUploadPhase.WaitingForNetwork -> 3
    NoteUploadPhase.Uploading -> 2
    NoteUploadPhase.Queued -> 1
    NoteUploadPhase.Uploaded -> 0
}

internal fun noteLibraryUploadState(
    job: NoteUploadJob?,
    material: NoteMaterialEntry?,
    target: BoundUploadSession?,
): NoteLibraryUploadState = when {
    job == null -> NoteLibraryUploadState.NotStarted
    target == null -> when (job.phase) {
        NoteUploadPhase.Queued -> NoteLibraryUploadState.Waiting
        NoteUploadPhase.WaitingForNetwork -> NoteLibraryUploadState.NeedsNetwork
        NoteUploadPhase.Uploading -> NoteLibraryUploadState.Uploading
        NoteUploadPhase.Paused -> NoteLibraryUploadState.Paused
        NoteUploadPhase.NeedsLogin -> NoteLibraryUploadState.NeedsLogin
        NoteUploadPhase.Failed -> NoteLibraryUploadState.Failed
        NoteUploadPhase.Cancelled -> NoteLibraryUploadState.Cancelled
        NoteUploadPhase.Uploaded -> NoteLibraryUploadState.Uploaded
        NoteUploadPhase.Conflict -> NoteLibraryUploadState.Conflict
    }
    target != null && BoundUploadSession(job.serverIdentity, job.ownerId) != target ->
        NoteLibraryUploadState.OtherOwner
    else -> when (job.phase) {
        NoteUploadPhase.Queued -> NoteLibraryUploadState.Waiting
        NoteUploadPhase.WaitingForNetwork -> NoteLibraryUploadState.NeedsNetwork
        NoteUploadPhase.Uploading -> NoteLibraryUploadState.Uploading
        NoteUploadPhase.Paused -> NoteLibraryUploadState.Paused
        NoteUploadPhase.NeedsLogin -> NoteLibraryUploadState.NeedsLogin
        NoteUploadPhase.Failed -> NoteLibraryUploadState.Failed
        NoteUploadPhase.Cancelled -> NoteLibraryUploadState.Cancelled
        NoteUploadPhase.Uploaded -> NoteLibraryUploadState.Uploaded
        NoteUploadPhase.Conflict -> NoteLibraryUploadState.Conflict
    }
}

internal fun noteLibraryJobHasServerVersion(job: NoteUploadJob): Boolean =
    job.phase == NoteUploadPhase.Uploaded || job.phase == NoteUploadPhase.Conflict

private fun noteLibraryJobMatchesTarget(job: NoteUploadJob?, target: NoteUploadTarget?): Boolean =
    job != null && target != null &&
        BoundUploadSession(job.serverIdentity, job.ownerId) == target.binding

internal fun noteLibraryJobHasVersion(job: NoteUploadJob?): Boolean = job != null && job.phase == NoteUploadPhase.Uploaded

internal fun noteLibraryServerQueryReady(job: NoteUploadJob?, target: NoteUploadTarget?): Boolean =
    noteLibraryJobMatchesTarget(job, target) && noteLibraryJobHasServerVersion(checkNotNull(job))

/**
 * Server processing is only meaningful for the exact uploaded version and the
 * same owner/server. Every other branch is explicit instead of "未发起".
 */
internal fun noteLibraryProcessingStates(
    job: NoteUploadJob?,
    material: NoteMaterialEntry?,
    target: BoundUploadSession?,
    server: NoteProcessingEntry?,
): Pair<NoteLibraryProcessingState, NoteLibraryProcessingState> {
    val upload = noteLibraryUploadState(job, material, target)
    val blocked = when (upload) {
        NoteLibraryUploadState.NeedsLogin -> NoteLibraryProcessingState.NeedsLogin to NoteLibraryProcessingState.NeedsLogin
        NoteLibraryUploadState.OtherOwner -> NoteLibraryProcessingState.NeedsOriginalOwner to NoteLibraryProcessingState.NeedsOriginalOwner
        NoteLibraryUploadState.NotStarted -> NoteLibraryProcessingState.NotStarted to NoteLibraryProcessingState.NotStarted
        NoteLibraryUploadState.Waiting,
        NoteLibraryUploadState.NeedsNetwork,
        NoteLibraryUploadState.Uploading,
        NoteLibraryUploadState.Paused,
        NoteLibraryUploadState.Failed,
        NoteLibraryUploadState.Cancelled,
        NoteLibraryUploadState.Conflict,
        -> NoteLibraryProcessingState.WaitingMaterial to NoteLibraryProcessingState.WaitingMaterial
        NoteLibraryUploadState.Uploaded -> null
    }
    if (blocked != null) return blocked
    if (target == null) return NoteLibraryProcessingState.NeedsLogin to NoteLibraryProcessingState.NeedsLogin
    if (server == null) return NoteLibraryProcessingState.Loading to NoteLibraryProcessingState.Loading
    val status = server.status ?: return if (server.problem != null) {
        NoteLibraryProcessingState.Unread to NoteLibraryProcessingState.Unread
    } else {
        NoteLibraryProcessingState.Loading to NoteLibraryProcessingState.Loading
    }
    return noteLibraryChainState(status.asr.state) to noteLibraryChainState(status.derived.state)
}

internal fun noteLibraryChainState(state: NoteProcessingChainState): NoteLibraryProcessingState = when (state) {
    NoteProcessingChainState.NOTAPPLICABLE -> NoteLibraryProcessingState.NotStarted
    NoteProcessingChainState.WAITINGFORMATERIAL -> NoteLibraryProcessingState.WaitingMaterial
    NoteProcessingChainState.WAITINGFORASR -> NoteLibraryProcessingState.WaitingAsr
    NoteProcessingChainState.PENDINGSTART -> NoteLibraryProcessingState.NotStarted
    NoteProcessingChainState.QUEUED -> NoteLibraryProcessingState.Queued
    NoteProcessingChainState.RUNNING -> NoteLibraryProcessingState.Running
    NoteProcessingChainState.SUCCEEDED -> NoteLibraryProcessingState.Succeeded
    NoteProcessingChainState.NEEDSATTENTION -> NoteLibraryProcessingState.NeedsAttention
    NoteProcessingChainState.STOPPED -> NoteLibraryProcessingState.Stopped
}

internal fun buildNoteLibraryStatus(
    job: NoteUploadJob?,
    material: NoteMaterialEntry?,
    target: BoundUploadSession?,
    server: NoteProcessingEntry?,
    localAsr: String? = null,
    localArtifact: String? = null,
): NoteLibraryStatus {
    val upload = noteLibraryUploadState(job, material, target)
    val (asr, derived) = noteLibraryProcessingStates(job, material, target, server)
    return NoteLibraryStatus(
        upload = upload,
        transcription = asr,
        organization = derived,
        uploadingVersionId = job?.versionId,
        localTranscriptionLabel = localAsr,
        localOrganizationLabel = localArtifact,
    )
}

internal val NoteLibraryUploadState.label: String
    get() = when (this) {
        NoteLibraryUploadState.NotStarted -> "待上传"
        NoteLibraryUploadState.Waiting -> "等待上传"
        NoteLibraryUploadState.Uploading -> "上传中"
        NoteLibraryUploadState.Paused -> "已暂停"
        NoteLibraryUploadState.NeedsNetwork -> "等待网络"
        NoteLibraryUploadState.NeedsLogin -> "需重新登录"
        NoteLibraryUploadState.Failed -> "上传失败"
        NoteLibraryUploadState.Cancelled -> "已取消"
        NoteLibraryUploadState.Uploaded -> "已上传"
        NoteLibraryUploadState.Conflict -> "有冲突"
        NoteLibraryUploadState.OtherOwner -> "需原账号"
    }

internal val NoteLibraryProcessingState.label: String
    get() = when (this) {
        NoteLibraryProcessingState.NotStarted -> "未发起"
        NoteLibraryProcessingState.Loading -> "读取中"
        NoteLibraryProcessingState.WaitingMaterial -> "等待材料"
        NoteLibraryProcessingState.WaitingAsr -> "等待转写"
        NoteLibraryProcessingState.Queued -> "已排队"
        NoteLibraryProcessingState.Running -> "处理中"
        NoteLibraryProcessingState.Succeeded -> "已完成"
        NoteLibraryProcessingState.NeedsAttention -> "需核对"
        NoteLibraryProcessingState.Stopped -> "已停止"
        NoteLibraryProcessingState.Unread -> "未读取"
        NoteLibraryProcessingState.NeedsLogin -> "需登录"
        NoteLibraryProcessingState.NeedsOriginalOwner -> "需原账号"
    }

internal fun NoteLibraryStatus.actionLabel(): String? = when (upload) {
    NoteLibraryUploadState.Failed, NoteLibraryUploadState.Paused,
    NoteLibraryUploadState.Cancelled, NoteLibraryUploadState.NeedsLogin,
    NoteLibraryUploadState.OtherOwner -> "查看上传记录"
    NoteLibraryUploadState.Conflict -> "核对冲突版本"
    NoteLibraryUploadState.Uploading, NoteLibraryUploadState.Waiting,
    NoteLibraryUploadState.NeedsNetwork -> "查看上传进度"
    NoteLibraryUploadState.NotStarted, NoteLibraryUploadState.Uploaded -> null
}

internal val NoteLibraryUploadState.canRetry: Boolean
    get() = this == NoteLibraryUploadState.Failed ||
        this == NoteLibraryUploadState.Paused ||
        this == NoteLibraryUploadState.Cancelled

internal val NoteLibraryUploadState.canCancel: Boolean
    get() = this == NoteLibraryUploadState.Waiting ||
        this == NoteLibraryUploadState.Uploading ||
        this == NoteLibraryUploadState.NeedsNetwork ||
        this == NoteLibraryUploadState.Paused ||
        this == NoteLibraryUploadState.NeedsLogin ||
        this == NoteLibraryUploadState.Failed

internal fun noteLibraryLocalAsrLabel(task: NoteAsrTaskRecord?, target: NoteUploadTarget?): String? =
    task?.let {
        when {
            target == null -> "离线缓存"
            !it.isBoundTo(target) -> "原账号不可访问"
            else -> it.statusView(target).label
        }
    }

internal fun noteLibraryLocalArtifactLabel(task: NoteArtifactTaskRecord?, target: NoteUploadTarget?): String? =
    task?.let {
        if (target == null) "离线缓存"
        else if (it.binding != target.binding) "原账号不可访问"
        else it.remote?.phase?.let(::noteLibraryArtifactPhaseLabel) ?: when (it.localPhase) {
            NoteArtifactIntentPhase.Prepared -> "已准备"
            NoteArtifactIntentPhase.Submitting -> "提交中"
            NoteArtifactIntentPhase.VerificationPending -> "回执待核对"
            NoteArtifactIntentPhase.Accepted -> "已提交"
            NoteArtifactIntentPhase.NeedsLogin -> "需登录"
            NoteArtifactIntentPhase.Unavailable -> "不可用"
            NoteArtifactIntentPhase.Rejected -> "未接受"
        }
    }

private fun noteLibraryArtifactPhaseLabel(phase: String): String = when (phase) {
    "Queued" -> "已排队"
    "Running" -> "处理中"
    "Succeeded" -> "已完成"
    "NeedsAttention" -> "需核对"
    "Stopped" -> "已停止"
    else -> phase
}

/**
 * Cancellation is a separate terminal state, not a retryable failure: the
 * server-side unfinished version is gone while the local fixed material stays.
 * Uploaded and conflicted versions must be resolved by the explicit chooser.
 */
internal val noteUploadCancellablePhases = setOf(
    NoteUploadPhase.Queued,
    NoteUploadPhase.Uploading,
    NoteUploadPhase.WaitingForNetwork,
    NoteUploadPhase.Paused,
    NoteUploadPhase.NeedsLogin,
    NoteUploadPhase.Failed,
)

/**
 * List time is the local note's own modification marker. It is deliberately not
 * a server "last modified" value: the stable list DTO does not expose one.
 */
internal fun noteLibraryTimestampLabel(millis: Long): String =
    SimpleDateFormat("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE).format(Date(millis))

internal fun noteLibraryDurationLabel(millis: Long): String {
    val seconds = millis.coerceAtLeast(0L) / 1000
    val hours = seconds / 3600
    val minutes = seconds / 60 % 60
    val rest = seconds % 60
    return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, rest)
    else String.format(Locale.ROOT, "%02d:%02d", minutes, rest)
}

internal data class NoteLibraryRecordingStats(
    val durationMillis: Long,
    val recordingCount: Int,
    val segmentCount: Int,
)

internal fun NoteLibraryRecordingStats.summaryLabel(): String =
    "累计录音 ${noteLibraryDurationLabel(durationMillis)} · ${recordingCount} 次 · ${segmentCount} 段"

/**
 * Includes the active session and archived sessions for this note. Damaged
 * sessions are listed by count but their unknown bytes never become "0:00".
 */
internal fun noteLibraryRecordingStats(
    material: NoteMaterialEntry?,
    recording: RecordingState,
    noteId: String,
): NoteLibraryRecordingStats {
    val sessions = recordingSessions(material, recording, noteId)
    val readable = sessions.filter {
        it.problem != RecordingProblem.Damaged && it.problem != RecordingProblem.Storage
    }
    return NoteLibraryRecordingStats(
        durationMillis = readable.sumOf { it.durationMillis.coerceAtLeast(0L) },
        recordingCount = readable.size,
        segmentCount = readable.sumOf { session ->
            session.chunks.map { it.segment }.distinct().size
        },
    )
}

internal fun recordingSessions(
    material: NoteMaterialEntry?,
    recording: RecordingState,
    noteId: String,
): List<RecordingSession> =
    (material?.recordings.orEmpty() + listOfNotNull(recording.session) +
        recording.archives.mapNotNull { it.session })
        .distinctBy { it.id }
        .filter { it.noteId == noteId }
