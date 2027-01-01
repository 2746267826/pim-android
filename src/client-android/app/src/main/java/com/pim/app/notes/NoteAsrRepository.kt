package com.pim.app.notes

import android.content.Context
import com.pim.core.auth.TokenManager
import com.pim.core.contract.AiAsrDestinationConsent
import com.pim.core.contract.NoteAsrDestinationDto
import com.pim.core.contract.NoteAsrRouteConsent
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import com.pim.core.network.UploadSessionChangedException
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException

@Singleton
class NoteAsrRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clients: ApiClientProvider,
    private val sessions: TokenManager,
    private val settings: ServerSettingsStore,
) {
    private val store = NoteAsrTaskStore.at(context.noBackupFilesDir)
    private val materials = NoteMaterialStore.at(context.noBackupFilesDir)
    private val initialization = Mutex()
    private val sync = Mutex()
    private val segmentOperations = Mutex()
    private val mutableState = MutableStateFlow(NoteAsrRepositoryState())
    val state = mutableState.asStateFlow()

    suspend fun initialize() = withContext(Dispatchers.IO) {
        initialization.withLock {
            if (state.value.loaded) return@withLock
            val loaded = try { store.load() } catch (_: Exception) {
                NoteAsrTasksState(loaded = true, loadFailed = true)
            }
            mutableState.value = state.value.copy(
                loaded = true,
                tasks = loaded.tasks,
                loadFailed = loaded.loadFailed,
            )
        }
    }

    fun target(): NoteUploadTarget? = runCatching {
        val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
        var target: NoteUploadTarget? = null
        settings.commitSessionIfCurrentServer(origin) {
            val before = sessions.sessionIdentityGeneration()
            val session = sessions.snapshot()
            val after = sessions.sessionIdentityGeneration()
            val ownerId = session.ownerId
            if (before != after || session.tokens == null || session.serverIdentity != origin || ownerId == null) false
            else {
                target = NoteUploadTarget(
                    binding = BoundUploadSession(origin, ownerId),
                    name = session.ownerName.orEmpty(),
                    generation = after,
                )
                true
            }
        }
        target
    }.getOrNull()

    suspend fun refresh() = withContext(Dispatchers.IO) {
        initialize()
        sync.withLock {
            val current = target()
            if (current == null) {
                mutableState.update { it.copy(
                    syncing = false,
                    sources = emptyList(),
                    sourceProblem = "请先登录；旧任务仍保留本机，但不会用当前或空账号访问。",
                    sourceBinding = null,
                    destinations = emptyList(),
                    destinationProblem = "请先登录；不会使用旧账号的转写服务。",
                    destinationBinding = null,
                    routeConfig = null,
                    routeConfigProblem = "请先登录后读取当前 ASR 路由配置。",
                    routeConfigBinding = null,
                    newTaskAvailable = false,
                    newTaskProblem = "请先登录后查看当前账号可用的转写服务。",
                    message = "请先登录后核对已保存材料和转写任务。",
                ) }
                return@withLock
            }
            mutableState.update { it.copy(syncing = true, message = null) }
            val client = client(current)
            var destinationError: String? = null
            var destinations = state.value.destinations
            try {
                destinations = client.destinations()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                destinationError = describe(error, "读取转写服务")
            }
            var routeConfigError: String? = null
            var routeConfig = state.value.routeConfig
            try {
                routeConfig = client.routeConfig()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                routeConfigError = describe(error, "读取 ASR 路由配置")
            }
            var sourceError: String? = null
            var sourceTotal = state.value.sourcesTotal
            val sources = try {
                client.sources().also { sourceTotal = it.second }.first
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                sourceError = describe(error, "读取已保存材料")
                state.value.sources
            }
            var taskError: String? = null
            var remoteTasks: List<com.pim.core.contract.NoteAsrTaskDto>? = null
            try {
                remoteTasks = client.list()
                remoteTasks.forEach { task ->
                    try { client.import(task) } catch (_: Exception) {
                        taskError = "部分服务器任务无法与本机记录对应，原有记录仍保留。"
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                taskError = describe(error, "读取转写任务")
            }
            remoteTasks?.let { remote ->
                val ids = remote.map { it.taskId }.toSet()
                store.tasks()
                    .filter { it.binding == current.binding && it.localPhase in RECONCILABLE_PHASES && it.task == null && it.taskId !in ids }
                    .forEach { record ->
                        store.update(record.taskId) {
                            it.copy(
                                localPhase = NoteAsrIntentPhase.VerificationPending,
                                lastProblem = "服务器列表中没有找到这个任务；不会自动新建任务。",
                                updatedAtMillis = System.currentTimeMillis(),
                            )
                        }
                    }
            }
            val loaded = store.load()
            val problem = destinationError ?: sourceError ?: taskError
            val destinationReady = destinationError == null && sourceError == null && destinations.isNotEmpty()
            mutableState.update {
                it.copy(
                    syncing = false,
                    tasks = loaded.tasks,
                    sources = sources,
                    sourcesTotal = sourceTotal,
                    sourceProblem = sourceError,
                    sourceBinding = if (sourceError == null) current.binding else null,
                    destinations = destinations,
                    destinationProblem = destinationError,
                    destinationBinding = if (destinationError == null) current.binding else null,
                    routeConfig = routeConfig,
                    routeConfigProblem = routeConfigError,
                    routeConfigBinding = if (routeConfigError == null) current.binding else null,
                    newTaskAvailable = destinationReady,
                    newTaskProblem = when {
                        destinationError != null -> destinationError
                        sourceError != null -> sourceError
                        destinations.isEmpty() -> "当前账号没有可用的转写服务，无法创建任务。请切换账号或稍后重试。"
                        else -> "请选择一个转写服务，并确认后发送录音。"
                    },
                    loadFailed = loaded.loadFailed,
                    message = problem,
                )
            }
        }
    }

    suspend fun refreshTask(id: String) = withContext(Dispatchers.IO) {
        initialize()
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                val boundClient = client(current)
                boundClient.get(id)
                if (record.segments.isNotEmpty() || record.allPendingRetranscriptions().isNotEmpty() ||
                    record.pendingTranscriptResult != null) {
                    boundClient.reconcilePendingSegmentOperations(id)
                }
                publish(message = "已核对原转写任务。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                publish(message = describe(error, "核对转写任务"))
            }
        }
    }

    suspend fun loadSegments(id: String) = withContext(Dispatchers.IO) {
        initialize()
        mutableState.update { it.copy(segmentsLoadingTaskId = id, message = null) }
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                val boundClient = client(current)
                val fetched = boundClient.segments(id)
                val loaded = if (record.allPendingRetranscriptions().isNotEmpty() ||
                    record.pendingTranscriptResult != null) {
                    boundClient.reconcilePendingSegmentOperations(id, segmentsAlreadyLoaded = true)
                } else fetched
                publish(message = if (loaded.segmentsComplete)
                    "已加载全部 ${loaded.segments.size} 段转写。"
                else "只读到部分转写内容，未读取的部分仍保留原状态。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                publish(message = describe(error, "读取逐段结果"))
            } finally {
                mutableState.update { it.copy(segmentsLoadingTaskId = null) }
            }
        }
    }

    internal suspend fun prepareSyncedPlayback(
        record: NoteAsrTaskRecord,
        recordingId: String,
        scope: kotlinx.coroutines.CoroutineScope,
    ): NoteAsrSyncedPlayback = withContext(Dispatchers.IO) {
        val expected = targetFor(record)
        val response = clients.noteUploadApiService(expected.binding).getNoteMaterialVersion(record.versionId)
        requirePlaybackTargetCurrent(record, expected)
        if (response.code != 0) {
            throw IOException(response.message.ifBlank { "读取固定录音版本失败" })
        }
        val material = response.data ?: throw IOException(response.message.ifBlank { "读取固定录音版本失败" })
        val plan = NoteAsrPlaybackPlan.from(record, recordingId, material)
        val cacheRoot = File(context.cacheDir, "note-asr-playback-" + UUID.randomUUID().toString())
        plan.source(cacheRoot, scope) { asset, destination ->
            downloadPlaybackAsset(record, expected, asset, destination)
        }
    }

    suspend fun exportTask(id: String, open: () -> OutputStream) = withContext(Dispatchers.IO) {
        initialize()
        try {
            val record = store.read(id)
            require(record.canClaimWholeComplete()) { "请先加载并处理完整转写，再导出录音和文字。" }
            val expected = targetFor(record)
            val response = clients.noteUploadApiService(expected.binding).getNoteMaterialVersion(record.versionId)
            requirePlaybackTargetCurrent(record, expected)
            if (response.code != 0) throw IOException(response.message.ifBlank { "读取固定录音版本失败" })
            val material = response.data ?: throw IOException(response.message.ifBlank { "读取固定录音版本失败" })
            val plans = NoteAsrPlaybackPlan.all(record, material)
            val cacheRoot = File(context.cacheDir, "note-asr-export-" + UUID.randomUUID().toString())
            val currentJob = currentCoroutineContext()[Job]
            try {
                plans.forEach { plan ->
                    plan.assets.forEach { asset ->
                        currentJob?.ensureActive()
                        downloadPlaybackAsset(record, expected, asset, File(cacheRoot, asset.path))
                    }
                }
                val archiveFile = File(cacheRoot, "asr-export.zip")
                FileOutputStream(archiveFile).use { output ->
                    NoteAsrExportArchive.write(record, plans, cacheRoot, output) {
                        currentJob?.ensureActive()
                    }
                }
                requirePlaybackTargetCurrent(record, expected)
                open().use { output -> archiveFile.inputStream().use { input -> input.copyTo(output) } }
                publish(message = "转写与原录音材料包已导出。")
            } finally {
                cacheRoot.deleteRecursively()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publish(message = describe(error, "导出转写与原录音"))
        }
    }

    private suspend fun downloadPlaybackAsset(
        record: NoteAsrTaskRecord,
        expected: NoteUploadTarget,
        asset: com.pim.app.recording.SyncedRecordingAudioAsset,
        destination: File,
    ) {
        requirePlaybackTargetCurrent(record, expected)
        val response = clients.noteUploadApiService(expected.binding)
            .downloadNoteMaterialFile(record.versionId, asset.fileIndex)
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            throw IOException("读取已同步录音失败 (" + response.code().toString() + ")")
        }
        val body = response.body() ?: throw IOException("已同步录音内容为空")
        body.use { content ->
            val declaredLength = content.contentLength()
            require(declaredLength < 0L || declaredLength == asset.sizeBytes) { "已同步录音长度与已保存材料不符" }
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            destination.parentFile?.let { parent ->
                if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    throw IOException("无法准备录音临时缓存")
                }
            }
            content.byteStream().use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= asset.sizeBytes) { "已同步录音超出已保存材料长度" }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            val actualDigest = digest.digest().joinToString("") { "%02x".format(it) }
            require(total == asset.sizeBytes && actualDigest == asset.sha256) {
                "已同步录音身份、长度或摘要校验失败"
            }
        }
        requirePlaybackTargetCurrent(record, expected)
    }

    private fun requirePlaybackTargetCurrent(record: NoteAsrTaskRecord, expected: NoteUploadTarget) {
        val current = target() ?: throw UploadSessionChangedException()
        if (current.binding != record.binding || current.binding != expected.binding ||
            current.generation != expected.generation) {
            throw UploadSessionChangedException()
        }
    }

    suspend fun stop(id: String) = withContext(Dispatchers.IO) {
        initialize()
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                client(current).stop(id)
                publish(message = "已停止后续转写；已完成内容保留。已经发送给第三方服务的请求仍可能收费。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                publish(message = describe(error, "停止转写任务"))
            }
        }
    }

    suspend fun retry(id: String, segmentIndexes: List<Int>, duplicateChargeConfirmed: Boolean) =
        withContext(Dispatchers.IO) {
            initialize()
            segmentOperations.withLock {
                try {
                    val record = store.read(id)
                    val current = targetFor(record)
                    client(current).retry(id, segmentIndexes, duplicateChargeConfirmed)
                    publish(message = "已保存重试请求；已完成内容不会重复处理。")
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    publish(message = describe(error, "重试失败片段"))
                }
            }
        }

    suspend fun retranscribeSegment(
        id: String,
        segmentIndex: Int,
        destination: AiAsrDestinationConsent?,
        route: NoteAsrRouteConsent,
    ) = withContext(Dispatchers.IO) {
        initialize()
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                require(state.value.routeConfigBinding == current.binding) { "账号路由配置未加载，请刷新后重试" }
                require(state.value.routeConfig?.revision == route.configRevision) { "ASR 路由配置已变化，请刷新后重新确认" }
                client(current).retranscribeSegment(id, segmentIndex, destination, route)
                publish(message = "已提交第 ${segmentIndex + 1} 段重新转写；原文字和人工修改状态会保留，结果请在原任务中核对。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                publish(message = describe(error, "重新转写第 ${segmentIndex + 1} 段"))
            }
        }
    }

    suspend fun replayRetranscription(id: String, segmentIndex: Int) = withContext(Dispatchers.IO) {
        initialize()
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                client(current).replayRetranscription(id, segmentIndex)
                publish(message = "已按原 retryId 核对第 ${segmentIndex + 1} 段重转请求。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                publish(message = describe(error, "核对第 ${segmentIndex + 1} 段重转请求"))
            }
        }
    }

    suspend fun resolveTranscriptResult(
        id: String,
        segmentIndex: Int,
        choice: String,
        displayedRevision: String,
        displayedResultIdentity: String,
    ) = withContext(Dispatchers.IO) {
        initialize()
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                client(current).resolveTranscriptResult(
                    id, segmentIndex, choice, displayedRevision, displayedResultIdentity,
                )
                publish(message = if (choice == "new") "已采用新的片段转写和句级时间。" else "已保留当前片段文字。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { publish(message = describe(error, "选择片段转写结果")) }
        }
    }

    suspend fun replayTranscriptResult(id: String) = withContext(Dispatchers.IO) {
        initialize()
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                client(current).replayTranscriptResult(id)
                publish(message = "已按原操作标识核对转写结果选择。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { publish(message = describe(error, "核对转写结果选择")) }
        }
    }

    suspend fun markNoContent(id: String, segmentIndex: Int) = withContext(Dispatchers.IO) {
        initialize()
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                client(current).markNoContent(id, segmentIndex)
                publish(message = "已将第 ${segmentIndex + 1} 段标记为无内容；原文字和人工修改状态已保留。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                publish(message = describe(error, "标记第 ${segmentIndex + 1} 段无内容"))
            }
        }
    }

    suspend fun restoreNoContent(id: String, segmentIndex: Int) = withContext(Dispatchers.IO) {
        initialize()
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                client(current).restoreNoContent(id, segmentIndex)
                publish(message = "已撤销第 ${segmentIndex + 1} 段的无内容标记；请核对恢复后的文字。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                publish(message = describe(error, "撤销第 ${segmentIndex + 1} 段无内容标记"))
            }
        }
    }

    suspend fun replayStart(id: String, freshlyConfirmed: Boolean) = withContext(Dispatchers.IO) {
        initialize()
        try {
            val record = store.read(id)
            val current = targetFor(record)
            client(current).replayStart(id, freshlyConfirmed)
            publish(message = "已核对原任务的创建结果，没有创建第二个任务。")
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            publish(message = describe(error, "核对原任务创建结果"))
        }
    }

    suspend fun replayRetry(id: String, freshlyConfirmed: Boolean) = withContext(Dispatchers.IO) {
        initialize()
        segmentOperations.withLock {
            try {
                val record = store.read(id)
                val current = targetFor(record)
                client(current).replayRetry(id, freshlyConfirmed)
                publish(message = "已核对原重试请求，没有另发新的重试请求。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                publish(message = describe(error, "核对原重试请求"))
            }
        }
    }

    /**
     * The target comes only from the generated owner-scoped destination catalogue. The current page's
     * explicit consent and the catalogue's current owner/server binding are both required.
     */
    suspend fun start(
        versionId: String,
        destination: NoteAsrDestinationDto,
        freshlyConfirmed: Boolean,
        language: String = "auto",
    ): String = withContext(Dispatchers.IO) {
        initialize()
        check(state.value.newTaskAvailable) { state.value.newTaskProblem }
        require(freshlyConfirmed) { "上传同意不能替代转写发送同意" }
        sync.withLock {
            val current = target() ?: error("请先登录")
            check(state.value.destinationBinding == current.binding) { "账号或服务器已变化，请重新读取转写服务列表" }
            check(state.value.sourceBinding == current.binding) { "账号或服务器已变化，请重新读取已保存材料" }
            check(state.value.destinations.any { it == destination }) { "转写服务已变化，请刷新并重新确认" }
            require(language in destination.languages) { "当前目标不支持所选语言" }
            val source = state.value.sources.firstOrNull { it.versionId == versionId }
                ?: error("服务器上找不到这份已保存材料，请刷新后重试")
            val material = runCatching { materials.read(versionId) }.getOrNull()
            val record = store.createIntent(
                source = source,
                material = material,
                binding = current.binding,
                ownerName = current.name,
                destination = destination.asAsrConsent(),
                language = language,
                destinationInfo = destination,
            )
            publish()
            try {
                client(current).start(record)
                publish(message = "任务已保存；开始时选择的材料和转写服务不会随笔记修改而改变。")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                publish(message = describe(error, "创建转写任务"))
            }
            record.taskId
        }
    }

    fun clearMessage() {
        mutableState.update { it.copy(message = null) }
    }

    private fun targetFor(record: NoteAsrTaskRecord): NoteUploadTarget {
        val current = target() ?: throw UploadSessionChangedException()
        if (current.binding != record.binding) throw UploadSessionChangedException()
        return current
    }

    private fun client(target: NoteUploadTarget) = NoteAsrClient(
        store, materials, clients.noteUploadApiService(target.binding), target.binding, target.name,
    )

    private fun publish(message: String? = null) {
        val loaded = try { store.load() } catch (_: Exception) { NoteAsrTasksState(loaded = true, loadFailed = true) }
        mutableState.update {
            it.copy(
                loaded = true,
                tasks = loaded.tasks,
                loadFailed = loaded.loadFailed,
                message = message,
            )
        }
    }

    private fun describe(error: Exception, action: String): String = when {
        error is UploadSessionChangedException || error is NoteAsrBindingChangedException ->
            "账号或服务器已变化；$action 未继续。旧任务和已完成内容保留。"
        error is HttpException && error.code() == 401 ->
            "$action 需要重新登录；没有使用新账号访问旧任务。"
        error is HttpException && error.code() == 403 ->
            "服务器暂不允许此账号使用转写服务。请确认账号权限后重试。"
        error is HttpException && error.code() == 404 ->
            "$action 没有找到原任务，不会自动新建任务。请刷新后核对。"
        error is HttpException && error.code() == 409 ->
            "$action 遇到材料或任务进度冲突。相关记录仍保留，请刷新后核对。"
        error is HttpException && error.code() == 413 ->
            "$action 超出服务器允许的材料范围。原材料仍保留，请检查材料范围后重试。"
        error is HttpException && error.code() == 429 ->
            "$action 暂时无法继续，请稍后重试；没有自动再次发送。"
        error is NoteAsrTaskMissingException -> error.message ?: "$action 未确认。"
        error is NoteAsrRequestRejectedException -> error.message ?: "$action 被服务器拒绝。"
        error is IOException -> "$action 暂时没有得到确认。请刷新核对原任务，不会把超时当作成功。"
        else -> "$action 暂时没有得到确认。已保存材料和已有结果仍保留，请刷新后核对。"
    }

    companion object {
        private val RECONCILABLE_PHASES = setOf(
            NoteAsrIntentPhase.Submitting,
            NoteAsrIntentPhase.VerificationPending,
            NoteAsrIntentPhase.Accepted,
        )
    }
}
