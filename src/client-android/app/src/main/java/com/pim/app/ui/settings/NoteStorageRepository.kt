package com.pim.app.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.notes.NoteMaterialCleanupRecord
import com.pim.app.notes.NoteMaterialCleanupStatus
import com.pim.app.notes.NoteMaterialCleanupStore
import com.pim.app.notes.NoteMaterialStore
import com.pim.app.notes.NoteMaterialUseRegistry
import com.pim.app.notes.NoteUploadPhase
import com.pim.app.notes.NoteUploadJob
import com.pim.app.notes.NoteUploadStore
import com.pim.app.recording.RecordingArchive
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.ACTIVE_PLAYBACK_CACHE_LOCK_NAME
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.work.WorkManager
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import javax.inject.Inject
import javax.inject.Singleton
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val AUTO_CLEANUP_KEY = "note_material_auto_cleanup"

internal fun cacheCategoryFor(name: String): NoteCacheCategory? = when {
    name.startsWith("note-asr-playback-") || name.startsWith("cloud-audio") -> NoteCacheCategory.Player
    name == "note-thumbnails" || name == "thumbnails" ||
        name == "cloud-note-materials" || name == "pim-body-photos" ->
        NoteCacheCategory.Thumbnails
    name == "page-recovery" || name == "page_restore" -> NoteCacheCategory.PageRecovery
    else -> null
}

enum class NoteCacheCategory(val title: String, val description: String) {
    Player("播放器缓存", "在线播放生成的临时音频文件"),
    Thumbnails("图片缩略图", "图片、手写预览和云端按需读取照片的可再生缓存"),
    PageRecovery("页面恢复", "页面恢复与临时编辑状态缓存"),
}

data class NoteCacheCategoryState(
    val category: NoteCacheCategory,
    val bytes: Long = 0,
    val fileCount: Int = 0,
    val lastError: String? = null,
)

data class NoteStorageUiState(
    val loaded: Boolean = false,
    val autoCleanupEnabled: Boolean = true,
    val totalDeviceBytes: Long = 0,
    val uploadedBytes: Long = 0,
    val completedBytes: Long = 0,
    val pendingBytes: Long = 0,
    val protectedBytes: Long = 0,
    val cleanupRecords: List<NoteMaterialCleanupRecord> = emptyList(),
    val receiptStatuses: List<NoteStorageReceiptStatus> = emptyList(),
    val recordingProtections: List<NoteStorageRecordingProtection> = emptyList(),
    val storageNotices: List<String> = emptyList(),
    val caches: List<NoteCacheCategoryState> = NoteCacheCategory.entries.map { NoteCacheCategoryState(it) },
    val message: String? = null,
)

data class NoteStorageReceiptStatus(
    val jobId: String,
    val versionId: String,
    val phase: NoteUploadPhase,
    val receiptPhase: String?,
    val bytes: Long,
    val reason: String,
)

data class NoteStorageRecordingProtection(
    val id: String,
    val title: String,
    val bytes: Long,
    val reason: String,
)

data class NoteCacheClearResult(val removedBytes: Long, val preservedBytes: Long, val error: String?)

@Singleton
class NoteStorageRepository @Inject constructor(@ApplicationContext private val context: Context) {
    private val preferences = context.getSharedPreferences("note-storage-settings", Context.MODE_PRIVATE)
    private val materials = NoteMaterialStore.at(context.noBackupFilesDir)
    private val jobs = NoteUploadStore.at(context.noBackupFilesDir)
    private val cleanup = NoteMaterialCleanupStore.at(context.noBackupFilesDir)
    private val workManager get() = WorkManager.getInstance(context)

    fun autoCleanupEnabled(): Boolean = preferences.getBoolean(AUTO_CLEANUP_KEY, true)

    fun setAutoCleanupEnabled(enabled: Boolean) {
        val wasEnabled = autoCleanupEnabled()
        preferences.edit().putBoolean(AUTO_CLEANUP_KEY, enabled).apply()
        if (enabled && !wasEnabled) {
            runCatching { jobs.load() }.getOrNull()?.jobs.orEmpty()
                .filter { job ->
                    job.phase in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict) &&
                        job.serverUpload?.phase in setOf("Uploaded", "Conflict") &&
                        runCatching { !cleanup.isCompleted(job.versionId) }.getOrDefault(true)
                }
                .distinctBy { it.versionId }
                .forEach { job ->
                    com.pim.app.notes.enqueueNoteMaterialCleanup(
                        workManager,
                        job.versionId,
                        existingWorkPolicy = androidx.work.ExistingWorkPolicy.REPLACE,
                    )
                }
        }
    }

    suspend fun readState(): NoteStorageUiState = withContext(Dispatchers.IO) {
        var cleanupRead = runCatching { cleanup.load() }
        val uploadRead = runCatching { jobs.load() }
        val uploadJobs = uploadRead.getOrNull()?.jobs.orEmpty()
        val initiallyRepresentedVersions = cleanupRead.getOrNull()?.records.orEmpty()
            .map { it.versionId }.toSet()
        val inspectionFailures = mutableListOf<Pair<String, String>>()
        if (cleanupRead.isSuccess && uploadRead.isSuccess && uploadRead.getOrNull()?.loadFailed != true) {
            uploadJobs.asSequence()
                .filter { it.versionId !in initiallyRepresentedVersions }
                .distinctBy { it.versionId }
                .forEach { job ->
                    runCatching {
                        com.pim.app.notes.NoteMaterialCleanupCoordinator(jobs, materials, cleanup)
                            .register(job.versionId)
                    }.onFailure { error ->
                        inspectionFailures += job.versionId to (error.message ?: error::class.java.simpleName)
                    }
                }
            cleanupRead = runCatching { cleanup.load() }
        }
        val records = cleanupRead.getOrNull()?.records.orEmpty()
        val representedVersions = records.map { it.versionId }.toSet()
        val unregisteredJobs = uploadJobs.filter { it.versionId !in representedVersions }
        val autoCleanup = autoCleanupEnabled()
        val referenceStates = records.map { it.versionId }.distinct().associateWith { versionId ->
            runCatching { materials.referencedBlobHashes(versionId) }.getOrNull()
        }
        val recordingProtections = readRecordingProtections()
        val cleanupRecords = records.map { record ->
            val job = uploadJobs.filter { it.versionId == record.versionId }
                .maxByOrNull { it.createdAtMillis }
            val referencedHashes = referenceStates[record.versionId]
            val receipt = job?.serverUpload?.phase ?: record.receipt
            record.copy(
                receipt = receipt,
                serverVersionId = job?.serverUpload?.versionId ?: record.serverVersionId,
                serverCurrentVersionId = job?.serverUpload?.currentVersionId
                    ?: record.serverCurrentVersionId,
                sharedReferenceStatus = referencedHashes?.let { hashes ->
                    if (record.sha256 in hashes) "其他本机版本仍引用" else "无其他本机版本引用"
                } ?: "引用状态未知，材料保留",
                reason = observationReason(
                    record = record,
                    receipt = receipt,
                    autoCleanup = autoCleanup,
                    referencedHashes = referencedHashes,
                    recordingProtections = recordingProtections,
                ) ?: record.reason,
            )
        }
        val notices = buildList {
            cleanupRead.exceptionOrNull()?.let { error ->
                add("本机清理记录无法读取，清理状态未知，材料原件保留并可在存储恢复后重试：" +
                    (error.message ?: error::class.java.simpleName))
            }
            uploadRead.exceptionOrNull()?.let { error ->
                add("上传队列无法读取，回执状态未知，相关本机材料保留：" + (error.message ?: error::class.java.simpleName))
            }
            if (uploadRead.getOrNull()?.loadFailed == true) {
                add("部分上传队列记录无法读取，回执状态未知，相关本机材料保留")
            }
            inspectionFailures.forEach { (versionId, reason) ->
                add("版本 ${versionId.take(8)} 的逐材料检查失败，相关原件保留：$reason")
            }
        }
        val uploaded = cleanupRecords.filter { it.receipt in setOf("Uploaded", "Conflict") }
            .sumOf { it.sizeBytes } + unregisteredJobs.filter {
                com.pim.app.notes.cleanupAuthorization(it) ==
                    com.pim.app.notes.NoteMaterialCleanupAuthorization.Authorized
            }.sumOf { it.totalBytes }
        val completed = records.filter { it.status == NoteMaterialCleanupStatus.Completed }.sumOf { it.releasedBytes }
        val protected = cleanupRecords.filter {
            it.status in setOf(NoteMaterialCleanupStatus.Blocked, NoteMaterialCleanupStatus.Failed) ||
                (it.status == NoteMaterialCleanupStatus.Pending && !it.reason.isNullOrBlank())
        }.sumOf { it.sizeBytes } +
            unregisteredJobs.filter {
                com.pim.app.notes.cleanupAuthorization(it) ==
                    com.pim.app.notes.NoteMaterialCleanupAuthorization.Blocked
            }.sumOf { it.totalBytes }
        val pending = records.filter { it.status != NoteMaterialCleanupStatus.Completed }.sumOf { it.sizeBytes } +
            unregisteredJobs.sumOf { it.totalBytes }
        val cacheStates = NoteCacheCategory.entries.map { cacheState(it) }
        NoteStorageUiState(
            loaded = true,
            autoCleanupEnabled = autoCleanup,
            totalDeviceBytes = context.dataDir.walkTopDown()
                .filter { it.isFile }.sumOf { it.length() },
            uploadedBytes = uploaded,
            completedBytes = completed,
            pendingBytes = pending,
            protectedBytes = protected,
            cleanupRecords = cleanupRecords.sortedWith(
                compareByDescending<NoteMaterialCleanupRecord> { it.lastAttemptAtMillis ?: 0L }.thenBy { it.path },
            ),
            receiptStatuses = unregisteredJobs.map(::receiptStatus),
            recordingProtections = recordingProtections,
            storageNotices = notices,
            caches = cacheStates,
        )
    }

    suspend fun clearCache(category: NoteCacheCategory): NoteCacheClearResult = withContext(Dispatchers.IO) {
        val roots = cacheRoots(category)
        var removed = 0L
        var preserved = 0L
        val errors = mutableListOf<String>()
        var playbackChannel: FileChannel? = null
        var playbackLock: FileLock? = null
        if (category == NoteCacheCategory.Player) {
            try {
                playbackChannel = RandomAccessFile(
                    File(context.cacheDir, ACTIVE_PLAYBACK_CACHE_LOCK_NAME),
                    "rw",
                ).channel
                playbackLock = playbackChannel?.tryLock()
            } catch (_: OverlappingFileLockException) {
                playbackLock = null
            } catch (_: Exception) {
                playbackLock = null
            }
            if (playbackLock == null) {
                runCatching { playbackChannel?.close() }
                preserved = roots.sumOf { root -> root.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
                errors += "播放器缓存正在使用或占用状态无法确认，已保留"
                return@withContext NoteCacheClearResult(0L, preserved, errors.joinToString("；"))
            }
        }
        try {
            roots.forEach { root ->
                if (!root.exists()) return@forEach
                if (category == NoteCacheCategory.Thumbnails &&
                    NoteMaterialUseRegistry.activeNoteUseReason() != null
                ) {
                    preserved += root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    errors += "笔记正在查看或编辑，图片缓存清理延后"
                    return@forEach
                }
                if (cacheRootInUse(root)) {
                    preserved += root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    errors += root.name + "正在使用，已保留"
                    return@forEach
                }
                val bytes = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                val deleted = if (category == NoteCacheCategory.Thumbnails) {
                    NoteMaterialUseRegistry.withNoActiveNoteUse { root.deleteRecursively() }
                } else {
                    root.deleteRecursively()
                }
                if (deleted == null) {
                    preserved += bytes
                    errors += "笔记正在查看或编辑，图片缓存清理延后"
                } else if (!deleted) {
                    preserved += bytes
                    errors += root.name + "删除失败，已保留"
                } else {
                    removed += bytes
                }
            }
        } finally {
            runCatching { playbackLock?.release() }
            runCatching { playbackChannel?.close() }
        }
        NoteCacheClearResult(removed, preserved, errors.takeIf { it.isNotEmpty() }?.joinToString("；"))
    }

    fun retryCleanup(versionId: String, path: String, sha256: String): Boolean =
        com.pim.app.notes.enqueueNoteMaterialCleanup(
            workManager,
            versionId,
            force = true,
            targetPath = path,
            targetSha256 = sha256,
        )

    private fun receiptStatus(job: NoteUploadJob): NoteStorageReceiptStatus {
        val receiptPhase = job.serverUpload?.phase
        val reason = if (job.phase in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict) &&
            receiptPhase in setOf("Uploaded", "Conflict")
        ) {
            "完整服务器回执已保存，等待清理任务检查；本机材料仍保留"
        } else {
            com.pim.app.notes.cleanupAuthorizationReason(job) + "；本机材料保留"
        }
        return NoteStorageReceiptStatus(
            jobId = job.id,
            versionId = job.versionId,
            phase = job.phase,
            receiptPhase = receiptPhase,
            bytes = job.totalBytes,
            reason = reason,
        )
    }

    private fun observationReason(
        record: NoteMaterialCleanupRecord,
        receipt: String?,
        autoCleanup: Boolean,
        referencedHashes: Set<String>?,
        recordingProtections: List<NoteStorageRecordingProtection>,
    ): String? {
        if (record.status == NoteMaterialCleanupStatus.Completed) return null
        if (record.status == NoteMaterialCleanupStatus.Blocked &&
            receipt !in setOf("Uploaded", "Conflict")
        ) {
            return record.reason
                ?: "服务器回执未确认整版材料，原件保留，只有完整上传回执可以清理"
        }
        NoteMaterialUseRegistry.noteReason(record.noteId)?.let { return it }
        NoteMaterialUseRegistry.reason(record.versionId, record.path)?.let { return it }
        if (record.path.startsWith("recordings/")) {
            val recordingId = record.path.removePrefix("recordings/").substringBefore('/')
            recordingProtections.firstOrNull { it.id == recordingId }?.let { return it.reason }
            recordingProtections.firstOrNull { it.id == "recordings-unavailable" }?.let { return it.reason }
        }
        if (referencedHashes == null) return "引用状态未知，材料保留"
        if (record.sha256 in referencedHashes) return "共享材料仍被其他本机版本引用"
        if (!autoCleanup && record.status == NoteMaterialCleanupStatus.Pending &&
            receipt in setOf("Uploaded", "Conflict")
        ) {
            return "自动清理已关闭，完整回执已保存，本机原件保留"
        }
        return record.reason
    }

    private fun readRecordingProtections(): List<NoteStorageRecordingProtection> {
        val root = File(context.noBackupFilesDir, "recordings")
        val scan = try {
            RecordingFileStore(root).archiveScan(recover = false)
        } catch (error: Exception) {
            return listOf(
                NoteStorageRecordingProtection(
                    id = "recordings-unavailable",
                    title = "录音状态未知",
                    bytes = 0,
                    reason = "无法读取录音状态，原件保留：" + (error.message ?: error::class.java.simpleName),
                ),
            )
        }
        val items = scan.archives.mapNotNull { archive ->
            archive.toStorageProtection(root)
        }.toMutableList()
        if (!scan.complete && items.isEmpty()) {
            items += NoteStorageRecordingProtection(
                id = "recordings-incomplete-scan",
                title = "录音状态尚未确认",
                bytes = 0,
                reason = "录音清单或封口状态尚未完整核对，原件保留",
            )
        }
        return items
    }

    private fun RecordingArchive.toStorageProtection(root: File): NoteStorageRecordingProtection? {
        val recordingSession = this.session
        val reason = when {
            unavailable && damaged -> "录音清单损坏或无法读取，无法确认完整性，原件保留"
            unavailable -> "录音清单暂时无法读取，状态未知，原件保留"
            recordingSession == null -> "录音状态未知，原件保留"
            recordingSession.active -> "录音进行中，文件仍可能写入，原件保留"
            recordingSession.finalSavePending -> "录音最终清单尚未安全提交，原件保留"
            recordingSession.materializable -> return null
            recordingSession.problem != null -> "录音尚未安全封口，原件保留：" + recordingSession.problem.message
            else -> "录音尚未确认完整，原件保留"
        }
        val directory = File(root, id)
        val bytes = runCatching { directory.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
            .getOrDefault(0L)
        return NoteStorageRecordingProtection(
            id = id,
            title = recordingSession?.let { "录音 " + it.id.take(8) } ?: "录音 " + id.take(8),
            bytes = bytes,
            reason = reason,
        )
    }

    private fun cacheState(category: NoteCacheCategory): NoteCacheCategoryState {
        val roots = cacheRoots(category)
        val activePlayback = category == NoteCacheCategory.Player && playbackCacheLockInUse()
        return NoteCacheCategoryState(
            category = category,
            bytes = roots.sumOf { root -> root.walkTopDown().filter { it.isFile }.sumOf { it.length() } },
            fileCount = roots.sumOf { root -> root.walkTopDown().count { it.isFile } },
            lastError = if (activePlayback) {
                "播放器缓存正在使用，清理时会保留"
            } else if (category == NoteCacheCategory.Thumbnails &&
                NoteMaterialUseRegistry.activeNoteUseReason() != null
            ) {
                "笔记正在查看或编辑，图片缓存清理延后"
            } else {
                roots.firstOrNull(::cacheRootInUse)?.name?.let { it + "正在使用，清理时会保留" }
            },
        )
    }

    private fun playbackCacheLockInUse(): Boolean {
        val lockFile = File(context.cacheDir, ACTIVE_PLAYBACK_CACHE_LOCK_NAME)
        if (!existsDefinitely(lockFile)) return false
        val channel = try {
            RandomAccessFile(lockFile, "rw").channel
        } catch (_: Exception) {
            return true
        }
        return try {
            val probe = channel.tryLock() ?: return true
            probe.release()
            false
        } catch (_: Exception) {
            true
        } finally {
            runCatching { channel.close() }
        }
    }

    private fun cacheRootInUse(root: File): Boolean {
        val marker = File(root, ".in-use")
        if (!existsDefinitely(marker)) return false
        if (!marker.isFile) return true
        return try {
            RandomAccessFile(marker, "rw").channel.use { channel ->
                val probe = channel.tryLock()
                if (probe == null) {
                    true
                } else {
                    probe.release()
                    false
                }
            }
        } catch (_: OverlappingFileLockException) {
            true
        } catch (_: Exception) {
            true
        }
    }

    private fun existsDefinitely(file: File): Boolean = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        true
    } catch (_: NoSuchFileException) {
        false
    }

    private fun cacheRoots(category: NoteCacheCategory): List<File> {
        val cache = context.cacheDir
        return cache.listFiles().orEmpty().filter { file ->
            cacheCategoryFor(file.name) == category
        }
    }
}

@HiltViewModel
class NoteStorageViewModel @Inject constructor(
    private val repository: NoteStorageRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow(NoteStorageUiState())
    val state: StateFlow<NoteStorageUiState> = mutableState.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            mutableState.value = runCatching { repository.readState() }
                .getOrElse { mutableState.value.copy(loaded = true, message = "读取存储状态失败：" + (it.message ?: "未知错误")) }
        }
    }

    fun setAutoCleanupEnabled(enabled: Boolean) {
        repository.setAutoCleanupEnabled(enabled)
        mutableState.value = state.value.copy(autoCleanupEnabled = enabled)
        refresh()
    }

    fun clearCache(category: NoteCacheCategory) {
        viewModelScope.launch {
            val result = runCatching { repository.clearCache(category) }
                .getOrElse { NoteCacheClearResult(0, 0, it.message ?: "清理失败") }
            mutableState.value = state.value.copy(
                message = if (result.error == null) category.title + "已清理，释放 " + result.removedBytes + " 字节"
                else category.title + "：" + result.error,
            )
            refresh()
        }
    }

    fun retryCleanup(versionId: String, path: String, sha256: String) {
        if (repository.retryCleanup(versionId, path, sha256)) {
            mutableState.value = state.value.copy(message = "已安排该项材料的安全清理重试")
        } else {
            mutableState.value = state.value.copy(message = "无法安排清理重试，请稍后再试")
        }
    }
}
