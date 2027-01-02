package com.pim.app.notes

import com.pim.core.contract.NoteAsrDestinationDto
import com.pim.core.contract.NoteAsrDestinationsDtoApiResponse
import com.pim.core.contract.AiAsrDestinationConsent
import com.pim.core.contract.NoteAsrRouteConfigDto
import com.pim.core.contract.NoteAsrSegmentDto
import com.pim.core.contract.NoteAsrSegmentDispositionRequest
import com.pim.core.contract.NoteAsrSegmentResultRequest
import com.pim.core.contract.NoteAsrSegmentsDtoApiResponse
import com.pim.core.contract.NoteAsrSourceDto
import com.pim.core.contract.NoteAsrSourcesSnapshotDto
import com.pim.core.contract.NoteAsrSourcesSnapshotDtoApiResponse
import com.pim.core.contract.NoteAsrTaskDto
import com.pim.core.contract.NoteAsrTaskDtoApiResponse
import com.pim.core.contract.NoteAsrTaskDtoIReadOnlyListApiResponse
import com.pim.core.contract.NoteAsrRouteConsent
import com.pim.core.contract.RetryNoteAsrRequest
import com.pim.core.contract.StartNoteAsrRequest
import com.pim.core.network.ApiService
import com.pim.core.network.BoundUploadSession
import java.io.IOException
import java.util.UUID
import retrofit2.HttpException

class NoteAsrBindingChangedException : IOException("转写任务绑定的账号或服务器已变化")

class NoteAsrTaskMissingException(message: String) : IOException(message)

class NoteAsrRequestRejectedException(message: String) : IOException(message)

/**
 * One owner/server-bound ASR client. Every request is also checked by the transport binding interceptor;
 * this class never obtains or stores a token itself.
 */
class NoteAsrClient(
    private val tasks: NoteAsrTaskStore,
    private val materials: NoteMaterialStore,
    private val api: ApiService,
    private val binding: BoundUploadSession,
    private val ownerName: String,
) {
    suspend fun sources(): Pair<List<NoteAsrSourceDto>, Int> {
        val result = mutableListOf<NoteAsrSourceDto>()
        var offset = 0
        var total: Int? = null
        var snapshotId: String? = null
        while (true) {
            val page = data(api.getNoteAsrSources(offset, 50))
            require(page.offset == offset && page.total >= 0 && page.items.size <= 50)
            require(page.snapshotId.isNotBlank()) { "服务器返回的源快照标识为空" }
            require(snapshotId == null || snapshotId == page.snapshotId) { "服务器源分页快照发生变化" }
            snapshotId = page.snapshotId
            require(total == null || total == page.total) { "服务器源分页总数发生变化" }
            total = page.total
            result += page.items
            offset += page.items.size
            if (offset >= page.total) break
            require(page.items.isNotEmpty()) { "服务器源分页没有进展" }
        }
        val resolvedTotal = checkNotNull(total)
        require(result.size == resolvedTotal && result.map { it.versionId }.distinct().size == result.size)
        return result.sortedByDescending { it.createdAt } to resolvedTotal
    }

    suspend fun destinations(): List<NoteAsrDestinationDto> {
        val response = api.getNoteAsrDestinations()
        if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
        val data = response.data ?: throw IOException("服务器没有提供可用的转写服务")
        require(data.total >= 0 && data.total == data.items.size)
        require(data.items.map { "${it.modelId}:${it.modelRevision}:${it.presetId}:${it.presetVersion}" }
            .distinct().size == data.items.size)
        data.items.forEach { destination ->
            require(destination.displayName.isNotBlank() && destination.model.isNotBlank() &&
                (destination.endpoint.startsWith("https://") || destination.endpoint.startsWith("http://")))
            require(destination.languages.distinct().size == destination.languages.size)
        }
        return data.items
    }

    suspend fun routeConfig(): NoteAsrRouteConfigDto {
        val response = api.getNoteAsrRouteConfig()
        if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
        return response.data ?: throw IOException("服务器没有返回当前 ASR 路由配置")
    }

    suspend fun list(): List<NoteAsrTaskDto> {
        val response = api.getNoteAsrTasks()
        if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
        return response.data.orEmpty()
    }

    suspend fun import(task: NoteAsrTaskDto): NoteAsrTaskRecord {
        val material = localMaterial(task.versionId)
        return tasks.importRemote(task, binding, ownerName, material)
    }

    suspend fun get(id: String): NoteAsrTaskDto {
        val before = tasks.read(id)
        require(before.binding == binding)
        try {
            return data(api.getNoteAsrTask(id)).also { remote ->
                require(remote.taskId == id)
                tasks.importRemote(remote, binding, ownerName, localMaterial(remote.versionId))
            }
        } catch (error: HttpException) {
            if (error.code() == 404) {
                tasks.update(id) { record ->
                    record.copy(
                        localPhase = if (record.localPhase in PENDING_START_PHASES)
                            NoteAsrIntentPhase.VerificationPending else NoteAsrIntentPhase.Unavailable,
                        lastProblem = "服务器暂时没有找到这个任务。不会自动新建任务；请刷新后核对原任务。",
                        updatedAtMillis = System.currentTimeMillis(),
                    )
                }
                throw NoteAsrTaskMissingException("服务器暂时没有找到这个任务")
            }
            if (error.code() in setOf(401, 403)) {
                tasks.update(id) { record ->
                    record.copy(
                        localPhase = NoteAsrIntentPhase.NeedsLogin,
                        lastProblem = "登录状态或账号权限已变化；旧任务和已完成内容保留。",
                        updatedAtMillis = System.currentTimeMillis(),
                    )
                }
            }
            throw error
        }
    }

    suspend fun start(record: NoteAsrTaskRecord): NoteAsrTaskRecord {
        require(record.binding == binding && tasks.read(record.taskId).binding == binding)
        val request = StartNoteAsrRequest(
            consent = record.destination,
            expectedUserId = record.expectedUserId,
            language = record.language,
            taskId = record.taskId,
            versionId = record.versionId,
        )
        return sendStart(record.taskId, request)
    }

    suspend fun replayStart(id: String, freshlyConfirmed: Boolean): NoteAsrTaskRecord {
        require(freshlyConfirmed) { "页面重建后必须重新确认处理服务" }
        val record = tasks.read(id)
        require(record.binding == binding)
        require(record.localPhase in PENDING_START_PHASES) { "只有尚未确认创建的任务可以按原标识核对" }
        val request = StartNoteAsrRequest(
            consent = record.destination,
            expectedUserId = record.expectedUserId,
            language = record.language,
            taskId = record.taskId,
            versionId = record.versionId,
        )
        return sendStart(id, request)
    }

    suspend fun segments(id: String, pageSize: Int = 20): NoteAsrTaskRecord {
        require(pageSize in 1..20)
        val record = tasks.read(id)
        require(record.binding == binding)
        require(record.task != null) { "尚无已确认任务，不能读取逐段结果" }
        val (task, segments) = readStableSegmentIndexes(id, pageSize = pageSize)
        tasks.mergeSegments(
            id, segments, task.totalSegments, expectedTaskRevision = task.revision,
        )
        return tasks.read(id)
    }

    suspend fun stop(id: String): NoteAsrTaskRecord {
        val record = tasks.read(id)
        require(record.binding == binding && record.task != null)
        val remote = data(api.stopNoteAsrTask(id))
        require(remote.taskId == id)
        return tasks.importRemote(remote, binding, ownerName, localMaterial(remote.versionId))
    }

    suspend fun retry(
        id: String,
        segmentIndexes: List<Int>,
        duplicateChargeConfirmed: Boolean,
    ): NoteAsrTaskRecord {
        require(duplicateChargeConfirmed) { "重试前必须确认可能再次收费" }
        require(segmentIndexes.isNotEmpty() && segmentIndexes.size <= 5_000 &&
            segmentIndexes.distinct().size == segmentIndexes.size)
        val existingRecord = tasks.read(id)
        require(existingRecord.binding == binding)
        get(id)
        val record = reconcilePendingSegmentOperations(id, segmentIndexes.toSet())
        require(record.pendingRetry?.requiresExplicitReplay() != true) {
            "已有待核对的重试请求；必须核对原请求，不能用新选择的片段覆盖"
        }
        val task = record.task ?: throw NoteAsrTaskMissingException("尚无已确认任务")
        val known = record.segments.associateBy { it.index }
        require(segmentIndexes.all { index ->
            val segment = known[index]
            segment != null && record.isRetryEligible(segment)
        }) { "只能选择明确失败或未知的片段；成功、排队或运行中的片段不可重选" }
        val existing = record.pendingRetry?.takeIf { it.phase != NoteAsrIntentPhase.Rejected }
        val intent = existing?.takeIf {
            it.expectedRevision == task.revision && it.segmentIndexes == segmentIndexes
        } ?: NoteAsrRetryIntent(
            retryId = newNoteId(),
            expectedRevision = task.revision,
            segmentIndexes = segmentIndexes,
            createdAtMillis = System.currentTimeMillis(),
        )
        tasks.update(id) {
            it.copy(
                pendingRetry = intent.copy(phase = NoteAsrIntentPhase.Submitting),
                lastProblem = null,
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
        return sendRetry(id, intent)
    }

    suspend fun retranscribeSegment(
        id: String,
        segmentIndex: Int,
        destination: AiAsrDestinationConsent?,
        route: NoteAsrRouteConsent,
    ): NoteAsrTaskRecord {
        val existing = tasks.read(id)
        require(existing.binding == binding)
        get(id)
        val record = reconcilePendingSegmentOperations(id, setOf(segmentIndex))
        val task = record.task ?: throw NoteAsrTaskMissingException("尚无已确认任务")
        val segment = record.segments.firstOrNull { it.index == segmentIndex }
            ?: throw NoteAsrTaskMissingException("尚未读取这个片段")
        val pendingForSegment = record.pendingRetranscriptionFor(segmentIndex)
        require(pendingForSegment?.blocksAnotherSubmission != true) {
            "上一条单片重转结果仍待核对，请刷新原任务后再操作"
        }
        require(record.canRetranscribeSegment(segment)) { "当前片段不能重新转写" }
        require(route.confirmed && route.configRevision.isNotBlank() && route.consentVersion.isNotBlank())
        require((route.route == "local") == (destination == null)) { "本机与云端目标不匹配" }
        require(route.executionMode != "batch" || route.route == "cloud-multimodal") {
            "Batch 仅支持 MiMo 多模态云端路由"
        }
        require(route.executionMode != "batch" || route.batchScopeConfirmed == true) {
            "提交 Batch 前必须确认本片范围与计费方式"
        }
        val retryId = UUID.randomUUID().toString()
        require(retryId != id)
        val intent = NoteAsrRetranscriptionIntent(
            taskId = id,
            segmentIndex = segmentIndex,
            retryId = retryId,
            expectedRevision = task.revision,
            destination = destination,
            route = route,
            phase = NoteAsrIntentPhase.Submitting,
            createdAtMillis = System.currentTimeMillis(),
        )
        val claimedRecord = tasks.update(id) { current ->
            val currentTask = current.task
                ?: throw NoteAsrTaskMissingException("尚无已确认任务")
            require(currentTask.taskId == intent.taskId && currentTask.revision == intent.expectedRevision) {
                "原转写任务修订已变化，请刷新后重新核对片段"
            }
            val currentSegment = current.segments.singleOrNull { it.index == intent.segmentIndex }
                ?: throw NoteAsrTaskMissingException("尚未读取这个片段")
            val currentPending = current.pendingRetranscriptionFor(intent.segmentIndex)
            require(current.canRetranscribeSegment(currentSegment) &&
                currentPending?.blocksAnotherSubmission != true) {
                "原片段已有重转操作或状态已变化，请刷新后核对"
            }
            current.withPendingRetranscription(intent).copy(
                lastProblem = null,
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
        return sendRetranscription(intent, claimedRecord)
    }

    private suspend fun sendRetranscription(
        intent: NoteAsrRetranscriptionIntent,
        original: NoteAsrTaskRecord,
    ): NoteAsrTaskRecord {
        val originalTask = original.task ?: throw NoteAsrTaskMissingException("尚无已确认任务")
        require(original.taskId == intent.taskId && originalTask.taskId == intent.taskId &&
            originalTask.revision == intent.expectedRevision) {
            "重新转写操作与原任务身份或修订不匹配"
        }
        require(original.segments.singleOrNull { it.index == intent.segmentIndex } != null) {
            "重新转写操作与原片段入口不匹配"
        }
        val request = RetryNoteAsrRequest(
            acknowledgePossibleDuplicateCharge = true,
            consent = intent.destination,
            expectedRevision = intent.expectedRevision,
            expectedUserId = original.expectedUserId,
            retryId = intent.retryId,
            route = intent.route,
            segmentIndexes = listOf(intent.segmentIndex),
        )
        try {
            val response = api.retranscribeNoteAsrSegment(intent.taskId, intent.segmentIndex, request)
            if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
            val child = response.data ?: throw IOException("服务器未返回重新转写任务")
            require(child.taskId == intent.retryId && child.sourceSegmentIndex == intent.segmentIndex &&
                child.noteId == original.noteId && child.versionId == original.versionId) {
                "服务器返回的重新转写任务与原片段不一致"
            }
            import(child)
            tasks.update(intent.taskId) {
                it.replacePendingRetranscription(intent.copy(phase = NoteAsrIntentPhase.Accepted)).copy(
                    lastProblem = null,
                    updatedAtMillis = System.currentTimeMillis(),
                )
            }
            get(intent.taskId)
            val refreshed = reloadSegmentPreservingCachedTranscript(
                intent.taskId, intent.segmentIndex, original.segments,
            )
            return clearAcceptedRetranscriptionWhenVisible(refreshed, intent)
        } catch (error: Exception) {
            val phase = when {
                error is NoteAsrRequestRejectedException -> NoteAsrIntentPhase.Rejected
                error is HttpException && error.code() in setOf(401, 403) -> NoteAsrIntentPhase.NeedsLogin
                error is HttpException && error.code() !in setOf(408, 429) && error.code() < 500 ->
                    NoteAsrIntentPhase.Rejected
                else -> NoteAsrIntentPhase.VerificationPending
            }
            tasks.update(intent.taskId) {
                it.replacePendingRetranscription(intent.copy(phase = phase)).copy(
                    lastProblem = if (phase == NoteAsrIntentPhase.VerificationPending)
                        "请求回执未知。先查询子任务 ${intent.retryId}；查询不到且原任务与片段入口仍匹配时，按同一 retryId 重放。"
                    else error.message?.takeIf(String::isNotBlank) ?: "单片重转没有开始",
                    updatedAtMillis = System.currentTimeMillis(),
                )
            }
            throw error
        }
    }

    suspend fun replayRetranscription(id: String, segmentIndex: Int): NoteAsrTaskRecord {
        val before = tasks.read(id)
        require(before.binding == binding)
        val intent = before.pendingRetranscriptionFor(segmentIndex)
            ?: throw NoteAsrTaskMissingException("没有待核对的单片重转操作")
        require(intent.taskId == id && intent.segmentIndex == segmentIndex &&
            intent.phase in setOf(
                NoteAsrIntentPhase.Prepared,
                NoteAsrIntentPhase.Submitting,
                NoteAsrIntentPhase.VerificationPending,
                NoteAsrIntentPhase.Accepted,
            )) { "单片重转操作身份已变化，不能重放" }
        val originalTask = before.task ?: throw NoteAsrTaskMissingException("尚无已确认任务")
        require(originalTask.taskId == intent.taskId &&
            before.segments.singleOrNull { it.index == segmentIndex } != null) {
            "原转写任务或片段入口与待核对操作不匹配"
        }

        val existingChild = try {
            data(api.getNoteAsrTask(intent.retryId))
        } catch (error: HttpException) {
            if (error.code() == 404) null else throw error
        }
        if (existingChild != null) {
            require(existingChild.taskId == intent.retryId &&
                existingChild.sourceSegmentIndex == segmentIndex &&
                existingChild.noteId == before.noteId && existingChild.versionId == before.versionId) {
                "已找到的重转子任务与原任务或片段入口不匹配"
            }
            import(existingChild)
            tasks.update(id) { current ->
                val pending = current.pendingRetranscriptionFor(segmentIndex)
                    ?: throw NoteAsrTaskMissingException("待核对的重转操作已被移除")
                require(pending?.retryId == intent.retryId) { "待核对的重转操作已被替换" }
                current.replacePendingRetranscription(
                    pending.copy(phase = NoteAsrIntentPhase.Accepted),
                ).copy(lastProblem = null, updatedAtMillis = System.currentTimeMillis())
            }
            return reconcilePendingSegmentOperations(id, setOf(segmentIndex))
        }

        val latestTask = data(api.getNoteAsrTask(id))
        require(latestTask.taskId == id && latestTask.noteId == before.noteId &&
            latestTask.versionId == before.versionId) { "服务器返回的原任务身份已变化" }
        val refreshed = tasks.importRemote(latestTask, binding, ownerName, localMaterial(latestTask.versionId))
        val withSegment = refreshSegmentIndexes(id, setOf(segmentIndex))
        val segment = withSegment.segments.singleOrNull { it.index == segmentIndex }
            ?: throw NoteAsrTaskMissingException("原任务没有返回待核对片段")
        if (segment.retranscriptionTaskId == intent.retryId) {
            return clearAcceptedRetranscriptionWhenVisible(withSegment, intent)
        }
        if (segment.isNoContentMarked()) {
            return tasks.update(id) { current ->
                require(current.pendingRetranscriptionFor(segmentIndex)?.retryId == intent.retryId) {
                    "待核对的重转操作已被替换"
                }
                current.removePendingRetranscription(intent.retryId).copy(
                    lastProblem = null, updatedAtMillis = System.currentTimeMillis(),
                )
            }
        }
        if (refreshed.task?.revision != intent.expectedRevision ||
            withSegment.task?.revision != intent.expectedRevision) {
            rejectPendingRetranscription(
                id, intent, "原任务修订已变化；旧片段重转请求已结束，请刷新后重新确认",
            )
        }
        if (!(segment.retranscriptionTaskId == null && !segment.isRetranscriptionRunning() &&
            segment.pendingTranscript.isNullOrBlank() &&
            (segment.status.equals("Succeeded", ignoreCase = true) ||
                segment.status.equals("Incomplete", ignoreCase = true) ||
                segment.awaitingExplicitRetranscription == true))) {
            rejectPendingRetranscription(
                id, intent, "原片段入口状态已变化；旧片段重转请求已结束，请刷新后重新确认",
            )
        }
        val replaying = tasks.update(id) { current ->
            val pending = current.pendingRetranscriptionFor(segmentIndex)
                ?: throw NoteAsrTaskMissingException("待核对的重转操作已被移除")
            require(pending.retryId == intent.retryId &&
                current.task?.taskId == id && current.task.revision == intent.expectedRevision) {
                "原任务或待核对操作已变化，不能重放单片重转"
            }
            current.replacePendingRetranscription(
                pending.copy(phase = NoteAsrIntentPhase.Submitting),
            ).copy(lastProblem = null, updatedAtMillis = System.currentTimeMillis())
        }
        return sendRetranscription(intent.copy(phase = NoteAsrIntentPhase.Submitting), replaying)
    }

    private fun rejectPendingRetranscription(
        id: String,
        intent: NoteAsrRetranscriptionIntent,
        reason: String,
    ): Nothing {
        tasks.update(id) { current ->
            val pending = current.pendingRetranscriptionFor(intent.segmentIndex)
                ?: throw NoteAsrTaskMissingException("待核对的重转操作已被移除")
            require(pending.retryId == intent.retryId) { "待核对的重转操作已被替换" }
            current.replacePendingRetranscription(pending.copy(phase = NoteAsrIntentPhase.Rejected))
                .copy(lastProblem = reason, updatedAtMillis = System.currentTimeMillis())
        }
        throw NoteAsrTaskMissingException(reason)
    }

    private fun clearAcceptedRetranscriptionWhenVisible(
        record: NoteAsrTaskRecord,
        intent: NoteAsrRetranscriptionIntent,
    ): NoteAsrTaskRecord {
        val segment = record.segments.firstOrNull { it.index == intent.segmentIndex }
        if (segment?.retranscriptionTaskId != intent.retryId) return record
        return tasks.update(intent.taskId) {
            it.removePendingRetranscription(intent.retryId).copy(updatedAtMillis = System.currentTimeMillis())
        }
    }

    suspend fun resolveTranscriptResult(
        id: String,
        segmentIndex: Int,
        choice: String,
        displayedRevision: String,
        displayedResultIdentity: String,
    ): NoteAsrTaskRecord {
        require(choice == "current" || choice == "new")
        val existingRecord = tasks.read(id)
        require(existingRecord.binding == binding)
        val pendingChoice = existingRecord.pendingTranscriptResult
        if (pendingChoice?.requiresVerification == true) {
            require(pendingChoice.segmentIndex == segmentIndex && pendingChoice.choice == choice) {
                "上一条结果选择回执仍待核对，请先核对原操作"
            }
            return replayTranscriptResult(id)
        }
        get(id)
        val record = reconcilePendingSegmentOperations(id, setOf(segmentIndex))
        val task = record.task ?: throw NoteAsrTaskMissingException("尚无已确认任务")
        val segment = record.segments.firstOrNull { it.index == segmentIndex }
            ?: throw NoteAsrTaskMissingException("尚未读取这个片段")
        require(!segment.isNoContentMarked()) { "片段已由用户标记为无内容，不能应用旧转写候选" }
        require(!segment.pendingTranscript.isNullOrBlank()) { "这个片段没有待核对的新转写" }
        require(task.revision == displayedRevision && segment.transcriptCandidateIdentity() == displayedResultIdentity) {
            "任务修订或候选转写已变化，请刷新后重新比较"
        }
        val existing = record.pendingTranscriptResult
        require(existing?.requiresVerification != true ||
            (existing.segmentIndex == segmentIndex && existing.choice == choice)) {
            "上一条结果选择回执仍待核对，请先核对原任务"
        }
        val resultIdentity = segment.transcriptCandidateIdentity()
        val intent = existing?.takeIf { it.phase != NoteAsrIntentPhase.Rejected }
            ?: NoteAsrTranscriptResultIntent(
                segmentIndex = segmentIndex,
                operationId = UUID.randomUUID().toString(),
                expectedRevision = task.revision,
                resultIdentity = resultIdentity,
                choice = choice,
                createdAtMillis = System.currentTimeMillis(),
            )
        require(intent.segmentIndex == segmentIndex && intent.choice == choice &&
            intent.expectedRevision == task.revision && intent.resultIdentity == resultIdentity) {
            "待核对结果或任务修订已变化，请刷新后重新选择"
        }
        return submitTranscriptResult(id, record, intent.copy(phase = NoteAsrIntentPhase.Submitting))
    }

    suspend fun replayTranscriptResult(id: String): NoteAsrTaskRecord {
        val record = tasks.read(id)
        require(record.binding == binding)
        val intent = record.pendingTranscriptResult
            ?: throw NoteAsrTaskMissingException("没有待核对的转写结果选择")
        require(intent.requiresVerification)
        val segment = record.segments.firstOrNull { it.index == intent.segmentIndex }
            ?: throw NoteAsrTaskMissingException("尚未读取这个片段")
        val task = record.task ?: throw NoteAsrTaskMissingException("尚无已确认任务")
        require(!segment.isNoContentMarked()) { "片段已由用户标记为无内容，旧转写选择已结束" }
        require(task.revision == intent.expectedRevision &&
            segment.transcriptCandidateIdentity() == intent.resultIdentity) {
            "任务或待核对结果已变化，请先刷新原任务"
        }
        return submitTranscriptResult(id, record, intent.copy(phase = NoteAsrIntentPhase.Submitting))
    }

    private suspend fun submitTranscriptResult(
        id: String,
        record: NoteAsrTaskRecord,
        intent: NoteAsrTranscriptResultIntent,
    ): NoteAsrTaskRecord {
        tasks.update(id) {
            it.copy(pendingTranscriptResult = intent, lastProblem = null, updatedAtMillis = System.currentTimeMillis())
        }
        try {
            val response = api.resolveNoteAsrSegmentTranscript(id, intent.segmentIndex,
                NoteAsrSegmentResultRequest(
                    choice = intent.choice,
                    expectedRevision = intent.expectedRevision,
                    expectedUserId = record.expectedUserId,
                    operationId = intent.operationId,
                ))
            if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
            val remote = response.data ?: throw IOException("服务器未返回转写结果选择回执")
            require(remote.taskId == id && remote.noteId == record.noteId && remote.versionId == record.versionId) {
                "服务器返回的转写结果选择与原任务不一致"
            }
            import(remote)
            tasks.update(id) {
                it.copy(
                    pendingTranscriptResult = null,
                    locallyPreservedPendingTranscriptRevisions = it.locallyPreservedPendingTranscriptRevisions - intent.segmentIndex,
                    lastProblem = null,
                    updatedAtMillis = System.currentTimeMillis(),
                )
            }
            return reloadSegmentPreservingCachedTranscript(id, intent.segmentIndex, record.segments)
        } catch (error: Exception) {
            val phase = when {
                error is NoteAsrRequestRejectedException -> NoteAsrIntentPhase.Rejected
                error is HttpException && error.code() in setOf(401, 403) -> NoteAsrIntentPhase.NeedsLogin
                error is HttpException && error.code() !in setOf(408, 429) && error.code() < 500 ->
                    NoteAsrIntentPhase.Rejected
                else -> NoteAsrIntentPhase.VerificationPending
            }
            tasks.update(id) {
                it.copy(
                    pendingTranscriptResult = intent.copy(phase = phase),
                    lastProblem = if (phase == NoteAsrIntentPhase.VerificationPending)
                        "结果选择回执未知。请刷新核对这个片段，不会改用其他选择。"
                    else error.message?.takeIf(String::isNotBlank) ?: "转写结果选择没有完成",
                    updatedAtMillis = System.currentTimeMillis(),
                )
            }
            throw error
        }
    }

    suspend fun reconcilePendingSegmentOperations(
        id: String,
        additionalSegmentIndexes: Set<Int> = emptySet(),
        segmentsAlreadyLoaded: Boolean = false,
    ): NoteAsrTaskRecord {
        val before = tasks.read(id)
        require(before.binding == binding)
        val retranscriptions = before.allPendingRetranscriptions()
        val segmentIndexes = retranscriptions.mapTo(mutableSetOf()) { it.segmentIndex }
        before.pendingTranscriptResult?.let { segmentIndexes += it.segmentIndex }
        segmentIndexes += additionalSegmentIndexes
        val current = if (segmentsAlreadyLoaded) tasks.read(id) else refreshSegmentIndexes(id, segmentIndexes)
        val visibleRetryIds = retranscriptions.filter { intent ->
            current.segments.firstOrNull { it.index == intent.segmentIndex }?.retranscriptionTaskId == intent.retryId
        }.mapTo(mutableSetOf()) { it.retryId }
        if (visibleRetryIds.isNotEmpty()) {
            tasks.update(id) { record ->
                visibleRetryIds.fold(record) { pending, retryId -> pending.removePendingRetranscription(retryId) }
                    .copy(updatedAtMillis = System.currentTimeMillis())
            }
        }
        val afterRetranscription = tasks.read(id)
        val resultIntent = afterRetranscription.pendingTranscriptResult ?: return afterRetranscription
        val resultSegment = afterRetranscription.segments.firstOrNull { it.index == resultIntent.segmentIndex }
        val taskRevision = afterRetranscription.task?.revision
        if (resultSegment == null || resultSegment.isNoContentMarked() || resultSegment.pendingTranscript.isNullOrBlank() ||
            resultSegment.transcriptCandidateIdentity() != resultIntent.resultIdentity ||
            taskRevision != resultIntent.expectedRevision) {
            tasks.update(id) { it.copy(pendingTranscriptResult = null, updatedAtMillis = System.currentTimeMillis()) }
        }
        return tasks.read(id)
    }

    suspend fun markNoContent(id: String, segmentIndex: Int): NoteAsrTaskRecord =
        applySegmentDisposition(id, segmentIndex, "no-content") { taskId, index, request ->
            api.markNoteAsrSegmentNoContent(taskId, index, request)
        }

    suspend fun restoreNoContent(id: String, segmentIndex: Int): NoteAsrTaskRecord =
        applySegmentDisposition(id, segmentIndex, "restore-no-content") { taskId, index, request ->
            api.restoreNoteAsrSegmentNoContent(taskId, index, request)
        }

    private suspend fun applySegmentDisposition(
        id: String,
        segmentIndex: Int,
        action: String,
        send: suspend (String, Int, NoteAsrSegmentDispositionRequest) -> NoteAsrTaskDtoApiResponse,
    ): NoteAsrTaskRecord {
        val existingRecord = tasks.read(id)
        require(existingRecord.binding == binding)
        get(id)
        val record = reconcilePendingSegmentOperations(id, setOf(segmentIndex))
        val task = record.task ?: throw NoteAsrTaskMissingException("尚无已确认任务")
        require(record.segments.any { it.index == segmentIndex }) { "尚未读取这个片段" }
        val request = NoteAsrSegmentDispositionRequest(
            expectedRevision = task.revision,
            expectedUserId = record.expectedUserId,
            operationId = stableSegmentOperationId(id, segmentIndex, task.revision, action),
        )
        val response = send(id, segmentIndex, request)
        if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
        val remote = response.data ?: throw IOException("服务器未返回片段处理结果")
        require(remote.taskId == id && remote.noteId == record.noteId && remote.versionId == record.versionId) {
            "服务器返回的片段处理结果与原任务不一致"
        }
        import(remote)
        val refreshed = reloadSegmentPreservingCachedTranscript(
            id, segmentIndex, record.segments,
            explicitDispositionChangeIndexes = setOf(segmentIndex),
            dispositionResponseRevision = remote.revision,
        )
        if (action == "no-content" && refreshed.segments.singleOrNull { it.index == segmentIndex }
                ?.isNoContentMarked() == true &&
            refreshed.pendingTranscriptResult?.segmentIndex == segmentIndex) {
            return tasks.update(id) { current ->
                current.copy(pendingTranscriptResult = null, updatedAtMillis = System.currentTimeMillis())
            }
        }
        return refreshed
    }

    private suspend fun reloadSegmentPreservingCachedTranscript(
        id: String,
        segmentIndex: Int,
        cachedSegments: List<NoteAsrSegmentDto>,
        explicitDispositionChangeIndexes: Set<Int> = emptySet(),
        dispositionResponseRevision: String? = null,
    ): NoteAsrTaskRecord {
        val loadedSegments: List<NoteAsrSegmentDto>
        val loadedTask: NoteAsrTaskDto
        if (dispositionResponseRevision == null) {
            val loaded = refreshSegmentIndexes(id, setOf(segmentIndex), explicitDispositionChangeIndexes)
            loadedTask = checkNotNull(loaded.task)
            loadedSegments = loaded.segments
        } else {
            var stableTask: NoteAsrTaskDto? = null
            var stableSegments: List<NoteAsrSegmentDto>? = null
            var attemptsRemaining = 3
            while (stableTask == null && attemptsRemaining > 0) {
                attemptsRemaining--
                val beforeTask = tasks.read(id).task
                    ?: throw NoteAsrTaskMissingException("尚无已确认任务")
                val page = fetchSegmentIndexes(id, beforeTask, setOf(segmentIndex))
                val afterTask = get(id)
                if (afterTask.revision == beforeTask.revision &&
                    afterTask.totalSegments == beforeTask.totalSegments) {
                    stableTask = afterTask
                    stableSegments = page
                    break
                }
            }
            loadedTask = stableTask
                ?: throw IOException("原任务修订在读取片段期间持续变化，请刷新后重新核对")
            loadedSegments = checkNotNull(stableSegments)
        }

        val incoming = loadedSegments.firstOrNull { it.index == segmentIndex }
            ?: throw NoteAsrTaskMissingException("服务器没有返回第 ${segmentIndex + 1} 段转写")
        val old = cachedSegments.firstOrNull { it.index == segmentIndex }
        val preserveCurrentTranscript = old != null && incoming.transcript == null &&
            (incoming.isNoContentMarked() || incoming.awaitingExplicitRetranscription == true ||
                incoming.status.equals("Retranscribing", ignoreCase = true))
        val preserveDispositionSnapshot = old != null && dispositionResponseRevision != null &&
            loadedTask.revision == dispositionResponseRevision
        val preservesPendingCandidate = preserveDispositionSnapshot &&
            old?.pendingTranscript?.isNotBlank() == true && incoming.pendingTranscript.isNullOrBlank()
        val preservesCurrentTranscript = preserveCurrentTranscript ||
            (preserveDispositionSnapshot && incoming.transcript == null)
        val preserved = if (preserveCurrentTranscript || preserveDispositionSnapshot) {
            val previous = checkNotNull(old)
            incoming.copy(
                transcript = if (preservesCurrentTranscript) previous.transcript else incoming.transcript,
                sentences = if (preservesCurrentTranscript || incoming.transcript == previous.transcript) {
                    incoming.sentences ?: previous.sentences
                } else incoming.sentences,
                pendingTranscript = if (preserveDispositionSnapshot) {
                    incoming.pendingTranscript?.takeIf(String::isNotBlank) ?: previous.pendingTranscript
                } else incoming.pendingTranscript,
                pendingSentences = if (preserveDispositionSnapshot) {
                    incoming.pendingSentences?.takeIf { it.isNotEmpty() } ?: previous.pendingSentences
                } else incoming.pendingSentences,
                pendingSentenceTimelineHasGaps = if (preserveDispositionSnapshot) {
                    incoming.pendingSentenceTimelineHasGaps ?: previous.pendingSentenceTimelineHasGaps
                } else incoming.pendingSentenceTimelineHasGaps,
                pendingSentenceTimelineHasOverlaps = if (preserveDispositionSnapshot) {
                    incoming.pendingSentenceTimelineHasOverlaps ?: previous.pendingSentenceTimelineHasOverlaps
                } else incoming.pendingSentenceTimelineHasOverlaps,
                pendingSentenceTimelineIssue = if (preserveDispositionSnapshot) {
                    incoming.pendingSentenceTimelineIssue ?: previous.pendingSentenceTimelineIssue
                } else incoming.pendingSentenceTimelineIssue,
                receiptKind = if (preserveDispositionSnapshot) {
                    incoming.receiptKind ?: previous.receiptKind
                } else incoming.receiptKind,
                transcriptEditing = previous.transcriptEditing ?: incoming.transcriptEditing,
                transcriptResultIdentity = if (preserveDispositionSnapshot) {
                    incoming.transcriptResultIdentity ?: previous.transcriptResultIdentity
                } else incoming.transcriptResultIdentity,
                transcriptManuallyModified = if (preservesCurrentTranscript) {
                    previous.transcriptManuallyModified ?: incoming.transcriptManuallyModified
                } else incoming.transcriptManuallyModified,
                transcriptManuallyCleared = if (preservesCurrentTranscript) {
                    previous.transcriptManuallyCleared ?: incoming.transcriptManuallyCleared
                } else incoming.transcriptManuallyCleared,
            )
        } else incoming
        if (dispositionResponseRevision != null) {
            val pendingTranscriptRevisionUpdate = if (preserveDispositionSnapshot) {
                val revision = checkNotNull(dispositionResponseRevision)
                segmentIndex to (if (preservesPendingCandidate) revision else null)
            } else null
            tasks.mergeSegments(
                id, loadedSegments.map { segment ->
                    if (segment.index == segmentIndex) preserved else segment
                },
                loadedTask.totalSegments,
                explicitDispositionChangeIndexes = explicitDispositionChangeIndexes,
                expectedTaskRevision = loadedTask.revision,
                pendingTranscriptRevisionUpdate = pendingTranscriptRevisionUpdate,
            )
            return tasks.read(id)
        }
        if (preserved != incoming) {
            tasks.mergeSegments(
                id, listOf(preserved), loadedTask.totalSegments,
                explicitDispositionChangeIndexes = explicitDispositionChangeIndexes,
                expectedTaskRevision = loadedTask.revision,
            )
        }
        return tasks.read(id)
    }

    private suspend fun refreshSegmentIndexes(
        id: String,
        segmentIndexes: Set<Int>,
        explicitDispositionChangeIndexes: Set<Int> = emptySet(),
    ): NoteAsrTaskRecord {
        val (task, segments) = readStableSegmentIndexes(id, segmentIndexes)
        tasks.mergeSegments(
            id, segments, task.totalSegments,
            explicitDispositionChangeIndexes = explicitDispositionChangeIndexes,
            expectedTaskRevision = task.revision,
        )
        return tasks.read(id)
    }

    private suspend fun readStableSegmentIndexes(
        id: String,
        segmentIndexes: Set<Int>? = null,
        pageSize: Int = 20,
    ): Pair<NoteAsrTaskDto, List<NoteAsrSegmentDto>> {
        var attemptsRemaining = 3
        while (attemptsRemaining > 0) {
            attemptsRemaining--
            val beforeTask = get(id)
            require(beforeTask.totalSegments in 1..5_000)
            require(segmentIndexes == null || segmentIndexes.all { it in 0 until beforeTask.totalSegments }) {
                "片段编号超出当前任务范围"
            }
            val segments = mutableListOf<NoteAsrSegmentDto>()
            var readError: IllegalArgumentException? = null
            try {
                if (segmentIndexes == null) {
                    var offset = 0
                    while (offset < beforeTask.totalSegments) {
                        val page = fetchSegmentPage(id, beforeTask, offset, pageSize)
                        require(page.isNotEmpty()) { "服务器分片分页没有进展" }
                        segments += page
                        offset += page.size
                    }
                } else {
                    val pageOffsets = segmentIndexes.map { (it / pageSize) * pageSize }.distinct().sorted()
                    for (offset in pageOffsets) {
                        segments += fetchSegmentPage(id, beforeTask, offset, pageSize)
                    }
                }
            } catch (error: IllegalArgumentException) {
                readError = error
            }

            val afterTask = get(id)
            val taskStayedStable = afterTask.revision == beforeTask.revision &&
                afterTask.totalSegments == beforeTask.totalSegments
            if (taskStayedStable) {
                readError?.let { throw it }
                return afterTask to segments
            }
        }
        throw IOException("原任务修订在读取片段期间持续变化，请刷新后重新核对")
    }

    private suspend fun fetchSegmentIndexes(
        id: String,
        task: NoteAsrTaskDto,
        segmentIndexes: Set<Int>,
    ): List<NoteAsrSegmentDto> {
        require(segmentIndexes.all { it in 0 until task.totalSegments }) { "片段编号超出当前任务范围" }
        val pageSize = 20
        val pageOffsets = segmentIndexes.map { (it / pageSize) * pageSize }.distinct().sorted()
        val segments = mutableListOf<NoteAsrSegmentDto>()
        for (offset in pageOffsets) {
            segments += fetchSegmentPage(id, task, offset, pageSize)
        }
        return segments
    }

    private suspend fun fetchSegmentPage(
        id: String,
        task: NoteAsrTaskDto,
        offset: Int,
        pageSize: Int,
    ): List<NoteAsrSegmentDto> {
        val page = data(api.getNoteAsrSegments(id, offset, pageSize))
        val pageEnd = minOf(offset + pageSize, task.totalSegments)
        require(page.offset == offset && page.total == task.totalSegments &&
            page.items.size <= pageSize && page.items.map { it.index }.distinct().size == page.items.size &&
            page.items.all { it.index in offset until pageEnd }) {
            "服务器片段页与当前任务修订不匹配"
        }
        return page.items
    }

    suspend fun replayRetry(id: String, freshlyConfirmed: Boolean): NoteAsrTaskRecord {
        require(freshlyConfirmed) { "核对重试结果前必须重新确认可能再次收费" }
        val record = tasks.read(id)
        require(record.binding == binding)
        val retry = record.pendingRetry ?: throw NoteAsrTaskMissingException("没有待核对的重试请求")
        require(retry.phase in PENDING_START_PHASES)
        tasks.update(id) {
            it.copy(
                pendingRetry = retry.copy(phase = NoteAsrIntentPhase.Submitting),
                lastProblem = null,
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
        return sendRetry(id, retry)
    }

    private suspend fun sendStart(id: String, request: StartNoteAsrRequest): NoteAsrTaskRecord {
        tasks.update(id) {
            it.copy(localPhase = NoteAsrIntentPhase.Submitting, lastProblem = null,
                updatedAtMillis = System.currentTimeMillis())
        }
        try {
            val response = api.startNoteAsrTask(request)
            if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
            val remote = response.data ?: throw IOException("服务器未返回已保存的任务")
            require(remote.taskId == request.taskId && remote.versionId == request.versionId &&
                remote.destination == request.consent)
            return tasks.importRemote(remote, binding, ownerName, localMaterial(remote.versionId))
        } catch (error: Throwable) {
            markStartFailure(id, error)
            throw error
        }
    }

    private suspend fun sendRetry(id: String, retry: NoteAsrRetryIntent): NoteAsrTaskRecord {
        val record = tasks.read(id)
        record.task ?: throw NoteAsrTaskMissingException("尚无已确认任务")
        val request = RetryNoteAsrRequest(
            acknowledgePossibleDuplicateCharge = true,
            consent = record.destination,
            expectedRevision = retry.expectedRevision,
            expectedUserId = record.expectedUserId,
            retryId = retry.retryId,
            segmentIndexes = retry.segmentIndexes,
        )
        try {
            val response = api.retryNoteAsrTask(id, request)
            if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
            val remote = response.data ?: throw IOException("服务器未返回恢复后的任务")
            require(remote.taskId == id && remote.destination == record.destination)
            val imported = tasks.importRemote(remote, binding, ownerName, localMaterial(remote.versionId))
            return if (imported.pendingRetry == null) imported else tasks.update(id) {
                it.copy(pendingRetry = null, lastProblem = null, updatedAtMillis = System.currentTimeMillis())
            }
        } catch (error: Throwable) {
            tasks.update(id) {
                it.copy(
                    pendingRetry = retry.copy(phase = retryFailurePhase(error)),
                    localPhase = if (error is HttpException && error.code() in setOf(401, 403))
                        NoteAsrIntentPhase.NeedsLogin else it.localPhase,
                    lastProblem = retryProblem(error),
                    updatedAtMillis = System.currentTimeMillis(),
                )
            }
            throw error
        }
    }

    private suspend fun markStartFailure(id: String, error: Throwable) {
        val phase = when {
            error is NoteAsrRequestRejectedException -> NoteAsrIntentPhase.Rejected
            error is HttpException && error.code() in setOf(401, 403) -> NoteAsrIntentPhase.NeedsLogin
            error is HttpException && error.code() !in setOf(408, 429) && error.code() < 500 ->
                NoteAsrIntentPhase.Rejected
            else -> NoteAsrIntentPhase.VerificationPending
        }
        tasks.update(id) {
            it.copy(
                localPhase = phase,
                lastProblem = startProblem(error, phase),
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
    }

    private fun retryFailurePhase(error: Throwable): NoteAsrIntentPhase = when {
        error is NoteAsrRequestRejectedException -> NoteAsrIntentPhase.Rejected
        error is HttpException && error.code() in setOf(401, 403) -> NoteAsrIntentPhase.NeedsLogin
        error is HttpException && error.code() !in setOf(408, 429) && error.code() < 500 ->
            NoteAsrIntentPhase.Rejected
        else -> NoteAsrIntentPhase.VerificationPending
    }

    private fun startProblem(error: Throwable, phase: NoteAsrIntentPhase): String = when {
        phase == NoteAsrIntentPhase.NeedsLogin ->
            "登录已失效或当前账号不能访问这项转写；已保存材料和任务记录保留。"
        phase == NoteAsrIntentPhase.Rejected ->
            (error.message?.takeIf(String::isNotBlank) ?: "服务器拒绝了该转写任务") + "；没有改用新稿或另建任务。"
        else -> "请求可能已经发出，但结果还没确认。请刷新核对原任务，不会自动再次发送。"
    }

    private fun retryProblem(error: Throwable): String = when {
        error is NoteAsrRequestRejectedException ->
            (error.message?.takeIf(String::isNotBlank) ?: "服务器没有接受这次重试") + "；已完成内容保留。"
        error is HttpException && error.code() in setOf(401, 403) ->
            "登录已失效或当前账号不能重试该任务；原任务和已完成内容保留。"
        else -> "重试结果还没确认。请先核对原任务进度，不会自动再次发送。"
    }

    private fun localMaterial(versionId: String): NoteMaterialInput? =
        runCatching { materials.read(versionId) }.getOrNull()

    private fun stableSegmentOperationId(
        taskId: String,
        segmentIndex: Int,
        revision: String,
        action: String,
    ): String = UUID.nameUUIDFromBytes(
        listOf(taskId, segmentIndex.toString(), revision, action).joinToString("\u0000")
            .toByteArray(Charsets.UTF_8),
    ).toString()

    private fun data(response: NoteAsrTaskDtoApiResponse): NoteAsrTaskDto {
        if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
        return response.data ?: throw IOException("服务器未返回任务")
    }

    private fun data(response: NoteAsrTaskDtoIReadOnlyListApiResponse): List<NoteAsrTaskDto> {
        if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
        return response.data.orEmpty()
    }

    private fun data(response: NoteAsrSegmentsDtoApiResponse): com.pim.core.contract.NoteAsrSegmentsDto {
        if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
        return response.data ?: throw IOException("服务器未返回逐段结果")
    }

    private fun data(response: NoteAsrSourcesSnapshotDtoApiResponse): NoteAsrSourcesSnapshotDto {
        if (response.code != 0) throw NoteAsrRequestRejectedException(response.message)
        return response.data ?: throw IOException("服务器没有返回已保存材料信息")
    }

    private companion object {
        val PENDING_START_PHASES = setOf(
            NoteAsrIntentPhase.Prepared,
            NoteAsrIntentPhase.Submitting,
            NoteAsrIntentPhase.VerificationPending,
        )
    }
}
