package com.pim.app.notes

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.work.*
import com.pim.app.recording.RecordingFileStore
import com.pim.core.auth.TokenManager
import com.pim.core.network.BoundUploadSession
import com.pim.core.network.ApiClientProvider
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import com.pim.core.settings.ServerSessionCommitResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class NoteUploadTarget(
    val binding: BoundUploadSession,
    val name: String,
    val generation: Long = 0L,
)
data class NoteAutoSubmitRegistration(val authorized: Boolean, val scheduled: Boolean)

@Singleton
class NoteUploadRepository @Inject constructor(@ApplicationContext private val context: Context,
    private val sessions: TokenManager, private val settings: ServerSettingsStore,
    private val clients: ApiClientProvider? = null) {
    private val store = NoteUploadStore.at(context.noBackupFilesDir)
    private val notes = NoteFileStore(File(context.noBackupFilesDir, "notes"))
    private val materials = NoteMaterialStore.at(context.noBackupFilesDir)
    private val recordings = RecordingFileStore(File(context.noBackupFilesDir, "recordings"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialization = Mutex()
    private val autoSubmitLock = Mutex()
    private val mutableState = MutableStateFlow(NoteUploadsState())
    val state = mutableState.asStateFlow()
    private val autoSubmitStore = NoteAutoSubmitStore(context)
    private val mutableAutoSubmitAuthorization = MutableStateFlow(autoSubmitStore.authorization())
    val autoSubmitAuthorization = mutableAutoSubmitAuthorization.asStateFlow()
    private val workManager get() = WorkManager.getInstance(context)
    private var busyJobIds: Set<String> = emptySet()
    private var jobMessages: Map<String, String> = emptyMap()
    private var mergePreviews: Map<String, NoteConflictMergePreview> = emptyMap()

    suspend fun authorizeAutoSubmit(target: NoteUploadTarget): Boolean = withContext(Dispatchers.IO) {
        autoSubmitLock.withLock {
            val oldIds = autoSubmitStore.pendingVersionIds()
            val previous = autoSubmitStore.authorization()
            val authorization = NoteAutoSubmitAuthorization(target.binding.serverIdentity, target.binding.ownerId)
            val committed = settings.commitSessionIfCurrentServer(target.binding.serverIdentity) {
                val current = sessions.snapshot()
                current.tokens != null && current.ownerId == target.binding.ownerId && current.serverIdentity == target.binding.serverIdentity &&
                    autoSubmitStore.authorize(target)
            }
            if (committed != ServerSessionCommitResult.Committed) return@withLock false
            mutableAutoSubmitAuthorization.value = authorization
            if (previous == authorization) oldIds.forEach { id -> scheduleSafely(id) }
            else cancelAutoSubmitWorks(oldIds)
            true
        }
    }

    suspend fun authorizeAutoSubmitForVersion(versionId: String, target: NoteUploadTarget): NoteAutoSubmitRegistration =
        withContext(Dispatchers.IO) {
            autoSubmitLock.withLock {
                val oldIds = autoSubmitStore.pendingVersionIds()
                val previous = autoSubmitStore.authorization()
                val authorization = NoteAutoSubmitAuthorization(target.binding.serverIdentity, target.binding.ownerId)
                val committed = settings.commitSessionIfCurrentServer(target.binding.serverIdentity) {
                    val current = sessions.snapshot()
                    current.tokens != null && current.ownerId == target.binding.ownerId && current.serverIdentity == target.binding.serverIdentity &&
                        autoSubmitStore.authorizeForVersion(target, versionId)
                }
                if (committed != ServerSessionCommitResult.Committed) return@withLock NoteAutoSubmitRegistration(false, false)
                mutableAutoSubmitAuthorization.value = authorization
                if (previous != authorization) cancelAutoSubmitWorks(oldIds - versionId)
                val ids = if (previous == authorization) oldIds + versionId else setOf(versionId)
                val scheduled = ids.map(::scheduleSafely).all { it }
                NoteAutoSubmitRegistration(true, scheduled)
            }
        }

    suspend fun submitIfAuthorized(versionId: String): NoteAutoSubmitRegistration = withContext(Dispatchers.IO) {
        autoSubmitLock.withLock {
            val current = target() ?: return@withLock NoteAutoSubmitRegistration(false, false)
            val authorization = NoteAutoSubmitAuthorization(current.binding.serverIdentity, current.binding.ownerId)
            if (autoSubmitStore.authorization() != authorization) return@withLock NoteAutoSubmitRegistration(false, false)
            val committed = settings.commitSessionIfCurrentServer(current.binding.serverIdentity) {
                val snapshot = sessions.snapshot()
                snapshot.tokens != null && snapshot.ownerId == current.binding.ownerId && snapshot.serverIdentity == current.binding.serverIdentity &&
                    autoSubmitStore.addIntentIfAuthorized(current, versionId)
            }
            if (committed != ServerSessionCommitResult.Committed) return@withLock NoteAutoSubmitRegistration(false, false)
            NoteAutoSubmitRegistration(true, scheduleSafely(versionId))
        }
    }

    suspend fun revokeAutoSubmitDurably(): Boolean = withContext(Dispatchers.IO) {
        autoSubmitLock.withLock {
            val (committed, ids) = autoSubmitStore.revoke()
            if (!committed) return@withLock false
            mutableAutoSubmitAuthorization.value = null
            cancelAutoSubmitWorks(ids)
            true
        }
    }

    suspend fun resumeAutoSubmits() = withContext(Dispatchers.IO) {
        autoSubmitLock.withLock {
            val authorization = autoSubmitStore.authorization() ?: return@withLock
            val binding = target()?.binding ?: return@withLock
            if (authorization != NoteAutoSubmitAuthorization(binding.serverIdentity, binding.ownerId)) return@withLock
            autoSubmitStore.pendingVersionIds().forEach { id ->
                val intent = autoSubmitStore.intent(id) ?: return@forEach
                if (intent.binding == binding) scheduleSafely(id)
            }
        }
    }

    internal suspend fun processAutoSubmit(versionId: String): AutoSubmitWorkerOutcome = withContext(Dispatchers.IO) {
        autoSubmitLock.withLock {
            val intent = autoSubmitStore.intent(versionId) ?: return@withLock AutoSubmitWorkerOutcome.Revoked
            if (autoSubmitStore.authorization() != NoteAutoSubmitAuthorization(intent.serverIdentity, intent.ownerId)) {
                autoSubmitStore.removeIntent(versionId)
                return@withLock AutoSubmitWorkerOutcome.Revoked
            }
            val entry = NoteMaterialStore.at(context.noBackupFilesDir).entries().firstOrNull { it.id == versionId }
                ?: return@withLock AutoSubmitWorkerOutcome.Retry
            when (entry.phase) {
                NoteMaterialPhase.Preparing -> return@withLock AutoSubmitWorkerOutcome.Retry
                NoteMaterialPhase.Failed -> return@withLock AutoSubmitWorkerOutcome.Deferred
                NoteMaterialPhase.Ready -> Unit
            }
            if (target()?.binding != intent.binding) return@withLock AutoSubmitWorkerOutcome.Deferred
            try {
                submit(versionId, NoteUploadTarget(intent.binding, intent.ownerName))
                check(autoSubmitStore.removeIntent(versionId))
                AutoSubmitWorkerOutcome.Submitted
            } catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (error: Exception) { if (target()?.binding != intent.binding) AutoSubmitWorkerOutcome.Deferred else throw error }
        }
    }

    private fun scheduleAutoSubmitLocked(versionId: String): Boolean {
        val intent = autoSubmitStore.intent(versionId) ?: return false
        val authorization = autoSubmitStore.authorization() ?: return false
        if (authorization != NoteAutoSubmitAuthorization(intent.serverIdentity, intent.ownerId)) return false
        val entry = NoteMaterialStore.at(context.noBackupFilesDir).entries().firstOrNull { it.id == versionId } ?: return false
        return enqueueNoteAutoSubmit(workManager, versionId, entry.phase)
    }

    private fun cancelAutoSubmitWorks(ids: Set<String>) {
        ids.forEach { id -> runCatching { cancelNoteAutoSubmit(workManager, id) } }
    }

    private fun scheduleSafely(versionId: String): Boolean = try { scheduleAutoSubmitLocked(versionId) }
    catch (error: kotlinx.coroutines.CancellationException) { throw error }
    catch (_: Exception) { false }

    suspend fun initialize() = withContext(Dispatchers.IO) {
        initialization.withLock {
            if (state.value.loaded) return@withLock
            refresh()
            state.value.jobs.filter { it.phase in resumable }.forEach { enqueue(it.id) }
            resumeAutoSubmits()
            val target = target()
            if (clients != null && target != null) {
                state.value.jobs.filter { job ->
                    BoundUploadSession(job.serverIdentity, job.ownerId) == target.binding &&
                        job.phase in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict, NoteUploadPhase.WaitingForNetwork) &&
                        (job.serverUpload == null ||
                            (job.serverUpload.hasConflict && job.conflictRemoteVersion == null))
                }.forEach { job -> scope.launch { reconcile(job.id, notify = false) } }
            }
            scope.launch { workManager.getWorkInfosByTagFlow(NoteUploadWorker.TAG).collect { refresh() } }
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

    suspend fun submit(versionId: String, confirmed: NoteUploadTarget): String = withContext(Dispatchers.IO) {
        val snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(versionId)
        var job: NoteUploadJob? = null
        val committed = settings.commitSessionIfCurrentServer(confirmed.binding.serverIdentity) {
            val current = sessions.snapshot()
            if (current.tokens == null || current.ownerId != confirmed.binding.ownerId || current.serverIdentity != confirmed.binding.serverIdentity) false
            else { job = store.create(snapshot, confirmed.binding.serverIdentity, confirmed.binding.ownerId, confirmed.name); true }
        }
        check(committed == ServerSessionCommitResult.Committed) { "Upload account or server changed" }
        val pinned = checkNotNull(job)
        refresh()
        if (pinned.phase in resumable) enqueue(pinned.id)
        pinned.id
    }

    suspend fun resume(id: String) = withContext(Dispatchers.IO) {
        val old = store.read(id)
        check(target()?.binding == BoundUploadSession(old.serverIdentity, old.ownerId)) { "Please sign in to the original account and server" }
        val job = store.update(id) {
            if (it.phase in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict)) it
            else it.queuedForExplicitRetry()
        }
        if (job.phase == NoteUploadPhase.Queued) {
            refresh(); enqueue(id, ExistingWorkPolicy.REPLACE)
        }
    }

    suspend fun pause(id: String) = withContext(Dispatchers.IO) {
        store.update(id) {
            if (it.phase in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict)) it
            else it.copy(phase = NoteUploadPhase.Paused, problem = "后续上传已暂停；已发出的分块会核对结果")
        }
        refresh()
    }

    suspend fun refreshReceipt(id: String): String = withContext(Dispatchers.IO) {
        reconcile(id, notify = true)
    }

    suspend fun promoteConflict(jobId: String, selectedVersionId: String): String = withContext(Dispatchers.IO) {
        setBusy(jobId, true)
        try {
            val job = store.read(jobId)
            val current = target() ?: return@withContext failPromotion(jobId, "请先登录原账号和服务器后再选择保留版本")
            if (current.binding != BoundUploadSession(job.serverIdentity, job.ownerId)) {
                return@withContext failPromotion(jobId, "该冲突属于原账号和服务器；请切回原目标后再选择")
            }
            val api = clients?.noteUploadApiService(current.binding)
                ?: return@withContext failPromotion(jobId, "当前页面无法访问服务器；本机材料和双方摘要仍保留")
            val promoted = NoteUploadReconciler(store, api).promote(jobId, selectedVersionId)
            val message = if (promoted.resolutionVersionId == promoted.versionId) {
                "已保留本机固定版本；服务器当前版本已按 CAS 更新，双方原始材料仍保留"
            } else {
                "已保留服务器版本；本机固定版本材料仍保留，没有删除任何一方"
            }
            setMessage(jobId, message)
            message
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: retrofit2.HttpException) {
            if (error.code() == 409) {
                val job = runCatching { store.read(jobId) }.getOrNull()
                if (job != null) runCatching { refreshReceiptInternal(job) }
                failPromotion(jobId,
                    "服务器当前版本已变化，CAS 拒绝本次选择；双方完整材料和摘要仍保留，请重新核对后再选择")
            } else {
                failPromotion(jobId, "服务器未接受保留版本（HTTP ${error.code()}）；双方材料仍保留")
            }
        } catch (_: Exception) {
            failPromotion(jobId, "未能确认保留版本；双方材料与本机回执仍保留，请刷新后重试")
        } finally {
            setBusy(jobId, false)
            refresh()
        }
    }

    /**
     * F09 段落/相容材料合并预览。只在已确认的冲突任务上读取本机固定版本、服务端当前版
     * 和可用的基线版本；不改变任何 upload job 或服务端当前态。
     */
    suspend fun previewConflictMerge(jobId: String): NoteConflictMergePreview = withContext(Dispatchers.IO) {
        val preview = loadConflictMerge(jobId)
        mergePreviews = mergePreviews + (jobId to preview)
        refresh()
        setMessage(
            jobId,
            "可无损合并 ${preview.blocks.size - preview.conflicts.size} 个块；" +
                "冲突 ${preview.conflicts.size} 个；新增材料 本机 ${preview.localOnlyBlockIds.size} / " +
                "云端 ${preview.remoteOnlyBlockIds.size}。双方完整版本仍保留。",
        )
        preview
    }

    /**
     * 把合并结果落到一篇新本机笔记。`adoptServerConflicts` 只替换逐段/材料冲突处，
     * 其他相容合并结果继续保留；不会把新笔记绑定到原版本，也不会伪造跨设备解决回执。
     */
    suspend fun materializeConflictMerge(jobId: String, adoptServerConflicts: Boolean): String =
        withContext(Dispatchers.IO) {
            val preview = loadConflictMerge(jobId)
            val job = store.read(jobId)
            val confirmed = target() ?: throw IOException("请先登录原账号和服务器后再合并")
            if (confirmed.binding != BoundUploadSession(job.serverIdentity, job.ownerId)) {
                throw IOException("该冲突属于原账号和服务器；请切回原目标后再合并")
            }
            val api = clients?.noteUploadApiService(confirmed.binding)
                ?: throw IOException("当前页面无法访问服务器")
            val remote = readVersionInput(api, job, preview.remoteVersionId, requireCurrent = true)
            val localSnapshot = materials.uploadSnapshot(job.versionId)
            val localInput = decodeSnapshotInput(localSnapshot)
            val blocks = if (adoptServerConflicts) preview.remoteAdoptedBlocks else preview.blocks
            val remoteBytes = downloadNeededRemotePhotos(api, remote.first, localSnapshot, blocks)
            val afterDownload = target()
            require(afterDownload != null && afterDownload.binding == confirmed.binding &&
                afterDownload.generation == confirmed.generation) {
                "账号或服务器在合并期间变化；未创建合并稿"
            }
            val result = NoteConflictMaterializer(notes, materials, recordings).materialize(
                source = localSnapshot,
                blocks = blocks,
                title = if (adoptServerConflicts) {
                    "合并稿（采用云端冲突段）· ${localInput.document.title}"
                } else {
                    "合并稿 · ${localInput.document.title}"
                },
                remotePhotoBytes = remoteBytes,
            )
            val message = buildString {
                append(if (adoptServerConflicts) "已创建合并稿并采用云端冲突内容：" else "已创建合并稿并保留本机冲突内容：")
                append(result.noteId)
                append("；${result.blockCount} 个块，${result.photoCount} 张照片，${result.inkCount} 个手写块")
                if (result.recordingCount > 0) append("，${result.recordingCount} 条录音")
                if (result.recordingFailures.isNotEmpty()) {
                    append("；部分录音未复制，原件仍保留：")
                    append(result.recordingFailures.take(2).joinToString("；"))
                }
                append("。新笔记身份独立，未绑定原上传任务或服务端版本。")
            }
            mergePreviews = mergePreviews + (jobId to preview)
            setMessage(jobId, message)
            refresh()
            result.noteId
        }

    /**
     * 离线复制本机固定版本到新笔记。该入口不访问网络，也不复用原 note/version/upload
     * 身份；恢复网络后不会产生原版本回执或自动解决原冲突。
     */
    suspend fun copyConflictVersionToNewNote(jobId: String, versionId: String): String =
        withContext(Dispatchers.IO) {
            val job = store.read(jobId)
            require(versionId == job.versionId) {
                "离线复制只接受本机固定版本；服务器当前版需要联网按需读取"
            }
            val snapshot = materials.uploadSnapshot(job.versionId)
            val input = decodeSnapshotInput(snapshot)
            val result = NoteConflictMaterializer(notes, materials, recordings).materialize(
                source = snapshot,
                blocks = input.document.blocks,
                title = "离线副本 · ${input.document.title}",
            )
            val message = buildString {
                append("已离线复制本机固定版本到新笔记：")
                append(result.noteId)
                append("；${result.blockCount} 个块，${result.photoCount} 张照片，${result.inkCount} 个手写块")
                if (result.recordingCount > 0) append("，${result.recordingCount} 条录音")
                if (result.recordingFailures.isNotEmpty()) {
                    append("；部分录音未复制，原件仍保留：")
                    append(result.recordingFailures.take(2).joinToString("；"))
                }
                append("。原冲突双方、上传任务和服务端回执均未改变。")
            }
            setMessage(jobId, message)
            refresh()
            result.noteId
        }

    /** 离线复制本机固定版本的正文到系统剪贴板；不会读取云端当前版本。 */
    suspend fun copyConflictTextToClipboard(jobId: String): String = withContext(Dispatchers.IO) {
        val job = store.read(jobId)
        val input = decodeSnapshotInput(materials.uploadSnapshot(job.versionId))
        val text = input.document.blocks
            .filter { it.string("kind") == "markdown" }
            .joinToString("\n\n") { it.string("text") }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("PIM 本机冲突文字", text))
        setMessage(jobId, "已复制本机固定版本正文；原冲突双方材料仍保留")
        refresh()
        text
    }

    private suspend fun loadConflictMerge(jobId: String): NoteConflictMergePreview {
        val job = store.read(jobId)
        require(job.phase == NoteUploadPhase.Conflict || job.serverUpload?.hasConflict == true) {
            "只有已确认的版本冲突才能做内容合并预览"
        }
        val confirmed = target() ?: throw IOException("请先登录原账号和服务器")
        if (confirmed.binding != BoundUploadSession(job.serverIdentity, job.ownerId)) {
            throw IOException("该冲突属于原账号和服务器；请切回原目标")
        }
        val api = clients?.noteUploadApiService(confirmed.binding)
            ?: throw IOException("当前页面无法访问服务器")
        val remoteVersionId = job.serverUpload?.currentVersionId?.takeIf { it != job.versionId }
            ?: throw IOException("服务器未给出另一当前版本，无法逐段比较")
        val localSnapshot = materials.uploadSnapshot(job.versionId)
        val localInput = decodeSnapshotInput(localSnapshot)
        val remote = readVersionInput(api, job, remoteVersionId, requireCurrent = true)
        val base = job.baseVersionId?.takeIf { it != job.versionId }?.let { id ->
            runCatching { readVersionInput(api, job, id, requireCurrent = false) }.getOrNull()?.second
        }
        val merged = NoteConflictMerge.merge(
            base = base?.document,
            local = localInput.document,
            remote = remote.second.document,
        )
        val after = target()
        if (after?.binding != confirmed.binding || after.generation != confirmed.generation) {
            throw IOException("账号或服务器在合并预览期间变化；未写入任何内容")
        }
        return NoteConflictMergePreview(
            jobId = job.id,
            noteId = job.noteId,
            localVersionId = job.versionId,
            remoteVersionId = remoteVersionId,
            baseVersionId = job.baseVersionId,
            localTitle = localInput.document.title,
            remoteTitle = remote.second.document.title,
            blocks = merged.blocks,
            remoteAdoptedBlocks = merged.remoteAdoptedBlocks,
            conflicts = merged.conflicts,
            localOnlyBlockIds = merged.localOnlyBlockIds,
            remoteOnlyBlockIds = merged.remoteOnlyBlockIds,
        )
    }

    private suspend fun readVersionInput(
        api: com.pim.core.network.ApiService,
        job: NoteUploadJob,
        versionId: String,
        requireCurrent: Boolean,
    ): Pair<com.pim.core.contract.NoteMaterialVersionDto, NoteMaterialInput> {
        val response = api.getNoteMaterialVersion(versionId)
        if (response.code != 0) {
            throw IOException(response.message.ifBlank { "服务器版本暂时无法读取" })
        }
        val version = response.data
            ?: throw IOException(response.message.ifBlank { "服务器版本暂时无法读取" })
        require(version.upload.versionId == versionId && version.upload.noteId == job.noteId) {
            "服务器返回了其他笔记的版本"
        }
        val input = NoteJson.decodeFromString<NoteMaterialInput>(version.inputJson)
        val manifest = NoteJson.decodeFromString<NoteMaterialManifest>(version.manifestJson)
        require(input.id == versionId && input.document.id == job.noteId &&
            input.document.revision == manifest.revision &&
            manifest.versionId == versionId && manifest.noteId == job.noteId &&
            manifest.inputSha256 == materialDigest(version.inputJson)) {
            "服务器固定版本正文与清单不一致"
        }
        if (requireCurrent) {
            require(version.upload.phase == "Uploaded" && !version.upload.hasConflict &&
                version.upload.isCurrent && version.upload.currentVersionId == versionId) {
                "服务器当前版本尚未完整或已变化"
            }
        }
        return version to input
    }

    private suspend fun downloadNeededRemotePhotos(
        api: com.pim.core.network.ApiService,
        remote: com.pim.core.contract.NoteMaterialVersionDto,
        local: NoteUploadSnapshot,
        blocks: List<kotlinx.serialization.json.JsonObject>,
    ): Map<String, ByteArray> {
        val manifest = NoteJson.decodeFromString<NoteMaterialManifest>(remote.manifestJson)
        val localByPath = local.files.associateBy { it.path }
        val needed = blocks.filter { it.string("kind") == "photo" }
            .map { NoteFileStore.photoPath(it) to it.string("sha256") }
            .filter { (path, sha) -> localByPath[path]?.sha256 != sha }
            .distinctBy { it.first }
        val result = mutableMapOf<String, ByteArray>()
        needed.forEach { (path, expectedSha) ->
            val index = manifest.files.indexOfFirst { it.path == path && it.kind == NoteMaterialKind.Photo }
            require(index >= 0) { "服务器清单缺少合并所需照片：$path" }
            val descriptor = manifest.files[index]
            require(descriptor.sha256 == expectedSha) { "服务器照片身份与合并块不一致：$path" }
            val response = api.downloadNoteMaterialFile(remote.upload.versionId, index)
            require(response.isSuccessful) { "服务器照片下载失败：$path" }
            val bytes = response.body()?.bytes() ?: throw IOException("服务器照片内容为空：$path")
            require(bytes.size.toLong() == descriptor.sizeBytes &&
                materialDigest(bytes.inputStream()) == descriptor.sha256) {
                "服务器照片长度或摘要校验失败：$path"
            }
            result[path] = bytes
        }
        return result
    }

    private fun decodeSnapshotInput(snapshot: NoteUploadSnapshot): NoteMaterialInput =
        NoteJson.decodeFromString<NoteMaterialInput>(snapshot.inputJson).also { input ->
            input.document.validate()
            require(input.id == snapshot.versionId && input.document.id == snapshot.noteId) {
                "本机固定材料身份不一致"
            }
        }

    private fun enqueue(id: String, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        workManager.enqueueUniqueWork("note-upload-$id", policy, noteUploadRequest(id, store.read(id).serverIdentity)).result.get()
    }

    private suspend fun reconcile(id: String, notify: Boolean): String {
        setBusy(id, true)
        return try {
            val result = refreshReceiptInternal(store.read(id))
            val message = when {
                result.phase == NoteUploadPhase.Conflict -> "已重新核对：服务器仍有版本冲突，双方材料保留"
                result.serverUpload?.phase == "Uploaded" -> "已重新核对：服务器确认整版材料"
                else -> "已重新核对服务器逐块回执"
            }
            if (notify) setMessage(id, message)
            message
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: retrofit2.HttpException) {
            val message = if (error.code() == 404) {
                "服务器未返回该固定版本；本机材料与上次回执保留"
            } else {
                "服务器回执暂时无法读取（HTTP ${error.code()}）；本机材料与上次回执保留"
            }
            if (notify) setMessage(id, message)
            message
        } catch (_: Exception) {
            val message = "未能读取服务器回执；本机材料与上次回执保留"
            if (notify) setMessage(id, message)
            message
        } finally {
            setBusy(id, false)
            refresh()
        }
    }

    private suspend fun refreshReceiptInternal(job: NoteUploadJob): NoteUploadJob {
        val current = target() ?: throw java.io.IOException("请先登录原账号和服务器")
        if (current.binding != BoundUploadSession(job.serverIdentity, job.ownerId)) {
            throw java.io.IOException("该任务属于原账号和服务器")
        }
        val api = clients?.noteUploadApiService(current.binding)
            ?: throw java.io.IOException("当前页面无法访问服务器")
        return NoteUploadReconciler(store, api).refresh(job.id)
    }

    private fun failPromotion(jobId: String, message: String): String {
        setMessage(jobId, message)
        return message
    }

    private fun setBusy(id: String, busy: Boolean) {
        synchronized(this) {
            busyJobIds = if (busy) busyJobIds + id else busyJobIds - id
            mutableState.value = state.value.copy(
                busyJobIds = busyJobIds,
                jobMessages = jobMessages,
                mergePreviews = mergePreviews,
            )
        }
    }

    private fun setMessage(id: String, message: String) {
        synchronized(this) {
            jobMessages = jobMessages + (id to message)
            mutableState.value = state.value.copy(
                busyJobIds = busyJobIds,
                jobMessages = jobMessages,
                mergePreviews = mergePreviews,
            )
        }
    }

    private fun refresh() {
        synchronized(this) {
            try {
                mutableState.value = store.load().copy(
                    busyJobIds = busyJobIds,
                    jobMessages = jobMessages,
                    mergePreviews = mergePreviews,
                )
            } catch (_: Exception) {
                mutableState.value = state.value.copy(
                    loadFailed = true,
                    busyJobIds = busyJobIds,
                    jobMessages = jobMessages,
                    mergePreviews = mergePreviews,
                )
            }
        }
    }

    companion object { private val resumable = setOf(NoteUploadPhase.Queued, NoteUploadPhase.Uploading, NoteUploadPhase.WaitingForNetwork) }
}
