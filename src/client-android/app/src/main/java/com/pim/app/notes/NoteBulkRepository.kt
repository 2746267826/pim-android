package com.pim.app.notes

import android.content.Context

import com.pim.core.auth.TokenManager
import com.pim.core.contract.NativeNoteBulkExecuteRequest
import com.pim.core.contract.NativeNoteBulkItem
import com.pim.core.contract.NativeNoteBulkPreviewDto
import com.pim.core.contract.NativeNoteBulkPreviewRequest
import com.pim.core.contract.NativeNoteBulkPreviewStatus
import com.pim.core.contract.NativeNoteBulkReceiptDto
import com.pim.core.contract.NativeNoteBulkReceiptStatus
import com.pim.core.contract.NativeNoteBulkResultStatus
import com.pim.core.contract.NativeNoteBulkScopeRequest
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore

import dagger.hilt.android.qualifiers.ApplicationContext

import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

import javax.inject.Inject
import javax.inject.Singleton

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

import retrofit2.HttpException

data class NoteBulkState(
    val selection: List<NativeNoteBulkItem> = emptyList(),
    val selectionMode: Boolean = false,
    val preview: NativeNoteBulkPreviewDto? = null,
    val action: String? = null,
    val targetFolderId: String? = null,
    val operationId: String? = null,
    val attemptId: String? = null,
    val receipt: NativeNoteBulkReceiptDto? = null,
    val loading: Boolean = false,
    val failure: String? = null,
)

internal fun hasUnresolvedBulkAttempt(state: NoteBulkState): Boolean =
    state.attemptId != null && state.receipt?.attemptId != state.attemptId

internal fun mergeBulkSelection(
    current: List<NativeNoteBulkItem>,
    additions: List<NativeNoteBulkItem>,
): List<NativeNoteBulkItem> = (current + additions).distinctBy { it.kind to it.id }

internal fun remainingBulkSelection(
    selection: List<NativeNoteBulkItem>,
    receipt: NativeNoteBulkReceiptDto,
    preview: NativeNoteBulkPreviewDto? = null,
): List<NativeNoteBulkItem> {
    if (receipt.status != NativeNoteBulkReceiptStatus.COMPLETED) return selection
    val completedRoots = receipt.items.asSequence()
        .filter { it.status == NativeNoteBulkResultStatus.SUCCEEDED || it.status == NativeNoteBulkResultStatus.UNCHANGED }
        .map { it.kind to it.id }
        .toSet()
    val completedMembers = preview?.items.orEmpty()
        .filter { (it.kind to it.id) in completedRoots }
        .flatMap { item -> item.members.map { it.kind to it.id } }
        .toSet()
    return selection.filterNot { (it.kind to it.id) in completedRoots || (it.kind to it.id) in completedMembers }
}

internal fun explicitlyFailedBulkSelection(
    selection: List<NativeNoteBulkItem>,
    receipt: NativeNoteBulkReceiptDto,
): List<NativeNoteBulkItem> {
    if (receipt.status != NativeNoteBulkReceiptStatus.COMPLETED) return emptyList()
    val failedRoots = receipt.items.asSequence()
        .filter { it.status == NativeNoteBulkResultStatus.FAILED }
        .map { it.kind to it.id }
        .toSet()
    return selection.filter { (it.kind to it.id) in failedRoots }
}

internal fun normalizedBulkSelection(preview: NativeNoteBulkPreviewDto): List<NativeNoteBulkItem> =
    preview.items.map { item -> NativeNoteBulkItem(kind = item.kind, id = item.id, newName = item.newName) }
        .distinctBy { it.kind to it.id }

internal fun searchBulkScopeRequest(search: NoteSearchUiState): NativeNoteBulkScopeRequest? {
    if (!search.hasSearched || search.query.isBlank() || search.cacheOnly || search.offline ||
        search.loading || search.loadingMore || search.error != null) return null
    return NativeNoteBulkScopeRequest(
        scope = "search",
        q = search.query,
        match = search.match.wireValue,
        noteFields = null,
    )
}

@Serializable
private data class SavedNoteBulkState(
    val selection: List<NativeNoteBulkItem> = emptyList(),
    val selectionMode: Boolean = false,
    val preview: NativeNoteBulkPreviewDto? = null,
    val action: String? = null,
    val targetFolderId: String? = null,
    val operationId: String? = null,
    val attemptId: String? = null,
    val receipt: NativeNoteBulkReceiptDto? = null,
)

private data class NoteBulkTarget(val binding: BoundUploadSession, val generation: Long)

@Singleton
class NoteBulkRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val clients: ApiClientProvider,
    private val sessions: TokenManager,
    private val settings: ServerSettingsStore,
) {
    private val preferences = context.getSharedPreferences("native_note_bulk_state", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(NoteBulkState())
    private var loadedBinding: BoundUploadSession? = null
    val state = mutableState.asStateFlow()

    suspend fun loadForCurrentAccount(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = target() ?: run {
                loadedBinding = null
                mutableState.value = NoteBulkState()
                return@withLock false
            }
            ensureLoaded(expected)
            true
        }
    }

    suspend fun toggle(kind: String, id: String) = withContext(Dispatchers.IO) {
        require(kind == "note" || kind == "folder")
        requireUuid(id)
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            val current = state.value
            requireNoPendingAttempt(current)
            val exists = current.selection.any { it.kind == kind && it.id == id }
            val next = if (exists) current.selection.filterNot { it.kind == kind && it.id == id }
            else current.selection + NativeNoteBulkItem(kind = kind, id = id)
            save(expected, current.withSelectionChanged(next, selectionMode = true))
        }
    }

    suspend fun enterSelectionMode() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            save(expected, state.value.copy(selectionMode = true, failure = null))
        }
    }

    suspend fun exitSelectionMode() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            val current = state.value
            requireNoPendingAttempt(current)
            save(expected, current.withSelectionChanged(emptyList(), selectionMode = false))
        }
    }

    suspend fun addScope(request: NativeNoteBulkScopeRequest) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            requireNoPendingAttempt(state.value)
            mutableState.value = state.value.copy(loading = true, failure = null)
            try {
                val response = clients.noteUploadApiService(expected.binding).getNativeNoteBulkScope(request)
                requireResponse(response.code, response.message)
                val scope = response.data ?: throw IOException("批量范围响应缺少内容")
                val additions = scope.folderIds.map { NativeNoteBulkItem(kind = "folder", id = it) } +
                    scope.noteIds.map { NativeNoteBulkItem(kind = "note", id = it) }
                additions.forEach { requireUuid(it.id) }
                val unique = mergeBulkSelection(state.value.selection, additions)
                save(expected, state.value.withSelectionChanged(unique, selectionMode = true).copy(loading = false))
            } catch (error: CancellationException) {
                mutableState.value = state.value.copy(loading = false)
                throw error
            } catch (error: Exception) {
                mutableState.value = state.value.copy(loading = false, failure = errorText(error))
                throw error
            }
        }
    }

    suspend fun clearSelection() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            val current = state.value
            requireNoPendingAttempt(current)
            save(expected, current.withSelectionChanged(emptyList(), selectionMode = false))
        }
    }

    suspend fun removeSelection(kind: String, id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            val current = state.value
            requireNoPendingAttempt(current)
            save(expected, current.withSelectionChanged(
                current.selection.filterNot { it.kind == kind && it.id == id },
                selectionMode = true,
            ))
        }
    }

    suspend fun renameSelectedFolder(folderId: String, name: String) = withContext(Dispatchers.IO) {
        requireUuid(folderId)
        val normalizedName = name.trim()
        require(normalizedName.isNotEmpty()) { "请输入移入后的文件夹名称" }
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            val current = state.value
            requireNoPendingAttempt(current)
            require(current.action == "move") { "只有批量移动可以调整文件夹名称" }
            require(current.selection.any { it.kind == "folder" && it.id == folderId }) {
                "该文件夹不在当前批量清单中"
            }
            val changed = current.selection.map { item ->
                if (item.kind == "folder" && item.id == folderId) item.copy(newName = normalizedName) else item
            }
            save(expected, current.copy(
                selection = changed,
                preview = null,
                attemptId = null,
                receipt = null,
                loading = false,
                failure = null,
            ))
            previewUnlocked(expected, "move", current.targetFolderId)
        }
    }

    suspend fun preview(action: String, targetFolderId: String? = null) = withContext(Dispatchers.IO) {
        require(action == "selection" || action == "move" || action == "recycle")
        if (targetFolderId != null) requireUuid(targetFolderId)
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            previewUnlocked(expected, action, targetFolderId)
        }
    }

    private suspend fun previewUnlocked(expected: NoteBulkTarget, action: String, targetFolderId: String?) {
        val current = state.value
        requireNoPendingAttempt(current)
        val selection = current.selection
        require(selection.isNotEmpty()) { "请先选择笔记或文件夹" }
        if (action == "move") require(selection.none { it.kind == "folder" && it.id == targetFolderId })
        val normalizedTarget = targetFolderId.takeIf { action == "move" }
        val operationId = when {
            action == "selection" -> null
            current.action == action && current.targetFolderId == normalizedTarget ->
                current.operationId ?: UUID.randomUUID().toString()
            else -> UUID.randomUUID().toString()
        }
        mutableState.value = current.copy(
            preview = null,
            action = action,
            targetFolderId = normalizedTarget,
            operationId = operationId,
            attemptId = null,
            receipt = null,
            loading = true,
            failure = null,
        )
        try {
            val response = clients.noteUploadApiService(expected.binding).previewNativeNoteBulk(
                NativeNoteBulkPreviewRequest(
                    action = action,
                    items = selection,
                    targetFolderId = normalizedTarget,
                ),
            )
            requireResponse(response.code, response.message)
            val preview = response.data ?: throw IOException("批量预览缺少内容")
            checkCurrent(expected)
            save(expected, state.value.copy(
                selection = normalizedBulkSelection(preview),
                preview = preview,
                operationId = operationId,
                loading = false,
                failure = preview.message,
            ))
        } catch (error: CancellationException) {
            mutableState.value = state.value.copy(loading = false)
            throw error
        } catch (error: Exception) {
            mutableState.value = state.value.copy(loading = false, failure = errorText(error))
            throw error
        }
    }

    suspend fun executePreview() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            val current = state.value
            val preview = current.preview ?: throw IOException("请先读取批量操作预览")
            val action = current.action ?: throw IOException("批量操作类型丢失，请重新预览")
            require(action == "move" || action == "recycle") { "当前预览只用于查看选择" }
            require(current.receipt == null) { "该回执已结束，请重新读取预览后提交" }
            require(preview.items.none { it.status == NativeNoteBulkPreviewStatus.RECORDING }) {
                "包含正在录音的笔记，批量操作不能提交"
            }
            require(preview.canSubmit) { preview.message ?: "当前选择无法提交" }
            requireNoPendingAttempt(current)
            val operationId = current.operationId ?: UUID.randomUUID().toString()
            val attemptId = UUID.randomUUID().toString()
            val items = preview.items.map { NativeNoteBulkItem(kind = it.kind, id = it.id, newName = it.newName) }
            save(expected, current.copy(
                operationId = operationId,
                attemptId = attemptId,
                receipt = null,
                loading = true,
                failure = null,
            ))
            try {
                val response = clients.noteUploadApiService(expected.binding).executeNativeNoteBulk(
                    NativeNoteBulkExecuteRequest(
                        operationId = operationId,
                        attemptId = attemptId,
                        previewToken = preview.previewToken,
                        action = action,
                        items = items,
                        targetFolderId = current.targetFolderId,
                    ),
                )
                requireResponse(response.code, response.message)
                applyReceipt(expected, response.data ?: throw IOException("批量操作响应缺少回执"))
            } catch (error: CancellationException) {
                mutableState.value = state.value.copy(loading = false)
                throw error
            } catch (error: Exception) {
                mutableState.value = state.value.copy(loading = false, failure = errorText(error))
                resolveAttempt(expected)
            }
        }
    }

    suspend fun reconcilePendingAttempt() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = target() ?: return@withLock
            ensureLoaded(expected)
            val current = state.value
            if (current.operationId == null || current.attemptId == null ||
                (current.receipt?.attemptId == current.attemptId && current.receipt?.status != NativeNoteBulkReceiptStatus.PROCESSING)) {
                return@withLock
            }
            resolveAttempt(expected)
        }
    }

    suspend fun refreshReceipt() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            if (state.value.operationId == null || state.value.attemptId == null) return@withLock
            resolveAttempt(expected)
        }
    }

    suspend fun retryFailedItems() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            ensureLoaded(expected)
            val current = state.value
            val receipt = current.receipt ?: throw IllegalArgumentException("只有已完成回执中的明确失败项目可以重试")
            require(receipt.status == NativeNoteBulkReceiptStatus.COMPLETED) {
                "只有已完成回执中的明确失败项目可以重试"
            }
            val remaining = explicitlyFailedBulkSelection(current.selection, receipt)
            require(remaining.isNotEmpty()) { "没有明确失败的项目需要重试" }
            save(expected, current.copy(selection = remaining, preview = null, receipt = null, attemptId = null, failure = null))
            val action = current.action ?: throw IOException("批量操作类型丢失")
            previewUnlocked(expected, action, current.targetFolderId)
        }
    }

    private suspend fun resolveAttempt(expected: NoteBulkTarget) {
        val current = state.value
        val operationId = current.operationId ?: return
        val attemptId = current.attemptId ?: return
        mutableState.value = current.copy(loading = true)
        try {
            val api = clients.noteUploadApiService(expected.binding)
            val known = try {
                val response = api.getNativeNoteBulkReceipt(operationId, attemptId)
                requireResponse(response.code, response.message)
                response.data ?: throw IOException("批量回执查询缺少内容")
            } catch (error: HttpException) {
                if (error.code() == 404) null else throw error
            }
            val receipt = known ?: run {
                val response = api.closeNativeNoteBulkAttempt(operationId, attemptId)
                requireResponse(response.code, response.message)
                response.data ?: throw IOException("批量尝试关闭响应缺少回执")
            }
            applyReceipt(expected, receipt)
        } catch (error: CancellationException) {
            mutableState.value = state.value.copy(loading = false)
            throw error
        } catch (error: Exception) {
            mutableState.value = state.value.copy(loading = false, failure = "操作结果仍待核实：" + errorText(error))
        }
    }

    private fun applyReceipt(expected: NoteBulkTarget, receipt: NativeNoteBulkReceiptDto) {
        checkCurrent(expected)
        val current = state.value
        require(receipt.operationId == current.operationId && receipt.attemptId == current.attemptId) {
            "批量回执身份与当前操作不一致"
        }
        save(expected, current.copy(
            selection = remainingBulkSelection(current.selection, receipt, current.preview),
            receipt = receipt,
            loading = false,
            failure = when (receipt.status) {
                NativeNoteBulkReceiptStatus.STALE -> "所选范围或路径已变化，请重新核对并预览"
                NativeNoteBulkReceiptStatus.PROCESSING -> "批量操作仍在处理中，结果已保留"
                NativeNoteBulkReceiptStatus.CLOSED -> "原尝试已确认未执行，可以重新提交"
                NativeNoteBulkReceiptStatus.COMPLETED -> receipt.items.firstOrNull { it.status == NativeNoteBulkResultStatus.FAILED }?.message
            },
        ))
    }

    private fun ensureLoaded(expected: NoteBulkTarget) {
        if (loadedBinding == expected.binding) return
        loadedBinding = expected.binding
        val saved = preferences.getString(storageKey(expected.binding), null)
            ?.let { runCatching { json.decodeFromString<SavedNoteBulkState>(it) }.getOrNull() }
        mutableState.value = saved?.toUiState() ?: NoteBulkState()
    }

    private fun save(expected: NoteBulkTarget, state: NoteBulkState) {
        checkCurrent(expected)
        val saved = SavedNoteBulkState(
            selection = state.selection,
            selectionMode = state.selectionMode,
            preview = state.preview,
            action = state.action,
            targetFolderId = state.targetFolderId,
            operationId = state.operationId,
            attemptId = state.attemptId,
            receipt = state.receipt,
        )
        if (!preferences.edit().putString(storageKey(expected.binding), json.encodeToString(saved)).commit()) {
            throw IOException("无法保存批量操作状态")
        }
        mutableState.value = state
    }

    private fun SavedNoteBulkState.toUiState() = NoteBulkState(
        selection = selection,
        selectionMode = selectionMode,
        preview = preview.takeIf { attemptId != null || receipt != null },
        action = action,
        targetFolderId = targetFolderId,
        operationId = operationId,
        attemptId = attemptId,
        receipt = receipt,
        failure = if (attemptId != null && receipt?.attemptId != attemptId) "上次批量操作尚未核实，正在查询原回执" else null,
    )

    private fun target(): NoteBulkTarget? = runCatching {
        val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
        var result: NoteBulkTarget? = null
        settings.commitSessionIfCurrentServer(origin) {
            val before = sessions.sessionIdentityGeneration()
            val session = sessions.snapshot()
            val after = sessions.sessionIdentityGeneration()
            val ownerId = session.ownerId
            if (before != after || session.tokens == null || session.serverIdentity != origin || ownerId == null) false
            else {
                result = NoteBulkTarget(BoundUploadSession(origin, ownerId), after)
                true
            }
        }
        result
    }.getOrNull()

    private fun requireTarget() = target() ?: throw IOException("请登录后使用批量操作")

    private fun checkCurrent(expected: NoteBulkTarget) {
        if (target() != expected) throw IOException("账号或服务器已切换，批量操作结果未应用")
    }

    private fun storageKey(binding: BoundUploadSession): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest((binding.serverIdentity + "\u0000" + binding.ownerId).toByteArray(Charsets.UTF_8))
        return "account_" + bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun NoteBulkState.withSelectionChanged(
        selection: List<NativeNoteBulkItem>,
        selectionMode: Boolean,
    ) = copy(
        selection = selection,
        selectionMode = selectionMode,
        preview = null,
        action = null,
        targetFolderId = null,
        operationId = null,
        attemptId = null,
        receipt = null,
        loading = false,
        failure = null,
    )

    private fun requireNoPendingAttempt(current: NoteBulkState) {
        val unresolved = hasUnresolvedBulkAttempt(current)
        val processing = current.receipt?.status == NativeNoteBulkReceiptStatus.PROCESSING
        require(!unresolved && !processing) { "批量操作仍待核实，请先查询原尝试" }
    }

    private fun requireUuid(value: String) {
        require(runCatching { UUID.fromString(value) }.isSuccess) { "批量项目身份无效" }
    }

    private fun requireResponse(code: Int, message: String) {
        if (code != 0) throw IOException(message.ifBlank { "服务器拒绝了批量操作" })
    }

    private fun errorText(error: Throwable) = error.message?.takeIf(String::isNotBlank) ?: "批量操作失败，请重试"
}
