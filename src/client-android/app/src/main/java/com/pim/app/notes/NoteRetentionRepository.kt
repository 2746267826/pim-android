package com.pim.app.notes

import android.content.Context
import com.pim.app.recording.RecordingRepository
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSessionCommitResult
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class NoteRetentionItem(
    val jobId: String,
    val versionId: String,
    val noteId: String,
    val title: String?,
    val revision: Long,
    val serverPhase: String?,
    val isCurrent: Boolean?,
    val hasConflict: Boolean?,
    val sizeBytes: Long,
    val state: NoteRetentionState,
    val reason: String?,
    val attempts: Int,
    val cloudVerifiedAtMillis: Long?,
    val deletedPaths: Int,
    val releasedBytes: Long,
    val failures: List<String>,
    val crossDeviceResolutionBlocked: Boolean,
)

data class NoteRetentionSummary(
    val localVersionCount: Int = 0,
    val localBytes: Long = 0,
    val uploadedCount: Int = 0,
    val cleanedCount: Int = 0,
    val cleanedBytes: Long = 0,
    val protectedCount: Int = 0,
    val protectedBytes: Long = 0,
    val pendingCount: Int = 0,
    val pendingBytes: Long = 0,
    val failedCount: Int = 0,
    val crossDeviceBlockedCount: Int = 0,
    val ephemeralFiles: Int = 0,
    val ephemeralBytes: Long = 0,
    val playerCacheFiles: Int = 0,
    val thumbnailCacheFiles: Int = 0,
    val pageRestoreCacheFiles: Int = 0,
    val items: List<NoteRetentionItem> = emptyList(),
)

/**
 * Q07 设置页与后台清理的入口。它不绕过 [NoteRetentionEngine] 的任何保护条件，
 * 只负责把当前账号/服务器、录音活动与持久回执接到编排器上。
 */
@Singleton
class NoteRetentionRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val tokens: TokenManager,
    private val settings: ServerSettingsStore,
    private val clients: ApiClientProvider,
    private val recordingRepository: RecordingRepository,
    private val usage: NoteMaterialUsage,
) {
    private val notesRoot = File(context.noBackupFilesDir, "notes")
    private val recordingRoot = File(context.noBackupFilesDir, "recordings")
    private val jobs = NoteUploadStore.at(context.noBackupFilesDir)
    private val materials = NoteMaterialStore.at(context.noBackupFilesDir)
    private val notes = NoteFileStore(notesRoot)
    private val recordings = com.pim.app.recording.RecordingFileStore(recordingRoot)
    private val history = NoteEditHistoryStore(File(notesRoot, ".edit-history"))
    private val ephemeral = NoteEphemeralCache.at(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialization = Mutex()
    private var initialized = false

    fun initialize() {
        scope.launch {
            initialization.withLock {
                if (initialized) return@withLock
                recoverStaging()
                initialized = true
                // 启动阶段只恢复上次中断的暂存目录。自动清理由完整 Uploaded 回执
                // （Worker）、关闭编辑页或设置页“检查当前保留项”触发，避免与用户
                // 正在打开的笔记抢跑。
            }
        }
    }

    fun afterUploaded(jobId: String) {
        scope.launch { attemptNow(jobId) }
    }

    fun requestRetryForJob(jobId: String) {
        scope.launch { attemptNow(jobId) }
    }

    fun requestRetryForNote(noteId: String) {
        scope.launch {
            recoverStaging()
            jobs.jobs().filter { it.noteId == noteId }.forEach { attemptWithoutRecovery(it.id) }
        }
    }

    suspend fun attemptNow(jobId: String): NoteUploadJob? = withContext(Dispatchers.IO) {
        recoverStaging()
        attemptWithoutRecovery(jobId)
    }

    private suspend fun attemptWithoutRecovery(jobId: String): NoteUploadJob? {
        val target = target()
        val engine = NoteRetentionEngine(
            jobs = jobs,
            materials = materials,
            notes = notes,
            recordings = recordings,
            history = history,
            usage = usage,
            api = target?.let { clients.noteUploadApiService(it.binding) },
            boundTarget = { target()?.binding },
            recordingProtection = ::recordingProtection,
        )
        return runCatching { engine.attempt(jobId) }.getOrNull()
    }

    suspend fun retryNow(): NoteRetentionSummary = withContext(Dispatchers.IO) {
        recoverStaging()
        jobs.jobs().forEach { job ->
            if (job.retention.state != NoteRetentionState.Cleaned) attemptWithoutRecovery(job.id)
        }
        summary()
    }

    suspend fun clearEphemeralCache(): NoteEphemeralCache.ClearResult = withContext(Dispatchers.IO) {
        ephemeral.clear()
    }

    suspend fun ephemeralStats(): NoteEphemeralCache.Stats = withContext(Dispatchers.IO) {
        ephemeral.stats()
    }

    suspend fun summary(): NoteRetentionSummary = withContext(Dispatchers.IO) {
        val materialEntries = runCatching { materials.entries() }.getOrDefault(emptyList())
        val entryByVersion = materialEntries.associateBy { it.id }
        val currentJobs = jobs.jobs()
        val jobVersions = currentJobs.map { it.versionId }.toSet()
        val cache = ephemeral.stats()
        val items = currentJobs
            .filter { it.phase in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict) ||
                it.retention.state != NoteRetentionState.Pending }
            .sortedByDescending { it.createdAtMillis }
            .map { job ->
                NoteRetentionItem(
                    jobId = job.id,
                    versionId = job.versionId,
                    noteId = job.noteId,
                    title = job.localVersion?.title,
                    revision = job.revision,
                    serverPhase = job.serverUpload?.phase,
                    isCurrent = job.serverUpload?.isCurrent,
                    hasConflict = job.serverUpload?.hasConflict,
                    sizeBytes = entryByVersion[job.versionId]?.sizeBytes ?: 0L,
                    state = job.retention.state,
                    reason = job.retention.reason,
                    attempts = job.retention.attempts,
                    cloudVerifiedAtMillis = job.retention.cloudVerifiedAtMillis,
                    deletedPaths = job.retention.deletedPaths,
                    releasedBytes = job.retention.releasedBytes,
                    failures = job.retention.failures,
                    crossDeviceResolutionBlocked = job.retention.crossDeviceResolutionBlocked,
                )
            }
        val orphanConversions = materialEntries.filter { it.id !in jobVersions }
        var cleanedCount = 0
        var cleanedBytes = 0L
        var protectedCount = 0
        var protectedBytes = 0L
        var failedCount = 0
        var crossDeviceBlockedCount = 0
        var uploadedCount = 0
        var pendingCount = orphanConversions.size
        var pendingBytes = orphanConversions.sumOf { it.sizeBytes }
        currentJobs.forEach { job ->
            val bytes = entryByVersion[job.versionId]?.sizeBytes ?: 0L
            when (job.retention.state) {
                NoteRetentionState.Cleaned -> {
                    uploadedCount++
                    cleanedCount++
                    cleanedBytes += job.retention.releasedBytes
                }
                NoteRetentionState.Protected -> {
                    if (job.phase == NoteUploadPhase.Uploaded || job.phase == NoteUploadPhase.Conflict) uploadedCount++
                    protectedCount++
                    protectedBytes += bytes
                    if (job.retention.crossDeviceResolutionBlocked) crossDeviceBlockedCount++
                }
                NoteRetentionState.Failed -> {
                    if (job.phase == NoteUploadPhase.Uploaded || job.phase == NoteUploadPhase.Conflict) uploadedCount++
                    failedCount++
                    protectedBytes += bytes
                }
                NoteRetentionState.Pending -> {
                    if (job.phase == NoteUploadPhase.Uploaded) {
                        uploadedCount++
                        pendingCount++
                        pendingBytes += bytes
                    }
                }
            }
        }
        NoteRetentionSummary(
            localVersionCount = materialEntries.size,
            localBytes = runCatching { materials.storeBytes() }.getOrDefault(0L),
            uploadedCount = uploadedCount,
            cleanedCount = cleanedCount,
            cleanedBytes = cleanedBytes,
            protectedCount = protectedCount,
            protectedBytes = protectedBytes,
            pendingCount = pendingCount,
            pendingBytes = pendingBytes,
            failedCount = failedCount,
            crossDeviceBlockedCount = crossDeviceBlockedCount,
            ephemeralFiles = cache.files,
            ephemeralBytes = cache.bytes,
            playerCacheFiles = cache.playerFiles,
            thumbnailCacheFiles = cache.thumbnailFiles,
            pageRestoreCacheFiles = cache.pageRestoreFiles,
            items = items,
        )
    }

    private suspend fun recoverStaging() {
        val recovery = NoteRetentionStagingRecovery(
            notes = notes.recoverRetentionStaging(),
            materials = materials.recoverRetentionStaging(),
            recordings = recordings.recoverRetentionStaging(),
        )
        NoteRetentionRecovery.apply(jobs, recovery)
    }

    private fun recordingProtection(noteId: String): NoteRecordingProtection {
        val state = recordingRepository.state.value
        val session = state.session
        val live = session != null && (session.active || state.preparing)
        val activeSessions = if (live && session != null) setOf(session.id) else emptySet()
        val activeNotes = when {
            state.preparing && session == null -> setOf(noteId)
            live && session?.noteId == noteId -> setOf(noteId)
            else -> emptySet()
        }
        return NoteRecordingProtection(activeNoteIds = activeNotes, activeSessionIds = activeSessions)
    }

    private fun target(): NoteUploadTarget? = runCatching {
        val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
        var result: NoteUploadTarget? = null
        settings.commitSessionIfCurrentServer(origin) {
            val before = tokens.sessionIdentityGeneration()
            val session = tokens.snapshot()
            val after = tokens.sessionIdentityGeneration()
            val ownerId = session.ownerId
            if (before != after || session.tokens == null || session.serverIdentity != origin || ownerId == null) false
            else {
                result = NoteUploadTarget(BoundUploadSession(origin, ownerId), session.ownerName.orEmpty(), after)
                true
            }
        }
        result
    }.getOrNull()
}
