package com.pim.app.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.notes.NoteMaterialCleanupRecord
import com.pim.app.notes.NoteMaterialCleanupStatus
import com.pim.app.notes.NoteMaterialCleanupStore
import com.pim.app.notes.NoteMaterialStore
import com.pim.app.notes.NoteUploadPhase
import com.pim.app.notes.NoteUploadStore
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.work.WorkManager
import java.io.File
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
    name == "note-thumbnails" || name == "thumbnails" -> NoteCacheCategory.Thumbnails
    name == "page-recovery" || name == "page_restore" || name == "web-page-recovery" -> NoteCacheCategory.PageRecovery
    else -> null
}

enum class NoteCacheCategory(val title: String, val description: String) {
    Player("播放器缓存", "在线播放生成的临时音频文件"),
    Thumbnails("图片缩略图", "图片和手写预览的可再生缓存"),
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
    val completedBytes: Long = 0,
    val pendingBytes: Long = 0,
    val protectedBytes: Long = 0,
    val cleanupRecords: List<NoteMaterialCleanupRecord> = emptyList(),
    val caches: List<NoteCacheCategoryState> = NoteCacheCategory.entries.map { NoteCacheCategoryState(it) },
    val message: String? = null,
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
        preferences.edit().putBoolean(AUTO_CLEANUP_KEY, enabled).apply()
    }

    suspend fun readState(): NoteStorageUiState = withContext(Dispatchers.IO) {
        val records = cleanup.load().records
        val representedVersions = records.map { it.versionId }.toSet()
        val unregisteredJobs = jobs.jobs().filter {
            it.versionId !in representedVersions &&
                it.phase !in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict)
        }
        val completed = records.filter { it.status == NoteMaterialCleanupStatus.Completed }.sumOf { it.releasedBytes }
        val protected = records.filter { it.status == NoteMaterialCleanupStatus.Blocked }.sumOf { it.sizeBytes } +
            unregisteredJobs.sumOf { it.totalBytes }
        val pending = records.filter { it.status != NoteMaterialCleanupStatus.Completed }.sumOf { it.sizeBytes } +
            unregisteredJobs.sumOf { it.totalBytes }
        val cacheStates = NoteCacheCategory.entries.map { cacheState(it) }
        NoteStorageUiState(
            loaded = true,
            autoCleanupEnabled = autoCleanupEnabled(),
            totalDeviceBytes = sequenceOf(context.noBackupFilesDir, context.cacheDir)
                .flatMap { it.walkTopDown() }.filter { it.isFile }.sumOf { it.length() },
            completedBytes = completed,
            pendingBytes = pending,
            protectedBytes = protected,
            cleanupRecords = records.sortedWith(compareByDescending<NoteMaterialCleanupRecord> { it.lastAttemptAtMillis ?: 0L }.thenBy { it.path }),
            caches = cacheStates,
        )
    }

    suspend fun clearCache(category: NoteCacheCategory): NoteCacheClearResult = withContext(Dispatchers.IO) {
        val roots = cacheRoots(category)
        var removed = 0L
        var preserved = 0L
        val errors = mutableListOf<String>()
        roots.forEach { root ->
            if (!root.exists()) return@forEach
            val marker = File(root, ".in-use")
            if (marker.isFile) {
                preserved += root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                errors += root.name + "正在使用，已保留"
                return@forEach
            }
            val bytes = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (!root.deleteRecursively()) {
                preserved += bytes
                errors += root.name + "删除失败，已保留"
            } else {
                removed += bytes
            }
        }
        NoteCacheClearResult(removed, preserved, errors.takeIf { it.isNotEmpty() }?.joinToString("；"))
    }

    fun retryCleanup(versionId: String): Boolean =
        com.pim.app.notes.enqueueNoteMaterialCleanup(workManager, versionId, force = true)

    private fun cacheState(category: NoteCacheCategory): NoteCacheCategoryState {
        val roots = cacheRoots(category)
        return NoteCacheCategoryState(
            category = category,
            bytes = roots.sumOf { root -> root.walkTopDown().filter { it.isFile }.sumOf { it.length() } },
            fileCount = roots.sumOf { root -> root.walkTopDown().count { it.isFile } },
            lastError = roots.firstOrNull { File(it, ".in-use").isFile }?.name?.let { it + "正在使用，清理时会保留" },
        )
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

    fun retryCleanup(versionId: String) {
        if (repository.retryCleanup(versionId)) {
            mutableState.value = state.value.copy(message = "已安排重试清理")
        } else {
            mutableState.value = state.value.copy(message = "无法安排清理重试，请稍后再试")
        }
    }
}
