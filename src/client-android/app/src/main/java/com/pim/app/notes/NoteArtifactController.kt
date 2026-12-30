package com.pim.app.notes

import com.pim.core.network.BoundUploadSession
import java.io.IOException
import retrofit2.HttpException

class NoteArtifactBindingChangedException : IOException("结果任务绑定的账号或服务器已变化")

class NoteArtifactTaskMissingException(message: String) : IOException(message)

class NoteArtifactRequestRejectedException(message: String) : IOException(message)

/**
 * Wire boundary for the future generated-contract client. It speaks only in
 * local projections, never generated DTO types or raw JSON field names.
 */
interface NoteArtifactTransport {
    suspend fun destinations(): List<NoteArtifactDestination>

    suspend fun start(record: NoteArtifactTaskRecord): NoteArtifactRemoteTaskView

    suspend fun get(taskId: String): NoteArtifactRemoteTaskView

    suspend fun detail(taskId: String): NoteArtifactTaskDetail

    suspend fun artifacts(noteId: String): List<NoteArtifactArtifactRefProjection>

    suspend fun versions(artifactId: String): List<NoteArtifactVersionProjection>

    suspend fun stop(taskId: String): NoteArtifactRemoteTaskView

    suspend fun retry(
        record: NoteArtifactTaskRecord,
        retry: NoteArtifactRetryIntent,
    ): NoteArtifactRemoteTaskView

    suspend fun saveManualRevision(
        artifactId: String,
        revisionId: String,
        expectedHeadRevision: String,
        expectedHeadVersionId: String?,
        contentMarkdown: String,
    ): NoteArtifactMutationProjection

    suspend fun selectVersion(
        artifactId: String,
        expectedHeadRevision: String,
        versionId: String,
    ): String?
}

/**
 * Local, deterministic task workflow. Every send is preceded by a durable
 * intent write; an unknown receipt is never retried automatically and always
 * keeps the original TaskId / RetryId for an explicit verification.
 */
class NoteArtifactController(
    private val tasks: NoteArtifactTaskStore,
    private val transport: NoteArtifactTransport,
    private val binding: BoundUploadSession,
) {
    fun prepare(
        noteId: String,
        materialVersionId: String,
        sourceTitle: String = "",
        materialCreatedAtMillis: Long? = null,
        asrTaskId: String? = null,
        inputSha256: String,
        manifestSha256: String,
        consent: NoteArtifactConsent,
        destinationDisplayName: String = "",
        destinationModel: String = "",
        destinationCapabilities: List<String> = emptyList(),
        destinationBackgroundAvailable: Boolean? = null,
        ownerName: String = "",
    ): NoteArtifactTaskRecord = tasks.createIntent(
        binding = binding,
        noteId = noteId,
        materialVersionId = materialVersionId,
        sourceTitle = sourceTitle,
        materialCreatedAtMillis = materialCreatedAtMillis,
        asrTaskId = asrTaskId,
        // The current server operation always creates both artifacts; the UI
        // kind selection is a viewing preference, not a request parameter.
        kinds = NoteArtifactKind.entries.toSet(),
        inputSha256 = inputSha256,
        manifestSha256 = manifestSha256,
        consent = consent,
        destinationDisplayName = destinationDisplayName,
        destinationModel = destinationModel,
        destinationCapabilities = destinationCapabilities,
        destinationBackgroundAvailable = destinationBackgroundAvailable,
        ownerName = ownerName,
    )

    suspend fun start(id: String, freshlyConfirmed: Boolean): NoteArtifactTaskRecord {
        require(freshlyConfirmed) { "页面重建后必须重新确认已保存材料和处理服务" }
        val record = bound(id)
        require(record.localPhase in PENDING_START_PHASES) { "只有尚未确认创建的任务可以发送" }
        tasks.update(id) {
            it.copy(localPhase = NoteArtifactIntentPhase.Submitting, lastProblem = null)
        }
        return sendStart(id)
    }

    /** Queries the server with the already-durable TaskId; never creates a new task. */
    suspend fun verify(id: String): NoteArtifactTaskRecord {
        val record = bound(id)
        try {
            val view = transport.get(record.taskId)
            return tasks.recordRemote(id, view)
        } catch (error: HttpException) {
            if (error.code() == 404) {
                tasks.update(id) {
                    it.copy(
                        localPhase = if (it.localPhase in PENDING_START_PHASES)
                            NoteArtifactIntentPhase.VerificationPending else NoteArtifactIntentPhase.Unavailable,
                        lastProblem = "服务器没有找到这条结果任务。不会自动新建任务；请核对后继续使用原任务。",
                    )
                }
                throw NoteArtifactTaskMissingException("服务器没有找到这条结果任务")
            }
            if (error.code() in setOf(401, 403)) {
                tasks.update(id) {
                    it.copy(
                        localPhase = NoteArtifactIntentPhase.NeedsLogin,
                        lastProblem = "登录或账号权限已变化；原任务与本机稿保留。",
                    )
                }
            }
            throw error
        }
    }

    suspend fun replayStart(id: String, freshlyConfirmed: Boolean): NoteArtifactTaskRecord {
        require(freshlyConfirmed) { "页面重建后必须重新确认已保存材料和处理服务" }
        val record = bound(id)
        require(record.localPhase in PENDING_START_PHASES) { "只有回执未确认的任务可以按原标识核对" }
        tasks.update(id) {
            it.copy(localPhase = NoteArtifactIntentPhase.Submitting, lastProblem = null)
        }
        return sendStart(id)
    }

    suspend fun stop(id: String): NoteArtifactTaskRecord {
        val record = bound(id)
        record.remote ?: throw NoteArtifactTaskMissingException("尚无已确认任务，不能停止")
        require(record.stopPhase == null) { "停止请求已在发送或待核对；请先刷新确认，不重复发送" }
        tasks.update(id) {
            it.copy(stopPhase = NoteArtifactIntentPhase.Submitting, lastProblem = null)
        }
        try {
            val view = transport.stop(id)
            val saved = tasks.recordRemote(id, view)
            return if (view.stopRequested) saved else tasks.update(id) {
                it.copy(
                    stopPhase = NoteArtifactIntentPhase.VerificationPending,
                    lastProblem = "停止请求已发出，但服务器尚未确认停止；不会自动重复发送，请刷新核对。",
                )
            }
        } catch (error: Throwable) {
            val phase = failurePhase(error)
            tasks.update(id) {
                it.copy(
                    stopPhase = if (phase == NoteArtifactIntentPhase.VerificationPending) phase else null,
                    localPhase = if (phase == NoteArtifactIntentPhase.NeedsLogin)
                        NoteArtifactIntentPhase.NeedsLogin else it.localPhase,
                    lastProblem = when (phase) {
                        NoteArtifactIntentPhase.NeedsLogin ->
                            "登录已失效或当前账号不能停止该任务；任务与本机稿保留。"
                        NoteArtifactIntentPhase.Rejected ->
                            "服务器拒绝了停止请求；没有改用新稿或另建任务。"
                        else ->
                            "停止结果还没确认。已经发给处理服务的请求不保证能撤回费用；请刷新核对，不自动重发。"
                    },
                )
            }
            throw error
        }
    }

    suspend fun retry(
        id: String,
        stepKeys: List<String>,
        duplicateChargeConfirmed: Boolean,
    ): NoteArtifactTaskRecord {
        require(duplicateChargeConfirmed) { "重试前必须确认可能再次收费" }
        val record = bound(id)
        require(record.pendingRetry?.requiresExplicitReplay() != true) {
            "已有待核对的重试请求；必须核对原请求，不能用新选择的内容覆盖"
        }
        val remote = record.remote ?: throw NoteArtifactTaskMissingException("尚无已确认任务")
        require(stepKeys.isNotEmpty() && stepKeys.size <= 500 && stepKeys.distinct().size == stepKeys.size)
        require(stepKeys.all { it.isNotBlank() && it.length <= 200 })
        val existing = record.pendingRetry?.takeIf { it.phase != NoteArtifactIntentPhase.Rejected }
        val intent = existing?.takeIf {
            it.expectedServerRevision == remote.revision && it.stepKeys == stepKeys
        } ?: NoteArtifactRetryIntent(
            retryId = newNoteId(),
            expectedServerRevision = remote.revision,
            stepKeys = stepKeys,
            createdAtMillis = System.currentTimeMillis(),
        )
        tasks.update(id) {
            it.copy(
                pendingRetry = intent.copy(phase = NoteArtifactIntentPhase.Submitting),
                lastProblem = null,
            )
        }
        return sendRetry(id, intent)
    }

    suspend fun replayRetry(id: String, freshlyConfirmed: Boolean): NoteArtifactTaskRecord {
        require(freshlyConfirmed) { "核对重试结果前必须重新确认可能重复收费" }
        val record = bound(id)
        val retry = record.pendingRetry ?: throw NoteArtifactTaskMissingException("没有待核对的重试请求")
        require(retry.phase in PENDING_START_PHASES) { "该重试请求已结束，请先刷新核对" }
        tasks.update(id) {
            it.copy(
                pendingRetry = retry.copy(phase = NoteArtifactIntentPhase.Submitting),
                lastProblem = null,
            )
        }
        return sendRetry(id, retry)
    }

    private suspend fun sendStart(id: String): NoteArtifactTaskRecord {
        try {
            val view = transport.start(tasks.read(id))
            return tasks.recordRemote(id, view)
        } catch (error: Throwable) {
            markStartFailure(id, error)
            throw error
        }
    }

    private suspend fun sendRetry(id: String, retry: NoteArtifactRetryIntent): NoteArtifactTaskRecord {
        try {
            val view = transport.retry(tasks.read(id), retry)
            val saved = tasks.recordRemote(id, view)
            return if (saved.pendingRetry == null) saved else tasks.update(id) {
                it.copy(pendingRetry = null, lastProblem = null)
            }
        } catch (error: Throwable) {
            val phase = failurePhase(error)
            tasks.update(id) {
                it.copy(
                    pendingRetry = retry.copy(phase = phase),
                    localPhase = if (phase == NoteArtifactIntentPhase.NeedsLogin)
                        NoteArtifactIntentPhase.NeedsLogin else it.localPhase,
                    lastProblem = if (phase == NoteArtifactIntentPhase.Rejected)
                        (error.message?.takeIf(String::isNotBlank) ?: "服务器没有接受这次重试") +
                            "；已有结果保留。"
                    else "重试结果还没确认。请先核对任务进度，不会自动再次发送。",
                )
            }
            throw error
        }
    }

    private fun markStartFailure(id: String, error: Throwable) {
        val phase = failurePhase(error)
        tasks.update(id) {
            it.copy(
                localPhase = phase,
                lastProblem = when (phase) {
                    NoteArtifactIntentPhase.NeedsLogin ->
                        "登录已失效或当前账号不能访问这条结果任务；已保存材料和本机稿保留。"
                    NoteArtifactIntentPhase.Rejected ->
                        (error.message?.takeIf(String::isNotBlank) ?: "服务器拒绝了这条结果任务") +
                            "；没有改用新稿或另建任务。"
                    else ->
                        "请求可能已发出，但结果未确认。请按原任务查询，不自动重发。"
                },
            )
        }
    }

    private fun failurePhase(error: Throwable): NoteArtifactIntentPhase = when {
        error is NoteArtifactRequestRejectedException -> NoteArtifactIntentPhase.Rejected
        error is HttpException && error.code() in setOf(401, 403) -> NoteArtifactIntentPhase.NeedsLogin
        error is HttpException && error.code() !in setOf(408, 429) && error.code() < 500 ->
            NoteArtifactIntentPhase.Rejected
        else -> NoteArtifactIntentPhase.VerificationPending
    }

    private fun bound(id: String): NoteArtifactTaskRecord {
        val record = tasks.read(id)
        if (record.binding != binding) throw NoteArtifactBindingChangedException()
        return record
    }

    private companion object {
        val PENDING_START_PHASES = setOf(
            NoteArtifactIntentPhase.Prepared,
            NoteArtifactIntentPhase.Submitting,
            NoteArtifactIntentPhase.VerificationPending,
        )
    }
}
