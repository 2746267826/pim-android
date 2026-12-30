package com.pim.app.notes

import com.pim.core.network.BoundUploadSession
import com.pim.core.network.UploadSessionChangedException
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException

data class NoteArtifactTarget(
    val binding: BoundUploadSession,
    val ownerName: String,
)

fun interface NoteArtifactTransportFactory {
    fun create(target: NoteArtifactTarget): NoteArtifactTransport
}

data class NoteArtifactRepositoryState(
    val loaded: Boolean = false,
    val syncing: Boolean = false,
    val noteId: String? = null,
    val materialVersionId: String? = null,
    val taskBinding: BoundUploadSession? = null,
    val tasks: List<NoteArtifactTaskRecord> = emptyList(),
    val drafts: List<NoteArtifactDraft> = emptyList(),
    val destinations: List<NoteArtifactDestination> = emptyList(),
    val destinationProblem: String? = null,
    val destinationBinding: BoundUploadSession? = null,
    val artifactBinding: BoundUploadSession? = null,
    val artifactRefs: Map<NoteArtifactKind, NoteArtifactArtifactRefProjection> = emptyMap(),
    val versions: Map<NoteArtifactKind, List<NoteArtifactVersionProjection>> = emptyMap(),
    val selectedTaskId: String? = null,
    val detail: NoteArtifactTaskDetail? = null,
    val message: String? = null,
    val loadFailed: Boolean = false,
)

/**
 * Owner/server-bound orchestration for durable derived-task intents, local
 * drafts, explicit server revisions and candidate history. Transport calls are
 * supplied by the generated-contract client; this class holds no wire types.
 */
class NoteArtifactRepository(
    private val tasks: NoteArtifactTaskStore,
    private val drafts: NoteArtifactDraftStore,
    private val materials: NoteMaterialStore,
    private val targetProvider: () -> NoteArtifactTarget?,
    private val factory: NoteArtifactTransportFactory,
) {
    private val initialization = Mutex()
    private val sync = Mutex()
    private val retrySelectedStepsMutex = Mutex()
    private val refreshGeneration = AtomicLong()
    private val mutableState = MutableStateFlow(NoteArtifactRepositoryState())
    val state = mutableState.asStateFlow()

    suspend fun initialize() = withContext(Dispatchers.IO) {
        initialization.withLock {
            if (state.value.loaded) return@withLock
            publish()
        }
    }

    /**
     * Reads only the current owner/server catalogue, tasks and drafts. Material
     * or account changes never re-target the screen to another owner's data.
     */
    suspend fun refresh(
        noteId: String,
        materialVersionId: String? = null,
        selectedTaskId: String? = null,
    ) = withContext(Dispatchers.IO) {
        val requestGeneration = refreshGeneration.incrementAndGet()
        val requestedTarget = targetProvider()
        val requestedBinding = requestedTarget?.binding
        val currentState = state.value
        val requestedScopeChanged = requestedTarget == null ||
            currentState.noteId?.let { it != noteId } == true ||
            listOfNotNull(
                currentState.taskBinding,
                currentState.destinationBinding,
                currentState.artifactBinding,
            ).any { it != requestedBinding }
        if (requestedScopeChanged) {
            val scopeMessage = if (requestedTarget == null) {
                "请先登录；旧结果仍保留在本机，不会使用当前或空账号访问。"
            } else null
            mutableState.update {
                it.copy(
                    loaded = true,
                    syncing = requestedTarget != null,
                    noteId = noteId,
                    materialVersionId = null,
                    taskBinding = null,
                    tasks = emptyList(),
                    drafts = emptyList(),
                    destinations = emptyList(),
                    destinationProblem = scopeMessage,
                    destinationBinding = null,
                    artifactBinding = null,
                    artifactRefs = emptyMap(),
                    versions = emptyMap(),
                    selectedTaskId = null,
                    detail = null,
                    message = scopeMessage,
                )
            }
        }
        initialize()
        sync.withLock {
            if (refreshGeneration.get() != requestGeneration) return@withLock
            val previousState = state.value
            val target = targetProvider()
            if (target == null) {
                mutableState.update {
                    it.copy(
                        loaded = true,
                        syncing = false,
                        noteId = noteId,
                        materialVersionId = null,
                        taskBinding = null,
                        tasks = emptyList(),
                        drafts = emptyList(),
                        destinations = emptyList(),
                        destinationProblem = "请先登录；旧结果仍保留在本机，不会使用当前或空账号访问。",
                        destinationBinding = null,
                        artifactBinding = null,
                        artifactRefs = emptyMap(),
                        versions = emptyMap(),
                        selectedTaskId = null,
                        detail = null,
                        message = "请先登录后核对已保存材料和结果整理服务。",
                    )
                }
                return@withLock
            }
            val scopeChanged = previousState.noteId?.let { it != noteId } == true ||
                listOfNotNull(
                    previousState.taskBinding,
                    previousState.destinationBinding,
                    previousState.artifactBinding,
                ).any { it != target.binding }
            mutableState.update { current ->
                val scoped = if (scopeChanged) current.copy(
                    materialVersionId = null,
                    taskBinding = null,
                    tasks = emptyList(),
                    drafts = emptyList(),
                    destinations = emptyList(),
                    destinationProblem = null,
                    destinationBinding = null,
                    artifactBinding = null,
                    artifactRefs = emptyMap(),
                    versions = emptyMap(),
                    selectedTaskId = null,
                    detail = null,
                ) else current
                scoped.copy(loaded = true, syncing = true, noteId = noteId, message = null)
            }
            val isCurrentRefresh = {
                refreshGeneration.get() == requestGeneration && targetProvider()?.binding == target.binding
            }
            fun abandonIfStale() {
                if (refreshGeneration.get() == requestGeneration && targetProvider()?.binding != target.binding) {
                    abandonStaleRefresh(requestGeneration, noteId)
                }
            }
            val transport = factory.create(target)
            var destinationProblem: String? = null
            val destinations = try {
                transport.destinations()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                destinationProblem = describe(error, "读取结果整理服务")
                emptyList()
            }
            if (!isCurrentRefresh()) {
                abandonIfStale()
                return@withLock
            }
            val taskState = runCatching { tasks.load() }
                .getOrElse { NoteArtifactTasksState(loaded = true, loadFailed = true) }
            val inheritedVersionId = materialVersionId ?: previousState.materialVersionId
                ?.takeIf {
                    !scopeChanged && previousState.noteId == noteId &&
                        previousState.taskBinding == target.binding
                }
            val tasksForNote = taskState.tasks
                .filter { it.binding == target.binding && it.noteId == noteId }
                .sortedByDescending { it.updatedAtMillis }
            val currentTasks = if (inheritedVersionId == null) {
                tasksForNote
            } else {
                tasksForNote.filter { it.materialVersionId == inheritedVersionId }
            }
            val chosenTaskId = selectedTaskId?.takeIf { id -> currentTasks.any { it.taskId == id } }
                ?: currentTasks.firstOrNull()?.taskId
            val chosen = currentTasks.firstOrNull { it.taskId == chosenTaskId }
            val fixedVersionId = inheritedVersionId ?: chosen?.materialVersionId

            val canReuseMetadata = previousState.artifactBinding == target.binding &&
                previousState.noteId == noteId &&
                previousState.taskBinding == target.binding &&
                previousState.materialVersionId == fixedVersionId &&
                previousState.artifactRefs.values.all { !it.revision.isNullOrBlank() }
            var refs = if (canReuseMetadata) state.value.artifactRefs else emptyMap()
            var versions = if (canReuseMetadata) state.value.versions else emptyMap()
            var artifactProblem: String? = null
            var metadataLoaded = false
            try {
                val metadata = loadArtifactMetadata(transport, noteId, isCurrentRefresh)
                refs = metadata.refs
                versions = metadata.versions
                metadataLoaded = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                artifactProblem = describeArtifactMetadataProblem(error)
            }
            if (!isCurrentRefresh()) {
                abandonIfStale()
                return@withLock
            }
            var detail: NoteArtifactTaskDetail? = null
            var detailProblem: String? = null
            var displayedTasks = currentTasks
            if (chosen != null) {
                try {
                    detail = transport.detail(chosen.taskId)
                    if (!isCurrentRefresh()) {
                        abandonIfStale()
                        return@withLock
                    }
                    val persisted = tasks.recordRemote(chosen.taskId, detail.view)
                    displayedTasks = currentTasks.map {
                        if (it.taskId == persisted.taskId) persisted else it
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    detailProblem = if (detail != null) {
                        "已读到服务器任务详情，但无法保存最新状态；原任务和本机记录仍保留，" +
                            "不宣称已完成。"
                    } else {
                        describe(error, "读取任务进度与结果")
                    }
                }
            }
            if (!isCurrentRefresh()) {
                abandonIfStale()
                return@withLock
            }
            val partialRefs = detail?.artifacts.orEmpty()
            val needsMetadataRefresh = partialRefs.any { partial ->
                val complete = refs[partial.kind]
                complete == null ||
                    complete.artifactId != partial.artifactId ||
                    complete.revision.isNullOrBlank() ||
                    (partial.headVersionId != null && partial.headVersionId != complete.headVersionId)
            }
            if (needsMetadataRefresh && metadataLoaded) {
                try {
                    val metadata = loadArtifactMetadata(transport, noteId, isCurrentRefresh)
                    refs = metadata.refs
                    versions = metadata.versions
                    artifactProblem = null
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    artifactProblem = describeArtifactMetadataProblem(error)
                }
            }
            if (!isCurrentRefresh()) {
                abandonIfStale()
                return@withLock
            }
            if (partialRefs.any { partial ->
                    val complete = refs[partial.kind]
                    complete == null ||
                        complete.artifactId != partial.artifactId ||
                        complete.revision.isNullOrBlank()
                }
            ) {
                artifactProblem =
                    "任务详情里的结果信息不完整；没有覆盖已有服务器记录，本机稿仍保留。请刷新后重试。"
            }

            val loadedDrafts = if (fixedVersionId != null) {
                runCatching { ensureDrafts(target.binding, noteId, fixedVersionId, refs, versions) }
                    .getOrElse {
                        artifactProblem = it.message ?: "本机结果草稿无法准备"
                        runCatching {
                            drafts.drafts(target.binding).filter { draft ->
                                draft.noteId == noteId && draft.materialVersionId == fixedVersionId
                            }
                        }
                            .getOrDefault(emptyList())
                    }
            } else {
                runCatching { drafts.drafts(target.binding).filter { draft -> draft.noteId == noteId } }
                    .getOrDefault(emptyList())
            }
            if (!isCurrentRefresh()) {
                abandonIfStale()
                return@withLock
            }
            mutableState.update { current ->
                if (!isCurrentRefresh()) return@update current
                current.copy(
                    loaded = true,
                    syncing = false,
                    noteId = noteId,
                    materialVersionId = fixedVersionId,
                    taskBinding = target.binding,
                    tasks = displayedTasks,
                    drafts = loadedDrafts,
                    destinations = destinations,
                    destinationProblem = destinationProblem,
                    destinationBinding = if (destinationProblem == null) target.binding else null,
                    artifactBinding = if (refs.isNotEmpty() &&
                        refs.values.all { !it.revision.isNullOrBlank() }
                    ) {
                        target.binding
                    } else {
                        null
                    },
                    artifactRefs = refs,
                    versions = versions,
                    selectedTaskId = chosenTaskId,
                    detail = detail,
                    message = destinationProblem ?: artifactProblem ?: detailProblem,
                    loadFailed = taskState.loadFailed,
                )
            }
            if (!isCurrentRefresh()) abandonIfStale()
        }
    }

    /**
     * Prepares the durable TaskId before sending, then sends exactly that task.
     * The current destination catalogue and a fresh explicit confirmation are
     * both required; local material snapshots are re-read, never inferred.
     */
    suspend fun start(
        noteId: String,
        materialVersionId: String,
        asrTaskId: String?,
        destination: NoteArtifactDestination,
        freshlyConfirmed: Boolean,
    ): String = withContext(Dispatchers.IO) {
        initialize()
        require(freshlyConfirmed) { "必须明确同意本次模型目标与可能产生的费用" }
        sync.withLock {
            val target = targetProvider() ?: error("请先登录")
            check(state.value.destinationBinding == target.binding) {
                "账号或服务器已变化，请重新读取结果整理服务列表"
            }
            check(state.value.destinations.any { it == destination }) {
                "结果整理服务已变化，请刷新并重新确认"
            }
            val snapshot = materials.uploadSnapshot(materialVersionId)
            require(snapshot.noteId == noteId) { "已保存材料属于其他笔记" }
            val controller = controller(target)
            val created = controller.prepare(
                noteId = noteId,
                materialVersionId = materialVersionId,
                sourceTitle = runCatching { materials.read(materialVersionId).document.title }
                    .getOrDefault(""),
                materialCreatedAtMillis = runCatching {
                    materials.entries().firstOrNull { it.id == materialVersionId }?.createdAtMillis
                }.getOrNull(),
                asrTaskId = asrTaskId,
                inputSha256 = materialDigest(snapshot.inputJson),
                manifestSha256 = materialDigest(snapshot.manifestJson),
                consent = destination.asConsent(),
                destinationDisplayName = destination.displayName,
                destinationModel = destination.model,
                destinationCapabilities = destination.capabilities,
                destinationBackgroundAvailable = destination.backgroundProcessingAvailable,
                ownerName = target.ownerName,
            )
            mutableState.update {
                it.copy(
                    noteId = noteId,
                    materialVersionId = materialVersionId,
                    taskBinding = target.binding,
                    selectedTaskId = created.taskId,
                )
            }
            try {
                controller.start(created.taskId, freshlyConfirmed = true)
                publish("任务已保存；完整记录和独立分析会使用选定的材料，不受之后笔记修改影响。")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                publish(describe(error, "创建结果"))
            }
            created.taskId
        }
    }

    suspend fun verifyTask(id: String) = withContext(Dispatchers.IO) {
        initialize()
        try {
            controllerFor(id).verify(id)
            publish("已核对原处理任务。")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publish(describe(error, "核对处理任务"))
        }
    }

    suspend fun replayStart(id: String, freshlyConfirmed: Boolean) = withContext(Dispatchers.IO) {
        initialize()
        try {
            controllerFor(id).replayStart(id, freshlyConfirmed)
            publish("已核对原任务的创建结果，没有创建第二个任务。")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publish(describe(error, "核对原任务创建结果"))
        }
    }

    suspend fun stop(id: String) = withContext(Dispatchers.IO) {
        initialize()
        try {
            controllerFor(id).stop(id)
            publish("已停止后续处理。已经发送给第三方服务的请求仍可能收费。")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publish(describe(error, "停止处理任务"))
        }
    }

    suspend fun retry(
        id: String,
        stepKeys: List<String>,
        duplicateChargeConfirmed: Boolean,
    ) = withContext(Dispatchers.IO) {
        initialize()
        try {
            controllerFor(id).retry(id, stepKeys, duplicateChargeConfirmed)
            publish("已保存重试请求；已完成内容不会重复处理。")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publish(describe(error, "重试未完成内容"))
        }
    }

    /**
     * Retries only the server-reported steps that are safe to rerun. The
     * current task detail is required so a stale UI cannot silently resend a
     * succeeded/running step or attach keys from another task.
     */
    suspend fun retrySelectedSteps(
        taskId: String,
        noteId: String,
        materialVersionId: String,
        stepKeys: List<String>,
        duplicateChargeConfirmed: Boolean,
    ) = withContext(Dispatchers.IO) {
        if (!retrySelectedStepsMutex.tryLock()) {
            publish("重试请求正在提交；请稍候，不会重复发送。")
            return@withContext
        }
        try {
            retrySelectedStepsLocked(
                taskId = taskId,
                noteId = noteId,
                materialVersionId = materialVersionId,
                stepKeys = stepKeys,
                duplicateChargeConfirmed = duplicateChargeConfirmed,
            )
        } finally {
            retrySelectedStepsMutex.unlock()
        }
    }

    private suspend fun retrySelectedStepsLocked(
        taskId: String,
        noteId: String,
        materialVersionId: String,
        stepKeys: List<String>,
        duplicateChargeConfirmed: Boolean,
    ) {
        initialize()
        if (!duplicateChargeConfirmed) {
            publish("请先确认重试未完成内容可能产生额外费用。")
            return
        }
        if (stepKeys.isEmpty() || stepKeys.size > 20 || stepKeys.distinct().size != stepKeys.size) {
            publish("一次最多重试 20 项，请减少选择后重试。原任务与已有结果保留。")
            return
        }
        val target = targetProvider() ?: return
        val task = runCatching { tasks.read(taskId) }.getOrElse {
            publish("没有找到原处理任务，不会另建任务。请刷新后核对。")
            return
        }
        if (task.binding != target.binding) {
            publish("账号或服务器已变化；没有发送重试请求，原任务与本机稿保留。")
            return
        }
        if (task.noteId != noteId || task.materialVersionId != materialVersionId) {
            publish("原任务属于另一篇笔记或另一份已保存材料；没有发送重试请求。")
            return
        }
        if (task.pendingRetry?.requiresExplicitReplay() == true) {
            publish("上次重试结果还没确认。请先核对原请求，不会创建新的重试请求。")
            return
        }
        if (task.remote?.phase == "Blocked") {
            publish("处理因材料问题暂停，服务器暂不接受重试。请先修复材料；原任务和本机稿保留。")
            return
        }
        if (task.remote?.phase?.let(::isRunningTaskPhase) == true) {
            publish("任务仍在处理中。请刷新后再选择要重试的内容，正在处理的内容不会重复发送。")
            return
        }
        val detail = state.value.detail?.takeIf { state.value.selectedTaskId == taskId }
            ?: run {
                publish("还没有读取到完整的处理内容。请刷新后再选择。")
                return
            }
        if (task.remote?.revision != detail.view.revision) {
            publish("任务进度已经变化。请刷新后重新选择，不会自动再次发送。")
            return
        }
        val allSteps = detail.steps.associateBy { it.key }
        val missing = stepKeys.filter { allSteps[it] == null }
        if (missing.isNotEmpty()) {
            publish("所选内容不属于当前任务。请刷新后重新选择。")
            return
        }
        val notRetryable = stepKeys.filter { key ->
            !isRetryableDerivedStepStatus(allSteps.getValue(key).status)
        }
        if (notRetryable.isNotEmpty()) {
            publish("所选内容中有已完成或正在处理的部分；没有发送重试请求。")
            return
        }
        try {
            controllerFor(taskId).retry(taskId, stepKeys, duplicateChargeConfirmed = true)
            publish("已提交重试；已完成内容不会重复处理。")
            refresh(noteId, materialVersionId, selectedTaskId = taskId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publish(describe(error, "重试所选内容"))
        }
    }

    suspend fun replayRetry(id: String, freshlyConfirmed: Boolean) = withContext(Dispatchers.IO) {
        initialize()
        try {
            controllerFor(id).replayRetry(id, freshlyConfirmed)
            publish("已核对原重试请求，没有另发新的重试请求。")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publish(describe(error, "核对原重试请求"))
        }
    }

    /**
     * Regeneration always creates a new TaskId and only appends a model
     * candidate. It never rewrites the manual draft or the current head.
     */
    suspend fun regenerate(
        kind: NoteArtifactKind,
        materialVersionId: String? = null,
    ) = withContext(Dispatchers.IO) {
        initialize()
        val noteId = state.value.noteId ?: return@withContext
        val target = targetProvider() ?: run {
            publish("请先登录后再重新生成。")
            return@withContext
        }
        val pinnedVersionId = materialVersionId ?: state.value.materialVersionId?.takeIf {
            state.value.noteId == noteId && state.value.taskBinding == target.binding
        }
        val latest = state.value.tasks.filter {
            it.binding == target.binding && it.noteId == noteId && it.supports(kind) &&
                (pinnedVersionId == null || it.materialVersionId == pinnedVersionId)
        }.maxByOrNull { it.updatedAtMillis }
        if (latest == null) {
            publish("这份材料还没有对应的结果任务。请选择处理服务并开始生成。")
            return@withContext
        }
        if (latest.localPhase in setOf(
                NoteArtifactIntentPhase.Submitting,
                NoteArtifactIntentPhase.VerificationPending,
            )
        ) {
            publish("上次请求还没有确认结果。请先核对原任务，不会另建任务。")
            return@withContext
        }
        val destination = state.value.destinations.firstOrNull { it.asConsent() == latest.consent }
        if (destination == null) {
            publish("原处理服务已不在当前账号可用列表中。请刷新并重新确认服务。")
            return@withContext
        }
        val taskId = start(
            noteId = noteId,
            materialVersionId = latest.materialVersionId,
            asrTaskId = latest.asrTaskId,
            destination = destination,
            freshlyConfirmed = true,
        )
        refresh(noteId, latest.materialVersionId, taskId)
        publish("已开始生成新结果；本机稿和服务器当前结果都会保留。")
    }

    suspend fun stageText(
        localDraftId: String,
        expectedLocalRevision: Long,
        text: String,
    ) = withContext(Dispatchers.IO) {
        val target = targetProvider() ?: return@withContext
        when (val result = drafts.stageText(target.binding, localDraftId, expectedLocalRevision, text)) {
            is NoteArtifactDraftWriteResult.Written -> publish()
            is NoteArtifactDraftWriteResult.Conflict -> {
                publish(
                    "本机输入与另一份修改冲突；当前文字保持不动，本次输入已完整保留。" +
                        "原文与冲突稿都没有被覆盖。",
                )
            }
        }
    }

    suspend fun saveLocalDraft(
        localDraftId: String,
        expectedLocalRevision: Long,
        text: String,
    ) = withContext(Dispatchers.IO) {
        val target = targetProvider() ?: return@withContext
        when (val result = drafts.save(target.binding, localDraftId, expectedLocalRevision, text)) {
            is NoteArtifactDraftWriteResult.Written -> publish("本机稿已保存，尚未同步到服务器。")
            is NoteArtifactDraftWriteResult.Conflict -> {
                publish("本机稿版本已变化；本次全文与当前稿都保留，请核对后再保存。")
            }
        }
    }

    suspend fun acceptRemoteDraft(localDraftId: String, expectedLocalRevision: Long) =
        withContext(Dispatchers.IO) {
            val target = targetProvider() ?: return@withContext
            when (val result = drafts.acceptRemote(target.binding, localDraftId, expectedLocalRevision)) {
                is NoteArtifactRemoteAcceptResult.Accepted ->
                    publish("已采用服务器上的结果；本机稿的关联版本已更新。")
                is NoteArtifactRemoteAcceptResult.BlockedByDirty ->
                    publish("本机稿有未同步修改；服务器上的结果仍保留，本机文字没有被覆盖。")
                is NoteArtifactRemoteAcceptResult.StaleRevision ->
                    publish("本机稿已经变化；原结果仍保留，本次没有应用。")
                is NoteArtifactRemoteAcceptResult.NoPendingSnapshot ->
                    publish("没有可采用的服务器结果。")
            }
        }

    /**
     * Saves the full local text as an explicit server manual revision. A
     * non-head conflict receipt preserves both server versions and the local
     * draft; only a confirmed head advances the local editing baseline.
     */
    suspend fun saveManualRevisionToServer(
        kind: NoteArtifactKind,
        artifactId: String,
        localDraftId: String,
        expectedLocalRevision: Long,
        expectedHeadRevision: String,
        expectedHeadVersionId: String?,
        contentMarkdown: String,
    ) = withContext(Dispatchers.IO) {
        val target = targetProvider() ?: return@withContext
        val draft = runCatching { drafts.read(target.binding, localDraftId) }.getOrElse {
            publish("本机稿不属于当前账号或服务器；没有发送到服务器。")
            return@withContext
        }
        val artifact = state.value.artifactRefs[kind]
        val confirmedHead = expectedHeadVersionId?.let { headVersionId ->
            state.value.versions[kind].orEmpty().firstOrNull {
                it.versionId == headVersionId && it.isHead
            }
        }
        val guardProblem = when {
            state.value.taskBinding != target.binding ||
                state.value.noteId != draft.noteId ||
                state.value.materialVersionId != draft.materialVersionId ->
                "已保存材料已变化；没有发送本机稿。请刷新后核对。"
            draft.kind != kind || draft.localRevision != expectedLocalRevision ->
                "本机稿已经变化；没有发送旧内容。请重新保存后再试。"
            draft.dirty || draft.text != contentMarkdown ->
                "本机稿尚未保存或已经变化；请先保存后再试。"
            artifact == null || artifact.artifactId != artifactId ||
                artifact.revision != expectedHeadRevision ->
                "服务器上的结果已经变化；没有发送本机稿。请刷新后核对。"
            expectedHeadVersionId == null || artifact.headVersionId != expectedHeadVersionId ->
                "服务器当前结果尚未确认；没有发送本机稿。请先刷新核对。"
            confirmedHead == null || confirmedHead.artifactId != artifactId ->
                "服务器当前结果与这份笔记不匹配；没有发送本机稿。请刷新后重试。"
            confirmedHead.sourceVersionId != draft.materialVersionId ->
                "服务器当前结果来自另一份材料；没有发送本机稿。请重新核对来源。"
            else -> null
        }
        if (guardProblem != null) {
            publish(guardProblem)
            return@withContext
        }
        val transport = factory.create(target)
        try {
            val receipt = transport.saveManualRevision(
                artifactId = artifactId,
                revisionId = newNoteId(),
                expectedHeadRevision = expectedHeadRevision,
                expectedHeadVersionId = expectedHeadVersionId,
                contentMarkdown = contentMarkdown,
            )
            val completionMessage = if (receipt.isHead) {
                when (val accepted = drafts.markServerAccepted(
                    target.binding,
                    localDraftId,
                    expectedLocalRevision,
                    receipt.versionId,
                    receipt.artifactRevision,
                )) {
                    is NoteArtifactServerAcceptResult.Accepted ->
                        "本机全文已保存到服务器，之后会基于这份结果继续编辑。"
                    is NoteArtifactServerAcceptResult.StaleRevision ->
                        "本机全文已保存，但保存期间本机稿又有变化；新内容仍保留，没有被覆盖。"
                }
            } else {
                "服务器已保留本机全文和原结果，但本机稿没有成为当前结果；两份内容都保留，" +
                    "本机稿的关联版本没有改变。"
            }
            if (targetProvider()?.binding != target.binding) {
                clearStaleScope(target.binding, draft.noteId)
                return@withContext
            }
            val current = state.value
            if (current.taskBinding != target.binding || current.noteId != draft.noteId ||
                current.materialVersionId != draft.materialVersionId
            ) return@withContext
            refresh(draft.noteId, draft.materialVersionId, selectedTaskId = current.selectedTaskId)
            if (targetProvider()?.binding != target.binding ||
                state.value.taskBinding != target.binding || state.value.noteId != draft.noteId ||
                state.value.materialVersionId != draft.materialVersionId
            ) return@withContext
            publish(completionMessage)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publish(describe(error, "保存本机全文"))
        }
    }

    suspend fun selectCandidate(
        artifactId: String,
        expectedHeadRevision: String,
        versionId: String,
    ) = withContext(Dispatchers.IO) {
        val target = targetProvider() ?: return@withContext
        val snapshot = state.value
        val artifact = snapshot.artifactRefs.values.firstOrNull { it.artifactId == artifactId }
        val candidate = snapshot.versions.values.flatten().firstOrNull { it.versionId == versionId }
        if (snapshot.taskBinding != target.binding || snapshot.noteId == null ||
            artifact?.revision != expectedHeadRevision || candidate == null || candidate.artifactId != artifactId ||
            candidate.sourceVersionId != snapshot.materialVersionId
        ) {
            publish("账号、已保存材料或服务器结果已经变化；没有采用这份结果，本机稿保留。请刷新后核对。")
            return@withContext
        }
        try {
            factory.create(target).selectVersion(artifactId, expectedHeadRevision, versionId)
            if (targetProvider()?.binding != target.binding) {
                clearStaleScope(target.binding, snapshot.noteId)
                return@withContext
            }
            if (state.value.taskBinding != snapshot.taskBinding || state.value.noteId != snapshot.noteId ||
                state.value.materialVersionId != snapshot.materialVersionId
            ) return@withContext
            publish("已采用这份结果；本机稿文字和关联版本没有改变。")
            refresh(snapshot.noteId, snapshot.materialVersionId, selectedTaskId = snapshot.selectedTaskId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publish(describe(error, "采用服务器结果"))
        }
    }

    fun clearMessage() {
        mutableState.update { it.copy(message = null) }
    }

    fun canStartWith(binding: BoundUploadSession?) =
        binding != null && state.value.destinationBinding == binding && state.value.destinations.isNotEmpty()

    private suspend fun loadArtifactMetadata(
        transport: NoteArtifactTransport,
        noteId: String,
        isCurrentRefresh: () -> Boolean,
    ): ArtifactMetadata {
        val refs = transport.artifacts(noteId).associateBy { it.kind }
        requireCurrentRefresh(isCurrentRefresh)
        val versions = buildMap {
            refs.forEach { (kind, ref) ->
                put(kind, transport.versions(ref.artifactId))
                requireCurrentRefresh(isCurrentRefresh)
            }
        }
        return ArtifactMetadata(refs = refs, versions = versions)
    }

    private fun requireCurrentRefresh(isCurrentRefresh: () -> Boolean) {
        if (!isCurrentRefresh()) throw NoteArtifactBindingChangedException()
    }

    private fun clearStaleScope(binding: BoundUploadSession, noteId: String) {
        if (targetProvider()?.binding == binding) return
        mutableState.update { current ->
            val stillShowsBinding = current.taskBinding == binding ||
                current.destinationBinding == binding || current.artifactBinding == binding
            if (!stillShowsBinding || targetProvider()?.binding == binding) current else current.copy(
                loaded = true,
                syncing = false,
                noteId = noteId,
                materialVersionId = null,
                taskBinding = null,
                tasks = emptyList(),
                drafts = emptyList(),
                destinations = emptyList(),
                destinationProblem = "账号或服务器已变化；旧请求结果没有用到当前页面。",
                destinationBinding = null,
                artifactBinding = null,
                artifactRefs = emptyMap(),
                versions = emptyMap(),
                selectedTaskId = null,
                detail = null,
                message = "账号或服务器已变化；旧请求结果没有用到当前页面。",
            )
        }
    }

    private fun abandonStaleRefresh(requestGeneration: Long, noteId: String) {
        if (refreshGeneration.get() != requestGeneration) return
        val message = if (targetProvider() == null) {
            "请先登录；旧结果仍保留在本机，不会使用当前或空账号访问。"
        } else {
            "账号或服务器已变化；旧请求结果没有用到当前页面。"
        }
        mutableState.update { current ->
            if (refreshGeneration.get() != requestGeneration) return@update current
            current.copy(
                loaded = true,
                syncing = false,
                noteId = noteId,
                materialVersionId = null,
                taskBinding = null,
                tasks = emptyList(),
                drafts = emptyList(),
                destinations = emptyList(),
                destinationProblem = message,
                destinationBinding = null,
                artifactBinding = null,
                artifactRefs = emptyMap(),
                versions = emptyMap(),
                selectedTaskId = null,
                detail = null,
                message = message,
                loadFailed = false,
            )
        }
    }

    private fun ensureDrafts(
        binding: BoundUploadSession,
        noteId: String,
        materialVersionId: String,
        refs: Map<NoteArtifactKind, NoteArtifactArtifactRefProjection>,
        versions: Map<NoteArtifactKind, List<NoteArtifactVersionProjection>>,
    ): List<NoteArtifactDraft> {
        NoteArtifactKind.entries.forEach { kind ->
            val artifact = refs[kind]
            val history = versions[kind].orEmpty()
                .filter { it.sourceVersionId == materialVersionId }
            val head = history.firstOrNull { it.isHead } ?: artifact?.headVersionId?.let { id ->
                history.firstOrNull { it.versionId == id }
            } ?: history.firstOrNull()
            drafts.getOrCreate(
                binding = binding,
                noteId = noteId,
                materialVersionId = materialVersionId,
                kind = kind,
                initialText = head?.contentMarkdown.orEmpty(),
                baseServerArtifactVersionId = head?.versionId,
                expectedServerRevision = artifact?.revision,
            )
        }
        return drafts.drafts(binding).filter {
            it.noteId == noteId && it.materialVersionId == materialVersionId
        }
    }

    private fun controllerFor(id: String): NoteArtifactController {
        val record = tasks.read(id)
        val target = targetProvider() ?: throw UploadSessionChangedException()
        if (record.binding != target.binding) throw NoteArtifactBindingChangedException()
        return controller(target)
    }

    private fun controller(target: NoteArtifactTarget) =
        NoteArtifactController(tasks, factory.create(target), target.binding)

    private fun publish(message: String? = null) {
        val target = targetProvider()
        val taskState = runCatching { tasks.load() }
            .getOrElse { NoteArtifactTasksState(loaded = true, loadFailed = true) }
        val current = state.value
        val foreignScope = target == null || listOfNotNull(
            current.taskBinding,
            current.destinationBinding,
            current.artifactBinding,
        ).any { it != target.binding }
        val scopedVersionId = current.materialVersionId?.takeIf {
            !foreignScope && current.taskBinding == target?.binding
        }
        val visibleTasks = if (foreignScope) emptyList() else taskState.tasks
            .filter {
                it.binding == target?.binding && it.noteId == current.noteId &&
                    (scopedVersionId == null || it.materialVersionId == scopedVersionId)
            }
        val visibleDrafts = if (foreignScope) emptyList() else runCatching {
            drafts.drafts(requireNotNull(target).binding).filter {
                it.noteId == current.noteId &&
                    (scopedVersionId == null || it.materialVersionId == scopedVersionId)
            }
        }.getOrDefault(emptyList())
        mutableState.update {
            it.copy(
                loaded = true,
                syncing = false,
                tasks = visibleTasks,
                drafts = visibleDrafts,
                materialVersionId = if (foreignScope) null else it.materialVersionId,
                taskBinding = if (foreignScope) null else it.taskBinding,
                destinations = if (foreignScope) emptyList() else it.destinations,
                destinationProblem = if (foreignScope) "账号或服务器已变化；请刷新当前账号的数据。" else it.destinationProblem,
                destinationBinding = if (foreignScope) null else it.destinationBinding,
                artifactBinding = if (foreignScope) null else it.artifactBinding,
                artifactRefs = if (foreignScope) emptyMap() else it.artifactRefs,
                versions = if (foreignScope) emptyMap() else it.versions,
                selectedTaskId = if (foreignScope) null else it.selectedTaskId,
                detail = if (foreignScope) null else it.detail,
                loadFailed = taskState.loadFailed,
                message = message,
            )
        }
    }

    private fun describe(error: Exception, action: String): String = when {
        error is UploadSessionChangedException || error is NoteArtifactBindingChangedException ->
            "账号或服务器已变化；$action 未继续。旧任务、历史与本机稿保留。"
        error is HttpException && error.code() == 401 ->
            "$action 需要重新登录；没有使用新账号访问旧任务。"
        error is HttpException && error.code() == 403 ->
            "服务器暂不允许此账号使用结果整理服务。请确认账号权限后重试。"
        error is HttpException && error.code() == 404 ->
            "$action 没有找到原任务，不会自动新建任务。请刷新后核对。"
        error is HttpException && error.code() == 409 ->
            "$action 遇到材料或版本冲突。相关记录仍保留，请刷新后核对。"
        error is HttpException && error.code() == 413 ->
            "$action 超出服务器允许的材料范围。原材料仍保留，请检查后重试。"
        error is HttpException && error.code() == 429 ->
            "$action 暂时无法继续，请稍后重试；没有自动再次发送。"
        error is NoteArtifactTaskMissingException -> error.message ?: "$action 未确认。"
        error is NoteArtifactRequestRejectedException -> error.message ?: "$action 被服务器拒绝。"
        error is IOException -> "$action 暂时没有得到确认。请刷新核对原任务，不会把超时当作成功。"
        else -> "$action 暂时没有得到确认。已保存材料和已有结果仍保留，请刷新后核对。"
    }

    private fun describeArtifactMetadataProblem(error: Exception) =
        describe(error, "刷新结果信息") +
            "；不会用任务详情里的部分引用覆盖完整元数据，已有引用与本机稿保留。"

    private data class ArtifactMetadata(
        val refs: Map<NoteArtifactKind, NoteArtifactArtifactRefProjection>,
        val versions: Map<NoteArtifactKind, List<NoteArtifactVersionProjection>>,
    )

    companion object {
        fun at(
            noBackupDirectory: java.io.File,
            materials: NoteMaterialStore,
            targetProvider: () -> NoteArtifactTarget?,
            factory: NoteArtifactTransportFactory,
        ) = NoteArtifactRepository(
            tasks = NoteArtifactTaskStore.at(noBackupDirectory),
            drafts = NoteArtifactDraftStore.at(noBackupDirectory),
            materials = materials,
            targetProvider = targetProvider,
            factory = factory,
        )
    }
}
