package com.pim.app.notes

import com.pim.core.contract.AiAsrDestinationConsent
import com.pim.core.contract.NoteAsrSegmentDto
import com.pim.core.contract.NoteAsrSourceDto
import com.pim.core.contract.NoteAsrTaskDto
import com.pim.core.contract.NoteAsrDestinationDto
import com.pim.core.contract.NoteAsrRouteConsent
import com.pim.core.contract.NoteAsrRouteConfigDto
import com.pim.core.network.BoundUploadSession
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingSession
import kotlinx.serialization.Serializable

/** Local submission state. Server task phase remains a separate wire value from the generated contract. */
@Serializable
enum class NoteAsrIntentPhase {
    Prepared,
    Submitting,
    VerificationPending,
    Accepted,
    NeedsLogin,
    Unavailable,
    Rejected,
}

@Serializable
data class NoteAsrRecordingSource(
    val id: String,
    val createdAtMillis: Long,
    val recordingSegments: Int,
    val samples: Long,
)

@Serializable
data class NoteAsrRetryIntent(
    val retryId: String,
    val expectedRevision: String,
    val segmentIndexes: List<Int>,
    val phase: NoteAsrIntentPhase = NoteAsrIntentPhase.Prepared,
    val createdAtMillis: Long,
)

@Serializable
data class NoteAsrRetranscriptionIntent(
    val taskId: String,
    val segmentIndex: Int,
    val retryId: String,
    val expectedRevision: String,
    val destination: AiAsrDestinationConsent?,
    val route: NoteAsrRouteConsent,
    val phase: NoteAsrIntentPhase = NoteAsrIntentPhase.Prepared,
    val createdAtMillis: Long,
) {
    val requiresVerification: Boolean
        get() = phase == NoteAsrIntentPhase.Submitting || phase == NoteAsrIntentPhase.VerificationPending
}

internal val NoteAsrRetranscriptionIntent.blocksAnotherSubmission: Boolean
    get() = phase == NoteAsrIntentPhase.Prepared || requiresVerification ||
        phase == NoteAsrIntentPhase.Accepted

@Serializable
data class NoteAsrTranscriptResultIntent(
    val segmentIndex: Int,
    val operationId: String,
    val expectedRevision: String,
    val resultIdentity: String,
    val choice: String,
    val phase: NoteAsrIntentPhase = NoteAsrIntentPhase.Prepared,
    val createdAtMillis: Long,
) {
    val requiresVerification: Boolean
        get() = phase == NoteAsrIntentPhase.Submitting || phase == NoteAsrIntentPhase.VerificationPending
}

internal fun NoteAsrRetryIntent.requiresExplicitReplay(): Boolean =
    phase == NoteAsrIntentPhase.Submitting || phase == NoteAsrIntentPhase.VerificationPending

/**
 * Private durable task state. It never contains an access token, refresh token, or Authorization header.
 * Generated ASR DTOs are used directly so local persistence cannot silently redefine the wire contract.
 */
@Serializable
data class NoteAsrTaskRecord(
    val taskId: String,
    val versionId: String,
    val noteId: String,
    val sourceTitle: String,
    val versionRevision: Long? = null,
    val versionCreatedAt: String? = null,
    val versionIsCurrent: Boolean? = null,
    val versionHasConflict: Boolean? = null,
    val sourceRecordings: List<NoteAsrRecordingSource> = emptyList(),
    val sourceRecordingsComplete: Boolean = false,
    val totalSamples: Long,
    val sampleRate: Int = NOTE_ASR_SAMPLE_RATE,
    val serverIdentity: String,
    val ownerId: String,
    val ownerName: String,
    val expectedUserId: String,
    val language: String = "auto",
    val destination: AiAsrDestinationConsent?,
    val destinationDisplayName: String = "",
    val destinationModel: String = "",
    val destinationLanguages: List<String> = emptyList(),
    val destinationBackgroundAvailable: Boolean? = null,
    val localPhase: NoteAsrIntentPhase,
    val task: NoteAsrTaskDto? = null,
    val segments: List<NoteAsrSegmentDto> = emptyList(),
    val locallyPreservedPendingTranscriptRevisions: Map<Int, String> = emptyMap(),
    val segmentsComplete: Boolean = false,
    val pendingRetry: NoteAsrRetryIntent? = null,
    // Read checkpoints written by earlier builds, while new operations use the per-segment list.
    val pendingRetranscription: NoteAsrRetranscriptionIntent? = null,
    val pendingRetranscriptions: List<NoteAsrRetranscriptionIntent> = emptyList(),
    val pendingTranscriptResult: NoteAsrTranscriptResultIntent? = null,
    val lastProblem: String? = null,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
) {
    val binding: BoundUploadSession get() = BoundUploadSession(serverIdentity, ownerId)
    val effectiveTotalSamples: Long get() = task?.totalSamples ?: totalSamples
    val effectiveSampleRate: Int get() = task?.sampleRate ?: sampleRate
    override fun toString() =
        "NoteAsrTaskRecord(taskId=$taskId, versionId=$versionId, phase=$localPhase, wirePhase=${task?.phase})"
}

data class NoteAsrRepositoryState(
    val loaded: Boolean = false,
    val syncing: Boolean = false,
    val tasks: List<NoteAsrTaskRecord> = emptyList(),
    val sources: List<NoteAsrSourceDto> = emptyList(),
    val sourcesTotal: Int = 0,
    val sourceProblem: String? = null,
    val sourceBinding: BoundUploadSession? = null,
    val destinations: List<NoteAsrDestinationDto> = emptyList(),
    val destinationProblem: String? = null,
    val destinationBinding: BoundUploadSession? = null,
    val routeConfig: com.pim.core.contract.NoteAsrRouteConfigDto? = null,
    val routeConfigProblem: String? = null,
    val routeConfigBinding: BoundUploadSession? = null,
    val segmentsLoadingTaskId: String? = null,
    val message: String? = null,
    val loadFailed: Boolean = false,
    val newTaskAvailable: Boolean = false,
    val newTaskProblem: String = SAFE_DESTINATION_PENDING,
)

internal fun NoteAsrDestinationDto.asAsrConsent() = AiAsrDestinationConsent(
    confirmed = true,
    endpoint = endpoint,
    modelId = modelId,
    modelRevision = modelRevision,
    presetId = presetId,
    presetVersion = presetVersion,
)

internal data class NoteAsrDestinationConsentIdentity(
    val modelId: String,
    val modelRevision: String,
    val displayName: String,
    val model: String,
    val endpoint: String,
    val presetId: String,
    val presetVersion: String,
    val languages: List<String>,
    val backgroundProcessingAvailable: Boolean,
)

internal fun NoteAsrDestinationDto.consentIdentity() = NoteAsrDestinationConsentIdentity(
    modelId = modelId,
    modelRevision = modelRevision,
    displayName = displayName,
    model = model,
    endpoint = endpoint,
    presetId = presetId,
    presetVersion = presetVersion,
    languages = languages,
    backgroundProcessingAvailable = backgroundProcessingAvailable,
)

internal fun NoteAsrDestinationDto.displayLabel(): String =
    displayName.ifBlank { model.ifBlank { modelId.take(8) } }

internal data class NoteAsrRetranscriptionTarget(
    val key: String,
    val label: String,
    val model: String,
    val route: String,
    val destination: AiAsrDestinationConsent?,
)

internal fun configuredRetranscriptionTargets(
    config: NoteAsrRouteConfigDto,
    destinations: List<NoteAsrDestinationDto>,
): List<NoteAsrRetranscriptionTarget> = buildList {
    config.localModelId?.takeIf(String::isNotBlank)?.let { modelId ->
        add(NoteAsrRetranscriptionTarget(
            key = "local:" + modelId + ":" + config.localModelRevision.orEmpty(),
            label = "本机模型",
            model = modelId,
            route = "local",
            destination = null,
        ))
    }
    destinations.forEach { destination ->
        if (!destination.backgroundProcessingAvailable) return@forEach
        if (config.cloudModelId != null && config.cloudModelId != destination.modelId) return@forEach
        val route = if (config.cloudModelId != null) config.effectiveCloudRoute ?: config.defaultRoute
        else if (destination.presetId == "mimo-multimodal") "cloud-multimodal" else "cloud-asr"
        val multimodal = destination.presetId == "mimo-multimodal"
        if ((route == "cloud-multimodal") == multimodal && route in setOf("cloud-asr", "cloud-multimodal")) {
            add(NoteAsrRetranscriptionTarget(
                key = destination.modelId + ":" + destination.modelRevision + ":" + destination.presetVersion,
                label = destination.displayLabel(),
                model = destination.model,
                route = route,
                destination = destination.asAsrConsent(),
            ))
        }
    }
}

internal fun NoteAsrTaskRecord.defaultRetranscriptionTarget(
    segment: NoteAsrSegmentDto,
    targets: List<NoteAsrRetranscriptionTarget>,
): NoteAsrRetranscriptionTarget? {
    val adopted = targets.firstOrNull {
        it.destination == segment.adoptedDestination && it.route == segment.adoptedRoute
    }
    if (adopted != null) return adopted
    val original = targets.firstOrNull { it.destination == destination }
    return original ?: targets.firstOrNull { it.route == segment.adoptedRoute } ?: targets.firstOrNull()
}

internal fun NoteAsrSegmentDto.defaultRetranscriptionExecutionMode(
    target: NoteAsrRetranscriptionTarget,
): String = if (target.route == "cloud-multimodal" &&
    adoptedExecutionMode.equals("batch", ignoreCase = true)) "batch" else "realtime"

internal fun NoteAsrTaskRecord.pendingRetranscriptionFor(
    segmentIndex: Int,
): NoteAsrRetranscriptionIntent? = pendingRetranscriptions.lastOrNull { it.segmentIndex == segmentIndex }
    ?: pendingRetranscription?.takeIf { it.segmentIndex == segmentIndex }

internal fun NoteAsrTaskRecord.allPendingRetranscriptions(): List<NoteAsrRetranscriptionIntent> = buildList {
    addAll(pendingRetranscriptions)
    pendingRetranscription?.takeIf { legacy -> none { it.retryId == legacy.retryId } }?.let(::add)
}

internal fun NoteAsrTaskRecord.withPendingRetranscription(
    intent: NoteAsrRetranscriptionIntent,
): NoteAsrTaskRecord = copy(
    pendingRetranscription = pendingRetranscription?.takeUnless { it.segmentIndex == intent.segmentIndex },
    pendingRetranscriptions = pendingRetranscriptions
        .filterNot { it.segmentIndex == intent.segmentIndex || it.retryId == intent.retryId } + intent,
)

internal fun NoteAsrTaskRecord.replacePendingRetranscription(
    intent: NoteAsrRetranscriptionIntent,
): NoteAsrTaskRecord = copy(
    pendingRetranscription = pendingRetranscription?.let {
        if (it.retryId == intent.retryId) intent else it
    },
    pendingRetranscriptions = pendingRetranscriptions.map {
        if (it.retryId == intent.retryId) intent else it
    },
)

internal fun NoteAsrTaskRecord.removePendingRetranscription(
    retryId: String,
): NoteAsrTaskRecord = copy(
    pendingRetranscription = pendingRetranscription?.takeUnless { it.retryId == retryId },
    pendingRetranscriptions = pendingRetranscriptions.filterNot { it.retryId == retryId },
)

internal fun NoteAsrSegmentDto.transcriptCandidateIdentity(): String {
    val pendingSentencePayload = pendingSentences.orEmpty().joinToString(separator = "") { sentence ->
        listOf(
            sentence.id,
            sentence.ordinal.toString(),
            sentence.startSeconds.toBits().toString(),
            sentence.endSeconds.toBits().toString(),
            sentence.text,
            sentence.modelSpeaker.orEmpty(),
            sentence.speakerId.orEmpty(),
            sentence.speakerName.orEmpty(),
            sentence.hasSpeakerOverride?.toString().orEmpty(),
            sentence.sourceRequestId.orEmpty(),
            sentence.timestampEstimated?.toString().orEmpty(),
        ).joinToString(separator = "") { value -> value.length.toString() + ":" + value }
    }
    val payload = listOf(
        index.toString(),
        transcriptResultIdentity.orEmpty(),
        receiptKind.orEmpty(),
        transcript.orEmpty(),
        pendingTranscript.orEmpty(),
        pendingSentencePayload,
        pendingSentenceTimelineHasGaps?.toString().orEmpty(),
        pendingSentenceTimelineHasOverlaps?.toString().orEmpty(),
        pendingSentenceTimelineIssue.orEmpty(),
        transcriptEditing?.toString().orEmpty(),
        transcriptManuallyModified?.toString().orEmpty(),
        transcriptManuallyCleared?.toString().orEmpty(),
    ).joinToString(separator = "") { it.length.toString() + ":" + it }
    return java.security.MessageDigest.getInstance("SHA-256")
        .digest(payload.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

const val NOTE_ASR_SAMPLE_RATE = 16_000
const val SAFE_DESTINATION_PENDING =
    "请登录并读取当前账号可用的转写服务。选择服务并确认前，不会创建可能收费的任务。"

fun NoteAsrTaskRecord.isBoundTo(target: NoteUploadTarget?): Boolean = target?.binding == binding

data class NoteAsrTaskListPresentation(
    val title: String,
    val subtitle: String,
    val showProgress: Boolean,
)

/**
 * Cross-account/server views expose only a generic local-retention notice. The original
 * task remains on disk for its bound owner, but cached titles and materials are not rendered.
 */
fun NoteAsrTaskRecord.listPresentation(currentTarget: NoteUploadTarget?): NoteAsrTaskListPresentation =
    if (!isBoundTo(currentTarget)) {
        NoteAsrTaskListPresentation(
            title = "原账号转写任务",
            subtitle = "仅保留本机记录；当前登录不可访问",
            showProgress = false,
        )
    } else {
        NoteAsrTaskListPresentation(
            title = sourceTitle.ifBlank { "录音转写" },
            subtitle = if (task != null) "已提交的转写任务" else "保存在本机，等待服务器核对",
            showProgress = task != null,
        )
    }

/** Returns the cached source title only for the exact owner/server binding. */
fun NoteAsrTaskRecord.detailSourceTitle(currentTarget: NoteUploadTarget?): String? =
    if (isBoundTo(currentTarget)) sourceTitle.ifBlank { "录音转写" } else null

enum class NoteAsrStatus {
    VerificationPending,
    BindingUnavailable,
    Prepared,
    Queued,
    Running,
    NeedsAttention,
    Stopped,
    Succeeded,
    Unknown,
}

data class NoteAsrStatusView(val status: NoteAsrStatus, val label: String, val detail: String)

fun NoteAsrTaskRecord.statusView(currentTarget: NoteUploadTarget?): NoteAsrStatusView {
    if (!isBoundTo(currentTarget)) return NoteAsrStatusView(
        NoteAsrStatus.BindingUnavailable,
        "原账号任务，当前不可访问",
        "任务与原材料仍保留在本机。请切回创建它的账号和服务器后再恢复查看；当前登录不会读取、显示或发送旧任务。",
    )
    if (localPhase == NoteAsrIntentPhase.NeedsLogin) return NoteAsrStatusView(
        NoteAsrStatus.BindingUnavailable,
        "当前账号无法访问",
        lastProblem ?: "请重新登录原账号；任务和已完成内容都会保留。",
    )
    if (localPhase == NoteAsrIntentPhase.Unavailable) return NoteAsrStatusView(
        NoteAsrStatus.Unknown,
        "服务器暂时没有找到这个任务",
        lastProblem ?: "不会自动新建任务。请刷新并核对原任务。",
    )
    pendingRetry?.takeIf { it.phase == NoteAsrIntentPhase.NeedsLogin }?.let {
        return NoteAsrStatusView(
            NoteAsrStatus.BindingUnavailable,
            "重试需要原账号",
            lastProblem ?: "登录状态或权限已变化；已完成内容保留。",
        )
    }
    pendingRetry?.takeIf { it.phase == NoteAsrIntentPhase.Rejected }?.let {
        return NoteAsrStatusView(
            NoteAsrStatus.NeedsAttention,
            "重试没有开始",
            lastProblem ?: "服务器没有接受这次重试；已完成内容保留，可重新选择失败片段。",
        )
    }
    pendingRetry?.takeIf { it.requiresExplicitReplay() }?.let {
        return NoteAsrStatusView(
            NoteAsrStatus.VerificationPending,
            "重试结果待核对",
            if (it.phase == NoteAsrIntentPhase.VerificationPending)
                "重试结果还没确认，不会自动再次发送。请先查看原任务进度。"
            else "正在发送重试请求，请稍候。",
        )
    }
    if (task == null) return when (localPhase) {
        NoteAsrIntentPhase.Prepared -> NoteAsrStatusView(NoteAsrStatus.Prepared, "已保存，尚未发送", "已保存材料和全部同意条件已记录；发送前仍需当前页面重新确认。")
        NoteAsrIntentPhase.Submitting -> NoteAsrStatusView(NoteAsrStatus.VerificationPending, "正在核对任务", "请求可能已发出；不会创建另一个任务。")
        NoteAsrIntentPhase.VerificationPending -> NoteAsrStatusView(
            NoteAsrStatus.VerificationPending,
            "等待核对",
            "还没有收到服务器确认。请核对原任务，不会自动再次发送。",
        )
        NoteAsrIntentPhase.NeedsLogin -> NoteAsrStatusView(NoteAsrStatus.BindingUnavailable, "请登录原账号继续", lastProblem ?: "请登录创建此任务的账号和服务器。")
        NoteAsrIntentPhase.Unavailable -> NoteAsrStatusView(NoteAsrStatus.Unknown, "当前不可发起", lastProblem ?: SAFE_DESTINATION_PENDING)
        NoteAsrIntentPhase.Rejected -> NoteAsrStatusView(NoteAsrStatus.NeedsAttention, "未创建任务", lastProblem ?: "服务器未接受该任务；已保存材料和本机录音保留。")
        NoteAsrIntentPhase.Accepted -> NoteAsrStatusView(NoteAsrStatus.VerificationPending, "等待任务回执", "服务器曾接受，但本机尚无任务快照；请刷新核对。")
    }
    val remote = checkNotNull(task)
    val status = when (remote.phase) {
        "Queued" -> NoteAsrStatus.Queued
        "Running" -> NoteAsrStatus.Running
        "Stopped" -> NoteAsrStatus.Stopped
        "NeedsAttention" -> NoteAsrStatus.NeedsAttention
        "Succeeded" -> NoteAsrStatus.Succeeded
        else -> NoteAsrStatus.Unknown
    }
    val coverage = "已完成 ${remote.completedSegments}/${remote.totalSegments} 段 · " +
        "${asrDuration(remote.completedSamples, remote.sampleRate)}/${asrDuration(remote.totalSamples, remote.sampleRate)}"
    val detail = when (status) {
        NoteAsrStatus.Queued -> "$coverage；已排队，还没有结果。"
        NoteAsrStatus.Running -> "$coverage；后台正在逐片处理。"
        NoteAsrStatus.Stopped -> "$coverage；停止不会撤回已发送的请求，已完成文字会保留。"
        NoteAsrStatus.NeedsAttention -> "$coverage；还有 ${remote.failedSegments} 段失败或待核对，整篇尚未完成。"
        NoteAsrStatus.Succeeded -> when {
            !segmentsComplete -> "$coverage；服务器标记成功，但录音转写尚未全部加载，不能确认全篇完整。"
            segments.any { !it.isNoContentMarked() && it.transcript.isNullOrBlank() } ->
                "$coverage；有 ${segments.count { !it.isNoContentMarked() && it.transcript.isNullOrBlank() }} 片空文字，请试听，不视为完整结果。"
            segments.any { !it.isProcessedForCompletion() } ->
                "$coverage；有 ${segments.count { !it.isProcessedForCompletion() }} 段仍需核对，请试听或重新处理。"
            !canClaimWholeComplete() -> "$coverage；还有材料或片段没有完成，不能视为整篇完成。"
            else -> {
                val noContent = segments.count { it.isNoContentMarked() }
                "$coverage；全部片段均已处理${if (noContent > 0) "，其中 ${noContent} 段标记为无内容" else ""}。"
            }
        }
        NoteAsrStatus.Unknown -> "$coverage；服务器返回了暂时无法识别的处理情况，请刷新确认。"
        else -> coverage
    }
    return NoteAsrStatusView(status, phaseLabel(status, remote.phase), detail)
}

private fun phaseLabel(status: NoteAsrStatus, wire: String): String = when (status) {
    NoteAsrStatus.Queued -> "已排队"
    NoteAsrStatus.Running -> "正在转写"
    NoteAsrStatus.Stopped -> "已停止，已完成内容保留"
    NoteAsrStatus.NeedsAttention -> "有转写内容需要核对"
    NoteAsrStatus.Succeeded -> if (wire == "Succeeded") "服务器报告已完成" else "状态待核对"
    NoteAsrStatus.Unknown -> "状态待核对"
    NoteAsrStatus.VerificationPending -> "待核对"
    NoteAsrStatus.BindingUnavailable -> "请登录原账号继续"
    NoteAsrStatus.Prepared -> "尚未发送"
}

fun NoteAsrTaskRecord.canClaimWholeComplete(): Boolean {
    val remote = task ?: return false
    return remote.phase == "Succeeded" && segmentsComplete &&
        remote.completedSegments == remote.totalSegments &&
        remote.completedSamples == remote.totalSamples &&
        segments.size == remote.totalSegments &&
        segments.all { it.isProcessedForCompletion() }
}

fun NoteAsrTaskRecord.isRetryEligible(segment: NoteAsrSegmentDto): Boolean =
    task != null && segment.status in RETRYABLE_SEGMENT_STATUSES && segment.attempts.size < 10 &&
    !segment.isNoContentMarked() && !segment.isRetranscriptionRunning() &&
    pendingRetranscriptionFor(segment.index)?.blocksAnotherSubmission != true &&
    !segment.status.equals("Running", ignoreCase = true) && !segment.status.equals("Succeeded", ignoreCase = true)

internal fun NoteAsrTaskRecord.canRetranscribeSegment(segment: NoteAsrSegmentDto): Boolean =
    task != null && !segment.isNoContentMarked() && !segment.isRetranscriptionRunning() &&
        segment.pendingTranscript.isNullOrBlank() &&
        pendingRetranscriptionFor(segment.index)?.blocksAnotherSubmission != true &&
        (segment.status.equals("Succeeded", ignoreCase = true) ||
            segment.status.equals("Incomplete", ignoreCase = true) ||
            segment.awaitingExplicitRetranscription == true)

internal fun NoteAsrSegmentDto.isNoContentMarked(): Boolean =
    noContentMarked == true || status.equals("NoContent", ignoreCase = true)

internal fun NoteAsrSegmentDto.isRetranscriptionRunning(): Boolean =
    status.equals("Retranscribing", ignoreCase = true) ||
        retranscriptionStatus?.trim()?.lowercase(java.util.Locale.ROOT) in
        setOf("queued", "running", "prepared", "submitting", "verificationpending", "unknown")

private fun NoteAsrSegmentDto.isProcessedForCompletion(): Boolean =
    isNoContentMarked() || (status.equals("Succeeded", ignoreCase = true) && !transcript.isNullOrBlank())

internal fun NoteAsrTaskRecord.validSentenceTimeline(
    segment: NoteAsrSegmentDto,
): List<com.pim.core.contract.NoteAsrTranscriptSentenceDto>? {
    val sentences = segment.sentences.orEmpty()
    val transcript = segment.transcript?.takeIf(String::isNotBlank) ?: return null
    if (sentences.isEmpty()) return null
    if (!segment.sentenceTimelineIssue.isNullOrBlank()) return null
    if (sentences.any { it.id.isBlank() || it.text.isBlank() } ||
        sentences.map { it.id }.distinct().size != sentences.size ||
        sentences.withIndex().any { (index, sentence) -> sentence.ordinal != index }) return null
    val sampleRate = effectiveSampleRate.toDouble()
    val segmentEndSamples = segment.recordingOffsetSamples + segment.samples
    if (!sampleRate.isFinite() || sampleRate <= 0.0 || segment.recordingOffsetSamples < 0L ||
        segment.samples <= 0L || segmentEndSamples < segment.recordingOffsetSamples) return null
    val recordingStartSeconds = segment.recordingOffsetSamples.toDouble() / sampleRate
    val recordingEndSeconds = segmentEndSamples.toDouble() / sampleRate
    if (!recordingStartSeconds.isFinite() || !recordingEndSeconds.isFinite() ||
        recordingEndSeconds <= recordingStartSeconds) return null
    if (segment.sentenceTimelineHasOverlaps == true || sentences.any { sentence ->
            !sentence.startSeconds.isFinite() || !sentence.endSeconds.isFinite() ||
                sentence.startSeconds < recordingStartSeconds ||
                sentence.endSeconds <= sentence.startSeconds ||
                sentence.endSeconds > recordingEndSeconds
        }) return null
    if (sentences.zipWithNext().any { (left, right) ->
            left.startSeconds > right.startSeconds || left.endSeconds > right.startSeconds
        }) return null
    val transcriptText = transcript.filterNot { it.isWhitespace() }
    val sentenceText = sentences.joinToString(separator = "") { it.text.filterNot { character -> character.isWhitespace() } }
    if (transcriptText != sentenceText) return null
    return sentences
}

internal fun NoteAsrSegmentDto.sentenceTimelineFallbackReason(): String? {
    if (sentences.isNullOrEmpty()) return sentenceTimelineIssue?.takeIf(String::isNotBlank)
    return sentenceTimelineIssue?.takeIf(String::isNotBlank)
        ?: "句级时间无效，已回退到片段定位"
}

internal fun NoteAsrSegmentDto.sentenceTimelineDiagnostics(): List<String> = buildList {
    sentenceTimelineIssue?.takeIf(String::isNotBlank)?.let { add(it) }
    if (sentenceTimelineHasGaps == true) add("句级时间存在间隙")
    if (sentenceTimelineHasOverlaps == true) add("句级时间存在重叠")
}

internal fun NoteAsrTaskRecord.sentencePlaybackOffset(
    segment: NoteAsrSegmentDto,
    sentence: com.pim.core.contract.NoteAsrTranscriptSentenceDto,
): Long? {
    if (validSentenceTimeline(segment)?.contains(sentence) != true || !canPlaySegment(segment)) return null
    val position = (sentence.startSeconds * effectiveSampleRate.toDouble()).toLong()
    val segmentEnd = segment.recordingOffsetSamples + segment.samples
    if (position < segment.recordingOffsetSamples || position >= segmentEnd) return null
    return position
}

internal fun com.pim.core.contract.NoteAsrTranscriptSentenceDto.speakerLabel(): String =
    speakerName?.takeIf(String::isNotBlank) ?: modelSpeaker?.takeIf(String::isNotBlank) ?: "未标注"

data class NoteAsrRecordingGroup(
    val recordingId: String,
    val label: String,
    val items: List<NoteAsrSegmentDto>,
)

internal fun NoteAsrRecordingSource.matchesSession(session: RecordingSession, noteId: String): Boolean =
    id == session.id &&
        session.samples > 0L &&
        session.noteId == noteId &&
        createdAtMillis == session.createdAtMillis &&
        recordingSegments == session.chunks.map { it.segment }.distinct().size.coerceAtLeast(1) &&
        samples == session.samples &&
        session.problem != RecordingProblem.Damaged

internal fun NoteAsrTaskRecord.playbackSessionFor(
    recordingId: String,
    sessions: List<RecordingSession>,
): RecordingSession? {
    if (effectiveSampleRate != RecordingPolicy.SAMPLE_RATE) return null
    val source = sourceRecordings.singleOrNull { it.id == recordingId } ?: return null
    return sessions.singleOrNull { source.matchesSession(it, noteId) }
}

internal fun NoteAsrTaskRecord.canPlaySegment(segment: NoteAsrSegmentDto): Boolean {
    val offset = segment.recordingOffsetSamples
    val samples = segment.samples
    val sourceSamples = if (sourceRecordingsComplete) {
        sourceRecordings.singleOrNull { it.id == segment.recordingId }?.samples ?: return false
    } else {
        effectiveTotalSamples
    }
    return sourceSamples > 0L && offset >= 0L && samples > 0L && samples <= sourceSamples &&
        offset < sourceSamples && offset <= sourceSamples - samples
}

internal fun NoteAsrTaskRecord.syncedPlaybackPlaceholder(
    recordingId: String,
    coveredSamples: Long,
): RecordingSession? {
    val source = sourceRecordings.singleOrNull { it.id == recordingId }
    val samples = coveredSamples.takeIf { it > 0L } ?: source?.samples ?: 0L
    if (samples <= 0L) return null
    return RecordingSession(
        id = recordingId,
        createdAtMillis = source?.createdAtMillis ?: 0L,
        phase = com.pim.app.recording.RecordingPhase.Completed,
        chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = samples)),
        noteId = noteId,
    )
}

internal fun NoteAsrTaskRecord.syncedPlaybackIdentity(recordingId: String): String =
    listOf(serverIdentity, ownerId, noteId, versionId, recordingId).joinToString("\u0000")

fun NoteAsrTaskRecord.recordingGroups(): List<NoteAsrRecordingGroup> {
    val sourceMapIsDistinct = sourceRecordings.isNotEmpty() &&
        sourceRecordings.map { it.id }.distinct().size == sourceRecordings.size
    val legacySourceMapCoversTaskSamples = sourceRecordings.all { it.samples > 0L } &&
        sourceRecordings.sumOf { it.samples } == effectiveTotalSamples
    val hasCompleteSourceMap = sourceMapIsDistinct &&
        (sourceRecordingsComplete || legacySourceMapCoversTaskSamples)
    return segments.groupBy { it.recordingId }
        .map { (recordingId, items) ->
            val ordered = items.sortedBy { it.index }
            val sourceIndex = if (hasCompleteSourceMap) {
                sourceRecordings.indexOfFirst { it.id == recordingId }
            } else {
                -1
            }
            Triple(recordingId, sourceIndex, ordered)
        }
        .sortedWith(
            compareBy<Triple<String, Int, List<NoteAsrSegmentDto>>> { (_, sourceIndex, _) ->
                sourceIndex.takeIf { it >= 0 } ?: Int.MAX_VALUE
            }.thenBy { (_, _, items) ->
                items.minOfOrNull { it.timelineOffsetSamples } ?: Long.MAX_VALUE
            },
        )
        .let { orderedGroups ->
            orderedGroups.map { (recordingId, sourceIndex, items) ->
                val label = if (sourceIndex >= 0) {
                    "录音 ${sourceIndex + 1}"
                } else {
                    "录音 ${recordingId.take(8)}"
                }
                NoteAsrRecordingGroup(recordingId = recordingId, label = label, items = items)
            }
        }
}

fun asrDuration(samples: Long, sampleRate: Int = NOTE_ASR_SAMPLE_RATE): String {
    require(sampleRate > 0)
    val seconds = (samples.coerceAtLeast(0) / sampleRate)
    return "%02d:%02d:%02d".format(java.util.Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60)
}

/** User-visible labels only. Protocol and log values remain unchanged. */
internal fun noteAsrWireStatusLabel(value: String): String = when (value.trim().lowercase(java.util.Locale.ROOT)) {
    "succeeded" -> "成功"
    "queued" -> "等待"
    "running" -> "执行中"
    "prepared" -> "待发送"
    "submitting" -> "发送中"
    "verificationpending" -> "待核对"
    "unknown" -> "待核对"
    "stopped" -> "已停止"
    "needsattention" -> "需处理"
    "failed" -> "失败"
    "blocked" -> "已阻止"
    "timedout" -> "超时"
    "failedvalidation" -> "校验失败"
    "cancelled", "canceled" -> "已取消"
    "incomplete" -> "未完成"
    else -> "未知状态(${value.trim().ifBlank { "空值" }.take(80)})"
}

private val RETRYABLE_SEGMENT_STATUSES = setOf(
    "Failed", "Blocked", "TimedOut", "FailedValidation", "Cancelled", "Incomplete", "Unknown",
)
