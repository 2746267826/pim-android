package com.pim.app.recycle

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.core.contract.RecycleBinItemRef
import com.pim.core.contract.UnifiedRecycleBinRestoreItem
import com.pim.core.contract.UnifiedRecycleBinRestoreResultDto
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import retrofit2.HttpException

data class RecycleBinUiState(
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val items: Map<RecycleBinDomain, List<RecycleBinItemUi>> = emptyRecycleBinItems(),
    val selectedKeys: Set<String> = emptySet(),
    val receipts: List<RecycleBinReceiptUi> = emptyList(),
    val query: String = "",
    val appliedQuery: String = "",
    val page: Int = 0,
    val pageSize: Int = PAGE_SIZE,
    val totalCount: Int = 0,
    val unmappedCount: Int = 0,
    val error: String? = null,
    val accessError: RecycleBinAccessError? = null,
    val busyAction: RecycleBinAction? = null,
    val pendingAction: RecycleBinAction? = null,
) {
    val allItems: List<RecycleBinItemUi>
        get() = RecycleBinDomain.values().flatMap { items[it].orEmpty() }

    val selectedItems: List<RecycleBinItemUi>
        get() = allItems.filter { it.key in selectedKeys }

    val canSearchOrRefresh: Boolean
        get() = busyAction == null && pendingAction == null

    val canInteractWithItems: Boolean
        get() = !loading && !loadingMore && canSearchOrRefresh

    val canLoadMore: Boolean
        get() = page > 0 && page * pageSize < totalCount && canInteractWithItems
}

enum class RecycleBinAccessError {
    Unauthorized,
    Forbidden,
}

private const val PAGE_SIZE = 100

private fun emptyRecycleBinItems(): Map<RecycleBinDomain, List<RecycleBinItemUi>> =
    RecycleBinDomain.values().associateWith { emptyList() }

@HiltViewModel
class RecycleBinViewModel @Inject constructor(
    private val dataSource: RecycleBinDataSource,
) : ViewModel() {
    private val mutableState = MutableStateFlow(RecycleBinUiState())
    val state: StateFlow<RecycleBinUiState> = mutableState.asStateFlow()
    private var loadJob: Job? = null
    private var generation = 0L

    init {
        refresh()
    }

    fun updateQuery(value: String) {
        if (!mutableState.value.canSearchOrRefresh) return
        mutableState.value = mutableState.value.copy(query = value.take(120))
    }

    fun submitSearch() {
        if (!mutableState.value.canSearchOrRefresh) return
        val query = mutableState.value.query.trim()
        mutableState.value = mutableState.value.copy(appliedQuery = query)
        refresh()
    }

    fun refresh() {
        if (!mutableState.value.canSearchOrRefresh) return
        val gen = ++generation
        loadJob?.cancel()
        mutableState.value = mutableState.value.copy(
            loading = true,
            loadingMore = false,
            error = null,
            accessError = null,
            selectedKeys = emptySet(),
        )
        loadJob = viewModelScope.launch {
            loadPage(gen, append = false)
        }
    }

    fun loadMore() {
        val current = mutableState.value
        if (!current.canLoadMore) return
        val gen = generation
        mutableState.value = current.copy(loadingMore = true, error = null)
        loadJob = viewModelScope.launch {
            loadPage(gen, append = true)
        }
    }

    fun toggleSelection(item: RecycleBinItemUi) {
        if (!mutableState.value.canInteractWithItems) return
        val selected = mutableState.value.selectedKeys
        mutableState.value = mutableState.value.copy(
            selectedKeys = if (item.key in selected) selected - item.key else selected + item.key,
        )
    }

    fun clearSelection() {
        if (!mutableState.value.canInteractWithItems) return
        mutableState.value = mutableState.value.copy(selectedKeys = emptySet())
    }

    fun requestAction(action: RecycleBinAction) {
        val current = mutableState.value
        if (!current.canInteractWithItems) return
        if (current.selectedItems.isNotEmpty()) {
            mutableState.value = current.copy(pendingAction = action)
        }
    }

    fun dismissAction() {
        mutableState.value = mutableState.value.copy(pendingAction = null)
    }

    fun confirmAction() {
        val action = mutableState.value.pendingAction ?: return
        val selected = mutableState.value.selectedItems
        if (selected.isEmpty()) {
            dismissAction()
            return
        }
        mutableState.value = mutableState.value.copy(
            pendingAction = null,
            busyAction = action,
            error = null,
            accessError = null,
        )
        viewModelScope.launch {
            try {
                val result = when (action) {
                    RecycleBinAction.Restore -> restore(selected)
                    RecycleBinAction.Purge -> purge(selected)
                }
                applyActionResult(selected, action, result)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                mutableState.value = mutableState.value.copy(
                    busyAction = null,
                    error = errorMessage(error),
                    accessError = accessError(error),
                )
            }
        }
    }

    fun clearReceipts() {
        mutableState.value = mutableState.value.copy(receipts = emptyList())
    }

    private suspend fun loadPage(gen: Long, append: Boolean) {
        try {
            val current = mutableState.value
            val page = if (append) current.page + 1 else 1
            val response = dataSource.list(
                search = current.appliedQuery.takeIf { it.isNotBlank() },
                page = page,
                pageSize = PAGE_SIZE,
            )
            if (gen != generation) return
            val payload = response.data ?: error(response.message.ifBlank { "回收站没有返回数据" })
            val mapped = payload.items.mapNotNull { item ->
                RecycleBinDomain.fromWire(item.domain)?.let { domain -> RecycleBinItemUi(domain, item) }
            }
            val next = if (append) mergeItems(current.items, mapped) else groupItems(mapped)
            mutableState.value = mutableState.value.copy(
                loading = false,
                loadingMore = false,
                items = next,
                page = payload.page,
                pageSize = payload.pageSize,
                totalCount = payload.totalCount,
                unmappedCount = if (append) current.unmappedCount else payload.items.size - mapped.size,
                error = null,
                accessError = null,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (gen != generation) return
            mutableState.value = mutableState.value.copy(
                loading = false,
                loadingMore = false,
                error = errorMessage(error),
                accessError = accessError(error),
            )
        }
    }

    private suspend fun restore(items: List<RecycleBinItemUi>): List<RecycleBinReceiptUi> {
        val response = dataSource.restore(
            com.pim.core.contract.UnifiedRecycleBinRestoreRequest(
                items = items.map { item ->
                    UnifiedRecycleBinRestoreItem(
                        domain = item.domain.wireName,
                        expectedDeletedAt = item.item.expectedDeletedAt,
                        expectedRevision = item.item.revision,
                        id = item.item.id,
                        requestId = UUID.randomUUID().toString(),
                        type = item.item.type,
                    )
                },
            ),
        )
        val results = response.data?.results.orEmpty()
        return items.map { item ->
            val result = results.firstOrNull { sameItem(it.domain, it.id, it.type, item) }
            result?.toReceipt(item, RecycleBinAction.Restore)
                ?: missingReceipt(item, RecycleBinAction.Restore, response.message)
        }
    }

    private suspend fun purge(items: List<RecycleBinItemUi>): List<RecycleBinReceiptUi> {
        val blocked = items.filterNot { it.canPurge }
        val eligible = items.filter { it.canPurge }
        val receipts = blocked.map {
            RecycleBinReceiptUi(
                key = it.key,
                title = it.item.title,
                domain = it.domain.title,
                action = RecycleBinAction.Purge.title,
                status = "blocked",
                message = "缺少服务器删除时间，未提交永久清理",
                source = it.item.source,
            )
        }
        if (eligible.isEmpty()) return receipts
        val response = dataSource.purge(
            com.pim.core.contract.RecycleBinPurgeRequest(
                items = eligible.map { item ->
                    RecycleBinItemRef(
                        domain = item.domain.wireName,
                        expectedDeletedAt = item.item.expectedDeletedAt.orEmpty(),
                        id = item.item.id,
                    )
                },
                operationId = UUID.randomUUID().toString(),
            ),
        )
        val results = response.data?.items.orEmpty()
        return receipts + eligible.map { item ->
            val result = results.firstOrNull {
                it.id == item.item.id && RecycleBinDomain.fromWire(it.domain) == item.domain
            }
            result?.let {
                RecycleBinReceiptUi(
                    key = item.key,
                    title = it.title,
                    domain = item.domain.title,
                    action = it.action.ifBlank { RecycleBinAction.Purge.title },
                    status = it.status,
                    message = it.message ?: response.message,
                    source = it.source ?: item.item.source,
                )
            } ?: missingReceipt(item, RecycleBinAction.Purge, response.message)
        }
    }

    private fun applyActionResult(
        selected: List<RecycleBinItemUi>,
        action: RecycleBinAction,
        receipts: List<RecycleBinReceiptUi>,
    ) {
        val successful = receipts.filter { isSuccessful(action, it.status) }.map { it.key }.toSet()
        val current = mutableState.value
        val remaining = current.items.mapValues { (_, values) ->
            values.filterNot { it.key in successful }
        }
        mutableState.value = current.copy(
            busyAction = null,
            items = remaining,
            selectedKeys = current.selectedKeys - successful,
            receipts = receipts,
            error = if (successful.size == selected.size) null else "部分项目${action.title}未完成，请查看逐项回执并重试",
        )
    }

    private fun sameItem(domain: String, id: String, type: String, item: RecycleBinItemUi): Boolean =
        RecycleBinDomain.fromWire(domain) == item.domain && id == item.item.id && type == item.item.type

    private fun missingReceipt(
        item: RecycleBinItemUi,
        action: RecycleBinAction,
        responseMessage: String,
    ) = RecycleBinReceiptUi(
        key = item.key,
        title = item.item.title,
        domain = item.domain.title,
        action = action.title,
        status = "missing_receipt",
        message = responseMessage.takeIf { it.isNotBlank() }
            ?.let { "服务器没有返回该项目的领域回执：$it" }
            ?: "服务器没有返回该项目的领域回执",
        source = item.item.source,
    )

    private fun errorMessage(error: Throwable): String = when (error) {
        is HttpException -> when (error.code()) {
            401 -> "登录状态已失效，请先登录后重试"
            403 -> "当前账号没有访问统一回收站的权限"
            409 -> "回收站内容已变化，请刷新后重试"
            else -> "回收站请求失败（HTTP ${error.code()}）"
        }
        is IOException -> "无法连接服务器，请检查网络后重试"
        else -> error.message ?: "回收站请求失败，请重试"
    }

    private fun accessError(error: Throwable): RecycleBinAccessError? = when {
        error is HttpException && error.code() == 401 -> RecycleBinAccessError.Unauthorized
        error is HttpException && error.code() == 403 -> RecycleBinAccessError.Forbidden
        else -> null
    }

    companion object {
        private fun groupItems(items: List<RecycleBinItemUi>): Map<RecycleBinDomain, List<RecycleBinItemUi>> =
            emptyRecycleBinItems().mapValues { (domain, _) -> items.filter { it.domain == domain } }

        private fun mergeItems(
            current: Map<RecycleBinDomain, List<RecycleBinItemUi>>,
            added: List<RecycleBinItemUi>,
        ): Map<RecycleBinDomain, List<RecycleBinItemUi>> {
            val additions = groupItems(added)
            return RecycleBinDomain.values().associateWith { domain ->
                (current[domain].orEmpty() + additions[domain].orEmpty()).distinctBy { it.key }
            }
        }

        private fun isSuccessful(action: RecycleBinAction, status: String): Boolean {
            val normalized = status.trim().lowercase().replace('-', '_').replace(' ', '_')
            return when (action) {
                RecycleBinAction.Restore -> normalized in setOf("success", "succeeded", "restored", "completed", "ok")
                RecycleBinAction.Purge -> normalized in setOf("success", "succeeded", "purged", "deleted", "completed", "ok")
            }
        }

        private fun UnifiedRecycleBinRestoreResultDto.toReceipt(
            item: RecycleBinItemUi,
            action: RecycleBinAction,
        ) = RecycleBinReceiptUi(
            key = item.key,
            title = item.item.title,
            domain = item.domain.title,
            action = action.title,
            status = status,
            message = message,
            source = item.item.source,
            restoreScope = restoreScope,
        )
    }
}
