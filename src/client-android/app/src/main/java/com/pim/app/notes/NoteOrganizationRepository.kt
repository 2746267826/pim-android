package com.pim.app.notes

import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.core.auth.TokenManager
import com.pim.core.contract.MoveNativeNoteToFolderRequest
import com.pim.core.contract.NativeNoteDirectoryItemDto
import com.pim.core.contract.NativeNoteFolderDto
import com.pim.core.contract.NativeNoteFolderPathSegmentDto
import com.pim.core.contract.NativeNoteTagDto
import com.pim.core.contract.SetNativeNoteMarkersRequest
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.ApiService
import com.pim.core.network.BoundUploadSession
import com.pim.core.network.UploadSessionChangedException
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException

data class NoteOrganizationTarget(val binding: BoundUploadSession, val generation: Long)

enum class NoteOrganizationSort(val wireValue: String, val label: String) {
    RecentEdited("recent_edited", "最近编辑"),
    RecentCreated("recent_created", "最近创建"),
}

sealed interface NoteOrganizationScope {
    val key: String
    val sortKey: String

    data class Directory(val folderId: String?, val includeDescendants: Boolean) : NoteOrganizationScope {
        private val folderKey = folderId ?: "root"
        override val key = "directory:" + folderKey + ":" + includeDescendants
        override val sortKey = "directory:" + folderKey
    }

    data class Tag(val tagId: String, val name: String) : NoteOrganizationScope {
        override val key = "tag:" + tagId
        override val sortKey = key
    }

    data object Favorites : NoteOrganizationScope {
        override val key = "favorites"
        override val sortKey = key
    }
}

data class NoteOrganizationPage(
    val items: List<NativeNoteDirectoryItemDto>,
    val folders: List<NativeNoteFolderDto>,
    val path: List<NativeNoteFolderPathSegmentDto>,
    val total: Int,
    val offset: Int,
    val nextCursor: String?,
)

data class NoteOrganizationFailure(
    val message: String,
    val diagnosticId: String,
    val httpStatus: Int? = null,
    val conflict: Boolean = false,
)

data class NoteOrganizationState(
    val target: NoteOrganizationTarget? = null,
    val scope: NoteOrganizationScope = NoteOrganizationScope.Directory(null, true),
    val returnScope: NoteOrganizationScope? = null,
    val tagReturnScope: NoteOrganizationScope? = null,
    val folders: List<NativeNoteFolderDto> = emptyList(),
    val tags: List<NativeNoteTagDto> = emptyList(),
    val catalogLoaded: Boolean = false,
    val pages: Map<String, NoteOrganizationPage> = emptyMap(),
    val sortByScope: Map<String, NoteOrganizationSort> = emptyMap(),
    val includeDescendantsByFolder: Map<String, Boolean> = emptyMap(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val pendingNoteIds: Set<String> = emptySet(),
    val failure: NoteOrganizationFailure? = null,
    val message: String? = null,
) {
    val page: NoteOrganizationPage? get() = pages[scope.key]
    val sort: NoteOrganizationSort get() = sortByScope[scope.sortKey] ?: NoteOrganizationSort.RecentEdited
}

class NoteOrganizationSessionChangedException :
    Exception("账号或服务器已切换，已停止旧的笔记整理请求")

@Singleton
class NoteOrganizationRepository @Inject constructor(
    private val clients: ApiClientProvider,
    private val sessions: TokenManager,
    private val settings: ServerSettingsStore,
    private val logs: StructuredLogRepository,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(NoteOrganizationState())
    val state = mutableState.asStateFlow()
    val sessionIdentityChanges = sessions.sessionIdentityChanges

    fun target(): NoteOrganizationTarget? = runCatching {
        val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
        var result: NoteOrganizationTarget? = null
        settings.commitSessionIfCurrentServer(origin) {
            val before = sessions.sessionIdentityGeneration()
            val session = sessions.snapshot()
            val after = sessions.sessionIdentityGeneration()
            val ownerId = session.ownerId
            if (before != after || session.tokens == null || session.serverIdentity != origin || ownerId == null) false
            else {
                result = NoteOrganizationTarget(BoundUploadSession(origin, ownerId), after)
                true
            }
        }
        result
    }.getOrNull()

    suspend fun refresh(force: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = target()
            if (expected == null) {
                mutableState.value = NoteOrganizationState(failure = failure("请先登录后查看服务器目录、标签和收藏。", "load"))
                return@withLock
            }
            resetForTarget(expected)
            val reloadCatalog = force || !state.value.catalogLoaded
            val reloadPage = force || state.value.page == null
            mutableState.update {
                it.copy(
                    loading = reloadCatalog || reloadPage,
                    loadingMore = false,
                    failure = null,
                    message = if (force) null else it.message,
                )
            }
            if (reloadCatalog) {
                try {
                    loadCatalog(expected)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    publishFailure(expected, error, "load-catalog")
                    return@withLock
                }
            }
            if (reloadPage) loadPage(expected, state.value.scope)
        }
    }

    suspend fun openDirectory(folderId: String?, includeDescendants: Boolean? = null) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget() ?: return@withLock
            if (folderId != null && state.value.folders.none { it.folderId == folderId }) {
                publishFailure(expected, IOException("这个文件夹已不在当前账号的目录中，请刷新后重试。"), "directory")
                return@withLock
            }
            val folderKey = folderId ?: ROOT_FOLDER_KEY
            val include = includeDescendants ?: state.value.includeDescendantsByFolder[folderKey] ?: true
            val scope = NoteOrganizationScope.Directory(folderId, include)
            mutableState.update {
                it.copy(
                    scope = scope,
                    includeDescendantsByFolder = it.includeDescendantsByFolder + (folderKey to include),
                    failure = null,
                    message = null,
                )
            }
            loadPage(expected, scope)
        }
    }

    suspend fun openTag(tagId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget() ?: return@withLock
            val tag = state.value.tags.firstOrNull { it.tagId == tagId }
            if (tag == null) {
                publishFailure(expected, IOException("这个标签已不存在，请刷新标签列表。"), "tag")
                return@withLock
            }
            val tagReturnScope = when (val currentScope = state.value.scope) {
                is NoteOrganizationScope.Directory -> currentScope
                is NoteOrganizationScope.Tag -> state.value.tagReturnScope
                NoteOrganizationScope.Favorites -> state.value.returnScope?.let {
                    if (it is NoteOrganizationScope.Tag) state.value.tagReturnScope else it
                }
            } ?: NoteOrganizationScope.Directory(null, true)
            val scope = NoteOrganizationScope.Tag(tag.tagId, tag.name)
            mutableState.update {
                it.copy(scope = scope, tagReturnScope = tagReturnScope, returnScope = null, failure = null, message = null)
            }
            loadPage(expected, scope)
        }
    }

    suspend fun returnFromTag() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget() ?: return@withLock
            val current = state.value
            if (current.scope !is NoteOrganizationScope.Tag) return@withLock
            val destination = current.tagReturnScope ?: NoteOrganizationScope.Directory(null, true)
            mutableState.update {
                it.copy(scope = destination, tagReturnScope = null, failure = null, message = null)
            }
            loadPage(expected, destination)
        }
    }

    suspend fun toggleFavorites() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget() ?: return@withLock
            val current = state.value
            if (current.scope is NoteOrganizationScope.Favorites) {
                val destination = current.returnScope ?: NoteOrganizationScope.Directory(null, true)
                mutableState.update { it.copy(scope = destination, returnScope = null, failure = null, message = null) }
                loadPage(expected, destination)
            } else {
                mutableState.update {
                    it.copy(scope = NoteOrganizationScope.Favorites, returnScope = current.scope, failure = null, message = null)
                }
                loadPage(expected, state.value.scope)
            }
        }
    }

    suspend fun setIncludeDescendants(include: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget() ?: return@withLock
            val current = state.value.scope as? NoteOrganizationScope.Directory ?: return@withLock
            val folderKey = current.folderId ?: ROOT_FOLDER_KEY
            val next = current.copy(includeDescendants = include)
            mutableState.update {
                it.copy(
                    scope = next,
                    includeDescendantsByFolder = it.includeDescendantsByFolder + (folderKey to include),
                    failure = null,
                    message = null,
                )
            }
            loadPage(expected, next)
        }
    }

    suspend fun setSort(sort: NoteOrganizationSort) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget() ?: return@withLock
            val scope = state.value.scope
            mutableState.update {
                it.copy(sortByScope = it.sortByScope + (scope.sortKey to sort), failure = null, message = null)
            }
            loadPage(expected, scope)
        }
    }

    suspend fun loadMore() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget() ?: return@withLock
            val current = state.value
            val page = current.page ?: return@withLock
            val cursor = page.nextCursor ?: return@withLock
            mutableState.update { it.copy(loadingMore = true, failure = null) }
            try {
                val next = requestPage(expected, current.scope, 0, cursor)
                checkCurrent(expected)
                val combined = page.copy(
                    items = (page.items + next.items).distinctBy { it.noteId },
                    total = next.total,
                    nextCursor = next.nextCursor,
                )
                if (!hasPinnedFirst(combined.items)) {
                    throw OrganizationResponseException("服务器置顶排序回执无效，请刷新后重试。")
                }
                mutableState.update {
                    if (it.target != expected || it.scope.key != current.scope.key) it
                    else it.copy(pages = it.pages + (current.scope.key to combined), loadingMore = false)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val issue = failure(error, "load-more")
                if (issue.conflict) {
                    val scope = state.value.scope
                    loadPage(expected, scope)
                    mutableState.update {
                        if (it.target != expected) it else it.copy(failure = issue)
                    }
                } else {
                    publishFailure(expected, error, "load-more", loadingMore = false)
                }
            }
        }
    }

    suspend fun moveNote(noteId: String, folderId: String?) = withContext(Dispatchers.IO) {
        mutate(noteId, "move-folder") { api, id ->
            val response = api.moveNativeNoteToFolder(id, MoveNativeNoteToFolderRequest(folderId))
            val receipt = response.data
            if (response.code != 0 || receipt == null || receipt.noteId != id || receipt.folderId != folderId) {
                throw OrganizationResponseException("服务器没有确认新的文件夹归属，请刷新后重试。")
            }
        }
    }

    suspend fun setPinned(noteId: String, pinned: Boolean) = withContext(Dispatchers.IO) {
        mutate(noteId, "set-pin") { api, id ->
            val response = api.setNativeNoteMarkers(id, SetNativeNoteMarkersRequest(isPinned = pinned))
            val receipt = response.data
            if (response.code != 0 || receipt == null || receipt.noteId != id || receipt.isPinned != pinned) {
                throw OrganizationResponseException("服务器没有确认新的置顶状态，请刷新后重试。")
            }
        }
    }

    suspend fun setFavorite(noteId: String, favorite: Boolean) = withContext(Dispatchers.IO) {
        mutate(noteId, "set-favorite") { api, id ->
            val response = api.setNativeNoteMarkers(id, SetNativeNoteMarkersRequest(isFavorite = favorite))
            val receipt = response.data
            if (response.code != 0 || receipt == null || receipt.noteId != id || receipt.isFavorite != favorite) {
                throw OrganizationResponseException("服务器没有确认新的收藏状态，请刷新后重试。")
            }
        }
    }

    fun dismissFailure() {
        mutableState.update { it.copy(failure = null, message = null) }
    }

    private suspend fun mutate(noteId: String, operation: String, request: suspend (ApiService, String) -> Unit) = mutex.withLock {
        val expected = requireTarget() ?: return@withLock
        val noteIsInCurrentPage = state.value.page?.items?.any { it.noteId == noteId } == true
        if (!noteIsInCurrentPage) return@withLock
        if (noteId in state.value.pendingNoteIds) return@withLock
        mutableState.update { it.copy(pendingNoteIds = it.pendingNoteIds + noteId, failure = null, message = null) }
        try {
            request(clients.noteUploadApiService(expected.binding), noteId)
            checkCurrent(expected)
            val scope = state.value.scope
            mutableState.update {
                it.copy(
                    failure = null,
                    message = if (operation == "move-folder") "文件夹归属已更新。" else "标记已更新。",
                )
            }
            loadPage(expected, scope)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error is UploadSessionChangedException || error is NoteOrganizationSessionChangedException) {
                resetForTarget(target())
            } else {
                val issue = failure(error, operation)
                val scope = state.value.scope
                loadPage(expected, scope)
                mutableState.update {
                    if (it.target != expected) it
                    else it.copy(pendingNoteIds = it.pendingNoteIds - noteId, failure = issue, message = null)
                }
            }
        } finally {
            mutableState.update {
                if (it.target != expected) it
                else it.copy(pendingNoteIds = it.pendingNoteIds - noteId)
            }
        }
    }

    private suspend fun loadCatalog(expected: NoteOrganizationTarget) {
        val api = clients.noteUploadApiService(expected.binding)
        val folderResponse = api.getNativeNoteFolders()
        checkCurrent(expected)
        if (folderResponse.code != 0 || folderResponse.data == null) {
            throw OrganizationResponseException("无法读取服务器文件夹，请刷新后重试。")
        }
        val tagResponse = api.getNativeNoteTags()
        checkCurrent(expected)
        if (tagResponse.code != 0 || tagResponse.data == null) {
            throw OrganizationResponseException("无法读取服务器标签，请刷新后重试。")
        }
        mutableState.update {
            if (it.target != expected) it
            else {
                val currentTag = it.scope as? NoteOrganizationScope.Tag
                val currentTagData = currentTag?.let { selected -> tagResponse.data.firstOrNull { tag -> tag.tagId == selected.tagId } }
                val fallbackScope = it.tagReturnScope ?: NoteOrganizationScope.Directory(null, true)
                val nextScope = when {
                    currentTag == null -> it.scope
                    currentTagData != null -> currentTag.copy(name = currentTagData.name)
                    else -> fallbackScope
                }
                val nextReturnScope = (it.returnScope as? NoteOrganizationScope.Tag)?.let { selected ->
                    tagResponse.data.firstOrNull { tag -> tag.tagId == selected.tagId }
                        ?.let { tag -> selected.copy(name = tag.name) }
                        ?: it.tagReturnScope
                } ?: it.returnScope
                it.copy(
                    scope = nextScope,
                    returnScope = nextReturnScope,
                    tagReturnScope = if (currentTag != null && currentTagData == null) null else it.tagReturnScope,
                    folders = folderResponse.data,
                    tags = tagResponse.data,
                    catalogLoaded = true,
                    failure = null,
                    message = if (currentTag != null && currentTagData == null) "这个标签已不存在，已返回原目录。" else it.message,
                )
            }
        }
    }

    private suspend fun loadPage(expected: NoteOrganizationTarget, scope: NoteOrganizationScope) {
        mutableState.update {
            if (it.target != expected) it
            else it.copy(loading = true, loadingMore = false, failure = null)
        }
        try {
            val page = requestPage(expected, scope, 0, null)
            checkCurrent(expected)
            mutableState.update {
                if (it.target != expected || it.scope.key != scope.key) it
                else it.copy(pages = it.pages + (scope.key to page), loading = false, loadingMore = false)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            publishFailure(expected, error, "load-page")
        }
    }

    private suspend fun requestPage(
        expected: NoteOrganizationTarget,
        scope: NoteOrganizationScope,
        offset: Int,
        cursor: String?,
    ): NoteOrganizationPage {
        val api = clients.noteUploadApiService(expected.binding)
        val sort = state.value.sortByScope[scope.sortKey] ?: NoteOrganizationSort.RecentEdited
        val page = when (scope) {
            is NoteOrganizationScope.Directory -> {
                val response = api.getNativeNoteDirectory(
                    folderId = scope.folderId,
                    includeDescendants = scope.includeDescendants,
                    offset = offset,
                    limit = PAGE_SIZE,
                    sort = sort.wireValue,
                    cursor = cursor,
                )
                checkCurrent(expected)
                val data = response.data
                if (response.code != 0 || data == null) {
                    throw OrganizationResponseException("无法读取服务器目录，请刷新后重试。")
                }
                NoteOrganizationPage(data.items, data.folders, data.path, data.total, data.offset, data.nextCursor)
            }
            is NoteOrganizationScope.Tag -> {
                val response = api.getNativeNoteTagDirectory(
                    tagId = scope.tagId,
                    offset = offset,
                    limit = PAGE_SIZE,
                    sort = sort.wireValue,
                    cursor = cursor,
                )
                checkCurrent(expected)
                val data = response.data
                if (response.code != 0 || data == null || data.tag.tagId != scope.tagId) {
                    throw OrganizationResponseException("无法读取服务器标签目录，请刷新后重试。")
                }
                NoteOrganizationPage(data.items, emptyList(), emptyList(), data.total, data.offset, data.nextCursor)
            }
            NoteOrganizationScope.Favorites -> {
                val response = api.getNativeNoteFavorites(
                    offset = offset,
                    limit = PAGE_SIZE,
                    sort = sort.wireValue,
                    cursor = cursor,
                )
                checkCurrent(expected)
                val data = response.data
                if (response.code != 0 || data == null) {
                    throw OrganizationResponseException("无法读取服务器收藏，请刷新后重试。")
                }
                NoteOrganizationPage(data.items, emptyList(), emptyList(), data.total, data.offset, data.nextCursor)
            }
        }
        if (page.offset < 0 || page.items.size > PAGE_SIZE || page.total < page.items.size ||
            page.offset + page.items.size > page.total ||
            page.items.map { it.noteId }.distinct().size != page.items.size || !hasPinnedFirst(page.items)
        ) {
            throw OrganizationResponseException("服务器目录分页回执无效，请刷新后重试。")
        }
        return page
    }

    private fun hasPinnedFirst(items: List<NativeNoteDirectoryItemDto>): Boolean {
        var sawUnpinned = false
        for (item in items) {
            if (item.isPinned == true && sawUnpinned) return false
            if (item.isPinned != true) sawUnpinned = true
        }
        return true
    }

    private fun requireTarget(): NoteOrganizationTarget? {
        val expected = target()
        if (expected == null) {
            mutableState.value = NoteOrganizationState(failure = failure("请先登录后查看服务器目录、标签和收藏。", "session"))
            return null
        }
        resetForTarget(expected)
        return expected
    }

    private fun resetForTarget(expected: NoteOrganizationTarget?) {
        if (state.value.target != expected) mutableState.value = NoteOrganizationState(target = expected)
    }

    private fun checkCurrent(expected: NoteOrganizationTarget) {
        if (target() != expected) throw NoteOrganizationSessionChangedException()
    }

    private fun publishFailure(
        expected: NoteOrganizationTarget,
        error: Exception,
        operation: String,
        loading: Boolean = false,
        loadingMore: Boolean = false,
    ) {
        if (error is UploadSessionChangedException || error is NoteOrganizationSessionChangedException) {
            resetForTarget(target())
            return
        }
        val issue = failure(error, operation)
        mutableState.update {
            if (it.target != expected) it
            else it.copy(loading = loading, loadingMore = loadingMore, failure = issue, message = null)
        }
    }

    private fun failure(error: Exception, operation: String): NoteOrganizationFailure {
        val diagnosticId = UUID.randomUUID().toString()
        val status = (error as? HttpException)?.code()
        val conflict = status == 409
        val message = when {
            error is OrganizationResponseException -> error.message.orEmpty()
            conflict -> readChineseServerMessage(error as HttpException)
                ?: "服务器中的笔记状态已变化，列表已重新读取，请核对最新内容后重试。"
            status == 401 || status == 403 -> "登录状态已变化，请重新登录后重试。"
            status == 404 -> readChineseServerMessage(error as HttpException)
                ?: "笔记或目标文件夹已不存在，请刷新后重试。"
            error is SocketTimeoutException -> "服务器响应超时，请检查连接后重试。"
            error is SerializationException -> "服务器回执无法读取，请刷新后重试。"
            error is IOException -> "无法连接服务器，请检查连接后重试。"
            else -> "笔记整理操作失败，请刷新后重试。"
        }
        logs.warn(
            ORGANIZATION_FAILURE_LOG,
            if (conflict) "笔记整理发生服务器冲突" else "笔记整理请求失败",
            mapOf("diagnosticId" to diagnosticId, "operation" to operation, "httpStatus" to status, "conflict" to conflict),
        )
        return NoteOrganizationFailure(message, diagnosticId, status, conflict)
    }

    private fun readChineseServerMessage(error: HttpException): String? = runCatching {
        val response = Json.parseToJsonElement(error.response()?.errorBody()?.string().orEmpty()).jsonObject
        val message = response["message"]?.jsonPrimitive?.content
            ?: response["data"]?.jsonPrimitive?.content
        message?.takeIf { value ->
            value.isNotBlank() && value.length <= MAX_SERVER_MESSAGE_LENGTH && value.any { it in '一'..'鿿' }
        }
    }.getOrNull()

    private class OrganizationResponseException(message: String) : IOException(message)

    companion object {
        const val PAGE_SIZE = 50
        internal const val ORGANIZATION_FAILURE_LOG = "notes.organization.failure"
        private const val ROOT_FOLDER_KEY = "root"
        private const val MAX_SERVER_MESSAGE_LENGTH = 240
    }
}
