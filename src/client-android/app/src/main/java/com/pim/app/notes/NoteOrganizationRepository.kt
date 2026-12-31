package com.pim.app.notes

import android.content.Context
import android.util.Base64
import android.util.Log

import com.pim.core.auth.TokenManager
import com.pim.core.contract.CreateNativeNoteFolderRequest
import com.pim.core.contract.MoveNativeNoteFolderRequest
import com.pim.core.contract.MoveNativeNoteToFolderRequest
import com.pim.core.contract.NativeNoteDirectoryItemDto
import com.pim.core.contract.NativeNoteFolderDeletePreviewDto
import com.pim.core.contract.NativeNoteFolderDto
import com.pim.core.contract.NativeNoteFolderPathSegmentDto
import com.pim.core.contract.NativeNoteFolderRecycleDto
import com.pim.core.contract.NativeNoteFolderRestorePreviewDto
import com.pim.core.contract.NativeNoteMcpNoteSummaryDto
import com.pim.core.contract.NativeNoteMcpRecycleRequest
import com.pim.core.contract.NativeNoteOrganizationDto
import com.pim.core.contract.NativeNoteTagDto
import com.pim.core.contract.NativeNoteTagRestorePreviewDto
import com.pim.core.contract.RenameNativeNoteFolderRequest
import com.pim.core.contract.RenameNativeNoteTagRequest
import com.pim.core.contract.RestoreNativeNoteFolderRequest
import com.pim.core.contract.SetNativeNoteMarkersRequest
import com.pim.core.contract.SetNativeNoteTagsRequest
import com.pim.core.contract.UnifiedRecycleBinItemDto
import com.pim.core.contract.UnifiedRecycleBinRestoreItem
import com.pim.core.contract.UnifiedRecycleBinRestoreRequest
import com.pim.core.contract.UnifiedRecycleBinRestoreResultDto
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore

import dagger.hilt.android.qualifiers.ApplicationContext

import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

import javax.inject.Inject
import javax.inject.Singleton

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

import retrofit2.HttpException

data class NoteOrganizationState(
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val folderId: String? = null,
    val includeDescendants: Boolean = false,
    val directorySort: String = "recent-edited",
    val favoritesSort: String = "recent-edited",
    val tagSort: String = "recent-edited",
    val folders: List<NativeNoteFolderDto> = emptyList(),
    val path: List<NativeNoteFolderPathSegmentDto> = emptyList(),
    val items: List<NativeNoteDirectoryItemDto> = emptyList(),
    val total: Int = 0,
    val favoritesItems: List<NativeNoteDirectoryItemDto> = emptyList(),
    val favoritesTotal: Int = 0,
    val favoritesLoading: Boolean = false,
    val favoritesLoaded: Boolean = false,
    val favoritesFailure: String? = null,
    val tags: List<NativeNoteTagDto> = emptyList(),
    val tagsLoaded: Boolean = false,
    val selectedTagId: String? = null,
    val tagItems: List<NativeNoteDirectoryItemDto> = emptyList(),
    val recycleItems: List<UnifiedRecycleBinItemDto> = emptyList(),
    val recycleLoaded: Boolean = false,
    val failure: String? = null,
    val operation: String? = null,
    val operationFailure: String? = null,
    val folderDeletePreview: NativeNoteFolderDeletePreviewDto? = null,
    val folderDeletePreviewLoading: Boolean = false,
    val lastFolderRecycle: NativeNoteFolderRecycleDto? = null,
    val restorePreview: NoteRecycleRestorePreview? = null,
    val restorePreviewLoading: Boolean = false,
    val lastRestoreResults: List<UnifiedRecycleBinRestoreResultDto> = emptyList(),
)

data class NoteRecycleRestorePreview(
    val itemKey: String,
    val folder: NativeNoteFolderRestorePreviewDto? = null,
    val tag: NativeNoteTagRestorePreviewDto? = null,
)

@Serializable
private data class PendingOrganizationOperation(
    val requestId: String,
    val expectedRevision: String? = null,
)

@Serializable
private data class PendingFolderCreation(
    val folderId: String,
    val serverIdentity: String,
    val ownerId: String,
    val name: String,
    val parentFolderId: String?,
)

@Serializable
private data class PendingFolderDeletion(
    val folderId: String,
    val previewToken: String,
    val preview: NativeNoteFolderDeletePreviewDto,
    val serverIdentity: String,
    val ownerId: String,
)

private const val FOLDER_CREATE_PREFIX = "create-folder:"
private const val FOLDER_DELETE_PREFIX = "delete-folder:"

/**
 * Account-scoped note organization. The server owns folders, tags and lifecycle state.
 * Existing local notes remain readable while this repository keeps the last successful server
 * snapshot during a network or account transition failure.
 */
@Singleton
class NoteOrganizationRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val clients: ApiClientProvider,
    private val sessions: TokenManager,
    private val settings: ServerSettingsStore,
) {
    private val operations = OrganizationOperationStore(context)
    private val mutex = Mutex()
    private val mutableState = kotlinx.coroutines.flow.MutableStateFlow(NoteOrganizationState())
    val state = mutableState.asStateFlow()

    private data class Target(val binding: BoundUploadSession, val generation: Long)

    private data class DirectorySnapshot(
        val folders: List<NativeNoteFolderDto>,
        val path: List<NativeNoteFolderPathSegmentDto>,
        val items: List<NativeNoteDirectoryItemDto>,
        val total: Int,
    )

    private fun target(): Target? = runCatching {
        val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
        var result: Target? = null
        settings.commitSessionIfCurrentServer(origin) {
            val before = sessions.sessionIdentityGeneration()
            val session = sessions.snapshot()
            val after = sessions.sessionIdentityGeneration()
            val ownerId = session.ownerId
            if (before != after || session.tokens == null || session.serverIdentity != origin || ownerId == null) {
                false
            } else {
                result = Target(BoundUploadSession(origin, ownerId), after)
                true
            }
        }
        result
    }.getOrNull()

    fun currentAccountBinding(): BoundUploadSession? = target()?.binding

    suspend fun refresh(
        folderId: String? = state.value.folderId,
        includeDescendants: Boolean = state.value.includeDescendants,
        sort: String = state.value.directorySort,
    ) =
        withContext(Dispatchers.IO) {
            require(sort == "recent-edited" || sort == "recent-created")
            mutex.withLock {
                val expected = target() ?: run {
                    failRead("请登录后读取笔记目录")
                    return@withLock
                }
                mutableState.value = state.value.copy(loading = true, failure = null)
                try {
                    val snapshot = readDirectorySnapshot(expected, folderId, includeDescendants, sort)
                    mutableState.value = state.value.copy(
                        loaded = true,
                        loading = false,
                        folderId = folderId,
                        includeDescendants = includeDescendants,
                        directorySort = sort,
                        folders = snapshot.folders,
                        path = snapshot.path,
                        items = snapshot.items,
                        total = snapshot.total,
                        failure = null,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failRead(organizationErrorText(error))
                }
            }
        }

    suspend fun refreshFavorites(sort: String = state.value.favoritesSort) = withContext(Dispatchers.IO) {
        require(sort == "recent-edited" || sort == "recent-created")
        mutex.withLock {
            val expected = target() ?: run {
                mutableState.value = state.value.copy(favoritesLoading = false, favoritesFailure = "请登录后读取收藏")
                return@withLock
            }
            mutableState.value = state.value.copy(favoritesLoading = true, favoritesFailure = null)
            try {
                refreshFavoritesUnlocked(expected, sort)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.value = state.value.copy(
                    favoritesLoading = false,
                    favoritesFailure = organizationErrorText(error),
                )
            }
        }
    }

    private suspend fun refreshFavoritesUnlocked(expected: Target, sort: String = state.value.favoritesSort) {
        val api = clients.noteUploadApiService(expected.binding)
        val items = mutableListOf<NativeNoteDirectoryItemDto>()
        var offset = 0
        var total = 0
        var cursor: String? = null
        do {
            checkCurrent(expected)
            val response = api.listNativeNoteFavorites(
                offset = offset,
                limit = DIRECTORY_PAGE_SIZE,
                sort = sort,
                cursor = cursor,
            )
            requireResponse(response.code, response.message)
            val data = response.data ?: throw IOException("收藏响应缺少内容")
            total = data.total
            items += data.items
            offset += data.items.size
            require(data.items.size <= DIRECTORY_PAGE_SIZE && items.size <= MAX_DIRECTORY_ITEMS) {
                "收藏分页响应超出安全范围"
            }
            if (data.items.isEmpty() && offset < total) throw IOException("收藏分页没有继续返回内容")
            val nextCursor = data.nextCursor
            if (nextCursor != null && nextCursor == cursor && data.items.isNotEmpty()) {
                throw IOException("收藏分页游标没有前进")
            }
            cursor = nextCursor
        } while (offset < total)
        checkCurrent(expected)
        mutableState.value = state.value.copy(
            favoritesItems = items,
            favoritesTotal = total,
            favoritesSort = sort,
            favoritesLoading = false,
            favoritesLoaded = true,
            favoritesFailure = null,
        )
    }

    suspend fun setMarkers(noteId: String, isPinned: Boolean? = null, isFavorite: Boolean? = null): NativeNoteOrganizationDto =
        withContext(Dispatchers.IO) {
            require(isPinned != null || isFavorite != null) { "至少需要更新一种笔记标记" }
            mutex.withLock {
                val expected = requireTarget()
                mutableState.value = state.value.copy(operation = "正在更新笔记标记", operationFailure = null)
                try {
                    val response = clients.noteUploadApiService(expected.binding).setNativeNoteMarkers(
                        noteId,
                        SetNativeNoteMarkersRequest(isFavorite = isFavorite, isPinned = isPinned),
                    )
                    requireResponse(response.code, response.message)
                    val result = response.data ?: throw IOException("笔记标记响应缺少内容")
                    if (result.noteId != noteId) throw IOException("笔记标记响应的笔记身份不一致")
                    checkCurrent(expected)
                    val applyMarkers: (NativeNoteDirectoryItemDto) -> NativeNoteDirectoryItemDto = { item ->
                        if (item.noteId == noteId) item.copy(isPinned = result.isPinned, isFavorite = result.isFavorite) else item
                    }
                    mutableState.value = state.value.copy(
                        items = state.value.items.map(applyMarkers),
                        tagItems = state.value.tagItems.map(applyMarkers),
                        favoritesItems = state.value.favoritesItems.mapNotNull { item ->
                            if (item.noteId != noteId) item
                            else if (result.isFavorite) applyMarkers(item) else null
                        },
                    )
                    val directoryFailure = refreshAfterOperation(expected)
                    val favoritesFailure = if (state.value.favoritesLoaded) {
                        try {
                            refreshFavoritesUnlocked(expected)
                            null
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            organizationErrorText(error)
                        }
                    } else null
                    mutableState.value = state.value.copy(
                        operation = null,
                        operationFailure = listOfNotNull(
                            directoryFailure?.let { "目录刷新失败：$it" },
                            favoritesFailure?.let { "收藏刷新失败：$it" },
                        ).takeIf { it.isNotEmpty() }?.joinToString("；")?.let { "标记已保存，但$it，请重试刷新" },
                    )
                    result
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failOperation(organizationErrorText(error))
                    throw error
                }
            }
        }

    private suspend fun readDirectorySnapshot(
        expected: Target,
        folderId: String?,
        includeDescendants: Boolean,
        sort: String,
    ): DirectorySnapshot {
        val api = clients.noteUploadApiService(expected.binding)
        val foldersResponse = api.listNativeNoteFolders()
        requireResponse(foldersResponse.code, foldersResponse.message)
        val pages = mutableListOf<NativeNoteDirectoryItemDto>()
        var offset = 0
        var total = 0
        var cursor: String? = null
        do {
            checkCurrent(expected)
            val response = api.listNativeNoteDirectory(
                folderId = folderId,
                includeDescendants = includeDescendants,
                offset = offset,
                limit = DIRECTORY_PAGE_SIZE,
                sort = sort,
                cursor = cursor,
            )
            requireResponse(response.code, response.message)
            val data = response.data ?: throw IOException("目录响应缺少内容")
            total = data.total
            pages += data.items
            offset += data.items.size
            val nextCursor = data.nextCursor
            require(data.items.size <= DIRECTORY_PAGE_SIZE && pages.size <= MAX_DIRECTORY_ITEMS) {
                "目录分页响应超出安全范围"
            }
            if (data.items.isEmpty() && offset < total) throw IOException("目录分页没有继续返回内容")
            if (nextCursor != null && nextCursor == cursor && data.items.isNotEmpty()) {
                throw IOException("目录分页游标没有前进")
            }
            cursor = nextCursor
        } while (offset < total)
        val latest = api.listNativeNoteDirectory(
            folderId = folderId,
            includeDescendants = includeDescendants,
            offset = 0,
            limit = 1,
            sort = sort,
        )
        requireResponse(latest.code, latest.message)
        val latestData = latest.data ?: throw IOException("目录响应缺少路径")
        checkCurrent(expected)
        return DirectorySnapshot(
            folders = foldersResponse.data.orEmpty(),
            path = latestData.path,
            items = pages,
            total = total,
        )
    }

    suspend fun refreshTags() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = target() ?: run {
                failRead("请登录后读取标签")
                return@withLock
            }
            try {
                refreshTagsUnlocked(expected)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failRead(organizationErrorText(error))
            }
        }
    }

    private suspend fun refreshTagsUnlocked(expected: Target) {
        val response = clients.noteUploadApiService(expected.binding).listNativeNoteTags()
        requireResponse(response.code, response.message)
        checkCurrent(expected)
        mutableState.value = state.value.copy(
            tags = response.data.orEmpty(),
            tagsLoaded = true,
            failure = null,
        )
    }

    suspend fun browseTag(tagId: String, sort: String = state.value.tagSort) = withContext(Dispatchers.IO) {
        require(sort == "recent-edited" || sort == "recent-created")
        mutex.withLock {
            val expected = target() ?: run {
                failRead("请登录后浏览标签")
                return@withLock
            }
            try {
                val api = clients.noteUploadApiService(expected.binding)
                val items = mutableListOf<NativeNoteDirectoryItemDto>()
                var offset = 0
                var total = 0
                var cursor: String? = null
                do {
                    checkCurrent(expected)
                    val response = api.listNativeNotesByTag(
                        tagId = tagId,
                        offset = offset,
                        limit = TAG_PAGE_SIZE,
                        sort = sort,
                        cursor = cursor,
                    )
                    requireResponse(response.code, response.message)
                    val data = response.data ?: throw IOException("标签响应缺少内容")
                    total = data.total
                    items += data.items
                    offset += data.items.size
                    val nextCursor = data.nextCursor
                    require(data.items.size <= TAG_PAGE_SIZE && items.size <= MAX_DIRECTORY_ITEMS) {
                        "标签分页响应超出安全范围"
                    }
                    if (data.items.isEmpty() && offset < total) throw IOException("标签分页没有继续返回内容")
                    if (nextCursor != null && nextCursor == cursor && data.items.isNotEmpty()) {
                        throw IOException("标签分页游标没有前进")
                    }
                    cursor = nextCursor
                } while (offset < total)
                checkCurrent(expected)
                mutableState.value = state.value.copy(
                    selectedTagId = tagId, tagItems = items, tagSort = sort, failure = null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failRead(organizationErrorText(error))
            }
        }
    }

    suspend fun createFolder(name: String, parentFolderId: String?) = mutate("正在新建文件夹") { api, expected ->
        val normalizedName = name.trim()
        if (normalizedName.isEmpty()) throw IOException("文件夹名称不能为空")
        val key = folderCreationKey(expected, parentFolderId, normalizedName)
        val pending = operations.readFolderCreation(key)
        val request = pending ?: PendingFolderCreation(
            folderId = UUID.randomUUID().toString(),
            serverIdentity = expected.binding.serverIdentity,
            ownerId = expected.binding.ownerId,
            name = normalizedName,
            parentFolderId = parentFolderId,
        ).also { operations.writeFolderCreation(key, it) }
        createFolderRequest(api, expected, key, request)
    }

    private suspend fun createFolderRequest(
        api: com.pim.core.network.ApiService,
        expected: Target,
        key: String,
        pending: PendingFolderCreation,
    ): NativeNoteFolderDto {
        checkCurrent(expected)
        val response = try {
            api.createNativeNoteFolder(
                CreateNativeNoteFolderRequest(
                    folderId = pending.folderId,
                    name = pending.name,
                    parentFolderId = pending.parentFolderId,
                ),
            )
        } catch (error: HttpException) {
            if (error.code() in setOf(400, 404, 409)) operations.clear(key)
            throw error
        }
        if (response.code != 0) {
            operations.clear(key)
            requireResponse(response.code, response.message)
        }
        val data = response.data ?: throw IOException("新建文件夹响应缺少内容")
        operations.clear(key)
        checkCurrent(expected)
        return data
    }

    suspend fun renameFolder(folderId: String, name: String) = mutate("正在重命名文件夹") { api, expected ->
        val response = api.renameNativeNoteFolder(folderId, RenameNativeNoteFolderRequest(name.trim()))
        requireResponse(response.code, response.message)
        checkCurrent(expected)
        response.data ?: throw IOException("重命名文件夹响应缺少内容")
    }

    suspend fun moveFolder(folderId: String, parentFolderId: String?) = mutate("正在移动文件夹") { api, expected ->
        val response = api.moveNativeNoteFolder(folderId, MoveNativeNoteFolderRequest(parentFolderId))
        requireResponse(response.code, response.message)
        checkCurrent(expected)
        response.data ?: throw IOException("移动文件夹响应缺少内容")
    }

    suspend fun moveNote(noteId: String, folderId: String?) = mutate("正在移动笔记") { api, expected ->
        val response = api.moveNativeNoteToFolder(noteId, MoveNativeNoteToFolderRequest(folderId))
        requireResponse(response.code, response.message)
        checkCurrent(expected)
        response.data ?: throw IOException("移动笔记响应缺少内容")
    }

    suspend fun setTags(noteId: String, names: List<String>) = mutate("正在保存标签", refreshTags = true) { api, expected ->
        val normalized = names.map(String::trim).filter(String::isNotEmpty).distinctBy(String::lowercase)
        val response = api.setNativeNoteTags(noteId, SetNativeNoteTagsRequest(normalized))
        requireResponse(response.code, response.message)
        checkCurrent(expected)
        response.data ?: throw IOException("标签响应缺少内容")
    }

    suspend fun renameTag(tag: NativeNoteTagDto, name: String) = mutate("正在重命名标签", refreshTags = true) { api, expected ->
        val targetTag = state.value.tags.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) && it.tagId != tag.tagId }
        val response = api.renameNativeNoteTag(
            tag.tagId,
            RenameNativeNoteTagRequest(
                name = name.trim(),
                expectedTargetTagId = targetTag?.tagId,
                mergeExisting = targetTag != null,
            ),
        )
        requireResponse(response.code, response.message)
        checkCurrent(expected)
        response.data ?: throw IOException("重命名标签响应缺少内容")
    }

    suspend fun deleteTag(tagId: String) = mutate("正在删除标签", refreshTags = true) { api, expected ->
        val response = api.deleteNativeNoteTag(tagId)
        requireResponse(response.code, response.message)
        checkCurrent(expected)
        response.data ?: throw IOException("删除标签响应缺少内容")
    }

    suspend fun previewDeleteFolder(folderId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            val pending = operations.readFolderDeletion(folderDeletionKey(expected, folderId))
            mutableState.value = state.value.copy(
                folderDeletePreview = pending?.preview,
                folderDeletePreviewLoading = true,
                operation = "正在读取文件夹删除范围",
                operationFailure = null,
            )
            try {
                val data = pending?.preview ?: run {
                    val preview = clients.noteUploadApiService(expected.binding).previewDeleteNativeNoteFolder(folderId)
                    requireResponse(preview.code, preview.message)
                    preview.data ?: throw IOException("删除预览缺少内容")
                }
                checkCurrent(expected)
                mutableState.value = state.value.copy(
                    folderDeletePreview = data,
                    folderDeletePreviewLoading = false,
                    operation = null,
                    operationFailure = null,
                )
                data
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.value = state.value.copy(folderDeletePreviewLoading = false)
                failOperation(organizationErrorText(error))
                throw error
            }
        }
    }

    suspend fun deleteFolder(folderId: String, previewToken: String? = null): NativeNoteFolderRecycleDto = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            mutableState.value = state.value.copy(
                operation = "正在回收文件夹",
                operationFailure = null,
            )
            try {
                val api = clients.noteUploadApiService(expected.binding)
                val deleted = deleteFolderRequest(api, expected, folderId, previewToken)
                val directoryFailure = refreshAfterOperation(expected)
                val recycleFailure = refreshRecycleBinAfterOperation(expected)
                mutableState.value = state.value.copy(
                    lastFolderRecycle = deleted,
                    folderDeletePreview = null,
                    folderDeletePreviewLoading = false,
                    operation = null,
                    operationFailure = operationRefreshFailure(directoryFailure, recycle = recycleFailure),
                )
                deleted
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error is HttpException && error.code() in setOf(400, 404, 409)) {
                    mutableState.value = state.value.copy(folderDeletePreview = null)
                }
                failOperation(organizationErrorText(error))
                throw error
            }
        }
    }

    private suspend fun deleteFolderRequest(
        api: com.pim.core.network.ApiService,
        expected: Target,
        folderId: String,
        previewToken: String?,
    ): NativeNoteFolderRecycleDto {
        checkCurrent(expected)
        val key = folderDeletionKey(expected, folderId)
        val existing = operations.readFolderDeletion(key)
        val preview = existing?.preview ?: state.value.folderDeletePreview
            ?.takeIf { it.folderId == folderId && (previewToken == null || it.previewToken == previewToken) }
            ?: run {
                val response = api.previewDeleteNativeNoteFolder(folderId)
                requireResponse(response.code, response.message)
                response.data ?: throw IOException("删除预览缺少内容")
            }
        val token = existing?.previewToken ?: previewToken ?: preview.previewToken
        val pending = existing ?: PendingFolderDeletion(
            folderId = folderId,
            previewToken = token,
            preview = preview.copy(previewToken = token),
            serverIdentity = expected.binding.serverIdentity,
            ownerId = expected.binding.ownerId,
        ).also { operations.writeFolderDeletion(key, it) }
        val response = try {
            api.deleteNativeNoteFolder(folderId, pending.previewToken)
        } catch (error: HttpException) {
            if (error.code() in setOf(400, 404, 409)) operations.clear(key)
            throw error
        }
        if (response.code != 0) {
            operations.clear(key)
            requireResponse(response.code, response.message)
        }
        val deleted = response.data ?: throw IOException("删除文件夹响应缺少内容")
        operations.clear(key)
        checkCurrent(expected)
        return deleted
    }

    suspend fun restoreFolder(folderId: String, deletedAt: String, expectedName: String? = null) = mutate("正在恢复文件夹") { api, expected ->
        val response = api.restoreNativeNoteFolder(
            folderId, RestoreNativeNoteFolderRequest(expectedDeletedAt = deletedAt, expectedRestoredName = expectedName),
        )
        requireResponse(response.code, response.message)
        checkCurrent(expected)
        response.data ?: throw IOException("恢复文件夹响应缺少内容")
    }

    suspend fun recycleNote(noteId: String): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            val key = "recycle-note:" + noteId
            mutableState.value = state.value.copy(operation = "正在回收笔记", operationFailure = null)
            try {
                val api = clients.noteUploadApiService(expected.binding)
                val pending = operations.read(key)
                val summary = if (pending == null) findMcpNote(api, noteId) else null
                val request = pending ?: PendingOrganizationOperation(
                    UUID.randomUUID().toString(),
                    summary?.revision ?: throw IOException("笔记生命周期响应缺少版本令牌"),
                )
                if (pending == null) operations.write(key, request)
                val expectedRevision = request.expectedRevision
                    ?: throw IOException("本机保存的回收重试凭证不完整，请刷新笔记目录后重试")
                val response = api.recycleNativeNote(
                    noteId,
                    NativeNoteMcpRecycleRequest(
                        expectedRevision = expectedRevision,
                        requestId = request.requestId,
                    ),
                )
                requireResponse(response.code, response.message)
                val data = response.data ?: throw IOException("回收笔记响应缺少回执")
                val receipt = data.receipt
                if (receipt.status.isTerminalOperationResult()) operations.clear(key)
                checkCurrent(expected)
                val directoryFailure = refreshAfterOperation(expected)
                val recycleFailure = refreshRecycleBinAfterOperation(expected)
                mutableState.value = state.value.copy(
                    operation = null,
                    operationFailure = operationRefreshFailure(directoryFailure, recycle = recycleFailure),
                )
                data.receipt.message
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failOperation(organizationErrorText(error))
                throw error
            }
        }
    }

    suspend fun reconcileNoteOperation(noteId: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            val key = "recycle-note:" + noteId
            val pending = operations.read(key) ?: return@withLock true
            try {
                val response = clients.noteUploadApiService(expected.binding).getNativeNoteOperation(noteId, pending.requestId)
                requireResponse(response.code, response.message)
                val data = response.data ?: throw IOException("回收操作查询缺少回执")
                if (data.state.isTerminalOperationResult() ||
                    data.receipt.status.isTerminalOperationResult()
                ) operations.clear(key)
                checkCurrent(expected)
                refreshUnlocked(expected)
                refreshRecycleBinUnlocked(expected)
                true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failOperation(organizationErrorText(error))
                false
            }
        }
    }

    /** Reconciles note recycle requests that were persisted before a response was received. */
    suspend fun reconcilePendingNoteOperations(): Int = withContext(Dispatchers.IO) {
        val noteIds = operations.pendingRecycleNoteIds()
        if (noteIds.isEmpty() || target() == null) return@withContext 0
        var reconciled = 0
        for (noteId in noteIds) {
            try {
                if (reconcileNoteOperation(noteId)) reconciled++
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failOperation(organizationErrorText(error))
            }
        }
        reconciled
    }

    suspend fun reconcilePendingOperations(): Int = withContext(Dispatchers.IO) {
        val expected = target() ?: return@withContext 0
        var reconciled = 0
        for (pending in operations.pendingFolderCreations(expected.binding)) {
            if (reconcilePendingFolderCreation(expected, pending)) reconciled++
        }
        for (pending in operations.pendingFolderDeletions(expected.binding)) {
            if (reconcilePendingFolderDeletion(expected, pending)) reconciled++
        }
        reconciled + reconcilePendingNoteOperations()
    }

    private suspend fun reconcilePendingFolderCreation(
        expected: Target,
        pending: PendingFolderCreation,
    ): Boolean = mutex.withLock {
        if (target() != expected) return@withLock false
        val key = folderCreationKey(expected, pending.parentFolderId, pending.name)
        val current = operations.readFolderCreation(key) ?: return@withLock true
        if (current.folderId != pending.folderId) return@withLock false
        mutableState.value = state.value.copy(operation = "正在重试文件夹创建", operationFailure = null)
        try {
            val created = createFolderRequest(
                clients.noteUploadApiService(expected.binding), expected, key, current,
            )
            val directoryFailure = refreshAfterOperation(expected)
            mutableState.value = state.value.copy(
                operation = null,
                operationFailure = operationRefreshFailure(directoryFailure),
            )
            Log.i(LOG_TAG, "note-folder-create-reconciled: " + created.folderId)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failOperation(organizationErrorText(error))
            false
        }
    }

    private suspend fun reconcilePendingFolderDeletion(
        expected: Target,
        pending: PendingFolderDeletion,
    ): Boolean = mutex.withLock {
        if (target() != expected) return@withLock false
        val key = folderDeletionKey(expected, pending.folderId)
        val current = operations.readFolderDeletion(key) ?: return@withLock true
        if (current.previewToken != pending.previewToken) return@withLock false
        mutableState.value = state.value.copy(operation = "正在重试文件夹回收", operationFailure = null)
        try {
            val deleted = deleteFolderRequest(
                clients.noteUploadApiService(expected.binding), expected, current.folderId,
                current.previewToken,
            )
            val directoryFailure = refreshAfterOperation(expected)
            val recycleFailure = refreshRecycleBinAfterOperation(expected)
            mutableState.value = state.value.copy(
                lastFolderRecycle = deleted,
                folderDeletePreview = null,
                folderDeletePreviewLoading = false,
                operation = null,
                operationFailure = operationRefreshFailure(directoryFailure, recycle = recycleFailure),
            )
            Log.i(LOG_TAG, "note-folder-delete-reconciled: " + deleted.folderId)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failOperation(organizationErrorText(error))
            false
        }
    }

    suspend fun refreshRecycleBin() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = target() ?: run {
                failRead("请登录后读取回收站")
                return@withLock
            }
            try {
                refreshRecycleBinUnlocked(expected)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failRead(organizationErrorText(error))
            }
        }
    }

    suspend fun previewRestoreRecycleItem(item: UnifiedRecycleBinItemDto): NoteRecycleRestorePreview =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val expected = requireTarget()
                mutableState.value = state.value.copy(
                    restorePreview = null,
                    restorePreviewLoading = true,
                    operation = "正在读取恢复预览",
                    operationFailure = null,
                )
                try {
                    val preview = readRestorePreview(expected, item)
                    mutableState.value = state.value.copy(
                        restorePreview = preview,
                        restorePreviewLoading = false,
                        operation = null,
                        operationFailure = null,
                    )
                    preview
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    mutableState.value = state.value.copy(restorePreviewLoading = false)
                    failOperation(organizationErrorText(error))
                    throw error
                }
            }
        }

    suspend fun restoreRecycleItem(item: UnifiedRecycleBinItemDto): List<UnifiedRecycleBinRestoreResultDto> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val expected = requireTarget()
                val key = "restore:" + item.domain + ":" + item.type + ":" + item.id
                mutableState.value = state.value.copy(operation = "正在恢复回收项目", operationFailure = null)
                try {
                    val preview = state.value.restorePreview?.takeIf { it.itemKey == recycleItemKey(item) }
                        ?: readRestorePreview(expected, item)
                    val pending = operations.read(key)
                    val requestId = pending?.requestId ?: UUID.randomUUID().toString()
                    val expectedRevision = pending?.expectedRevision ?: item.revision
                    if (pending == null || pending.expectedRevision == null) {
                        operations.write(key, PendingOrganizationOperation(requestId, expectedRevision))
                    }
                    val folderPreview = preview.folder
                    val tagPreview = preview.tag
                    val response = clients.nativeNoteRecycleBinApiService(expected.binding).restoreRecycleBin(
                        UnifiedRecycleBinRestoreRequest(
                            listOf(
                                UnifiedRecycleBinRestoreItem(
                                    domain = item.domain,
                                    type = item.type,
                                    id = item.id,
                                    expectedRevision = expectedRevision,
                                    expectedDeletedAt = item.expectedDeletedAt ?: item.recycledAt,
                                    requestId = requestId,
                                    confirmRootFallback = folderPreview?.parentMissing == true,
                                    expectedRestoredName = folderPreview
                                        ?.takeIf { it.nameWillChange }?.proposedName,
                                    confirmTagReuse = tagPreview?.requiresReuseConfirmation == true,
                                    expectedExistingTagId = tagPreview
                                        ?.takeIf { it.requiresReuseConfirmation }?.existingTagId,
                                ),
                            ),
                        ),
                    )
                    requireResponse(response.code, response.message)
                    val results = response.data?.results ?: throw IOException("恢复回执缺少内容")
                    val result = results.singleOrNull()
                    if (result != null && result.status.isTerminalOperationResult()) operations.clear(key)
                    checkCurrent(expected)
                    val directoryFailure = refreshAfterOperation(expected)
                    val recycleFailure = refreshRecycleBinAfterOperation(expected)
                    mutableState.value = state.value.copy(
                        lastRestoreResults = results,
                        restorePreview = null,
                        restorePreviewLoading = false,
                        operation = null,
                        operationFailure = operationRefreshFailure(directoryFailure, recycle = recycleFailure),
                    )
                    results
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failOperation(organizationErrorText(error))
                    throw error
                }
            }
        }

    private suspend fun readRestorePreview(
        expected: Target,
        item: UnifiedRecycleBinItemDto,
    ): NoteRecycleRestorePreview {
        val key = recycleItemKey(item)
        val api = clients.noteUploadApiService(expected.binding)
        val folder = if (item.domain.equals("notes", ignoreCase = true) &&
            item.type.equals("folder", ignoreCase = true)) {
            val deletedAt = item.expectedDeletedAt ?: item.recycledAt
                ?: throw IOException("文件夹回收项缺少删除时间令牌，请刷新回收站")
            val response = api.previewRestoreNativeNoteFolder(item.id, deletedAt)
            requireResponse(response.code, response.message)
            checkCurrent(expected)
            response.data ?: throw IOException("文件夹恢复预览缺少内容")
        } else null
        val tag = if (item.domain.equals("notes", ignoreCase = true) &&
            item.type.equals("tag", ignoreCase = true)) {
            val deletedAt = item.expectedDeletedAt ?: item.recycledAt
                ?: throw IOException("标签回收项缺少删除时间令牌，请刷新回收站")
            val response = api.previewRestoreNativeNoteTag(item.id, deletedAt)
            requireResponse(response.code, response.message)
            checkCurrent(expected)
            response.data ?: throw IOException("标签恢复预览缺少内容")
        } else null
        return NoteRecycleRestorePreview(itemKey = key, folder = folder, tag = tag)
    }

    suspend fun purgeRecycleItems(items: List<UnifiedRecycleBinItemDto>): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = requireTarget()
            mutableState.value = state.value.copy(operation = "正在永久清理回收项目", operationFailure = null)
            try {
                val refs = items.map { item ->
                    val deletedAt = item.expectedDeletedAt ?: item.recycledAt ?: throw IOException("回收项缺少删除时间令牌")
                    com.pim.core.contract.RecycleBinItemRef(
                        domain = item.domain, id = item.id, expectedDeletedAt = deletedAt,
                    )
                }
                val response = clients.nativeNoteRecycleBinApiService(expected.binding).purgeRecycleBin(
                    com.pim.core.contract.RecycleBinPurgeRequest(refs, UUID.randomUUID().toString()),
                )
                requireResponse(response.code, response.message)
                val receipt = response.data ?: throw IOException("永久清理响应缺少回执")
                checkCurrent(expected)
                val recycleFailure = refreshRecycleBinAfterOperation(expected)
                mutableState.value = state.value.copy(
                    operation = null,
                    operationFailure = operationRefreshFailure(null, recycle = recycleFailure),
                )
                receipt.items.joinToString("；") { result -> result.title + "：" + result.status }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failOperation(organizationErrorText(error))
                throw error
            }
        }
    }

    private suspend fun <T> mutate(
        label: String,
        refreshTags: Boolean = false,
        block: suspend (com.pim.core.network.ApiService, Target) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val expected = requireTarget()
                mutableState.value = state.value.copy(operation = label, operationFailure = null)
                try {
                    val result = block(clients.noteUploadApiService(expected.binding), expected)
                    val directoryFailure = refreshAfterOperation(expected)
                    val tagFailure = if (refreshTags) {
                        try {
                            refreshTagsUnlocked(expected)
                            null
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            organizationErrorText(error)
                        }
                    } else null
                    mutableState.value = state.value.copy(
                        operation = null,
                        operationFailure = operationRefreshFailure(directoryFailure, tags = tagFailure),
                    )
                    result
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failOperation(organizationErrorText(error))
                    throw error
                }
            }
        }

    private suspend fun refreshUnlocked(expected: Target) {
        val currentFolder = state.value.folderId
        val currentDescendants = state.value.includeDescendants
        val currentSort = state.value.directorySort
        val snapshot = readDirectorySnapshot(expected, currentFolder, currentDescendants, currentSort)
        checkCurrent(expected)
        mutableState.value = state.value.copy(
            loaded = true, loading = false, folders = snapshot.folders,
            path = snapshot.path, items = snapshot.items, total = snapshot.total, directorySort = currentSort, failure = null,
        )
    }

    private suspend fun refreshAfterOperation(expected: Target): String? = try {
        refreshUnlocked(expected)
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        organizationErrorText(error)
    }

    private suspend fun refreshRecycleBinAfterOperation(expected: Target): String? = try {
        refreshRecycleBinUnlocked(expected)
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        organizationErrorText(error)
    }

    private fun operationRefreshFailure(directory: String?, tags: String? = null, recycle: String? = null): String? {
        val failures = listOfNotNull(
            directory?.let { "目录刷新失败：$it" },
            tags?.let { "标签刷新失败：$it" },
            recycle?.let { "回收站刷新失败：$it" },
        )
        return failures.takeIf { it.isNotEmpty() }?.let {
            "操作已提交，但" + it.joinToString("；") + "，请重试刷新"
        }
    }

    private fun folderCreationKey(expected: Target, parentFolderId: String?, name: String): String {
        return pendingOperationKey(
            FOLDER_CREATE_PREFIX, expected, parentFolderId.orEmpty(), name.lowercase(Locale.ROOT),
        )
    }

    private fun folderDeletionKey(expected: Target, folderId: String): String =
        pendingOperationKey(FOLDER_DELETE_PREFIX, expected, folderId)

    private fun pendingOperationKey(prefix: String, expected: Target, vararg values: String): String {
        val identity = listOf(
            prefix,
            expected.binding.serverIdentity,
            expected.binding.ownerId,
        ) + values
        val canonicalIdentity = identity.joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-256").digest(canonicalIdentity.toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        return prefix + encoded
    }

    private suspend fun refreshRecycleBinUnlocked(expected: Target) {
        val api = clients.nativeNoteRecycleBinApiService(expected.binding)
        val items = mutableListOf<UnifiedRecycleBinItemDto>()
        var page = 1
        var total = 0
        do {
            checkCurrent(expected)
            val response = api.listRecycleBin(domain = "notes", page = page, pageSize = RECYCLE_PAGE_SIZE)
            requireResponse(response.code, response.message)
            val data = response.data ?: throw IOException("回收站响应缺少内容")
            total = data.totalCount
            items += data.items
            page++
            require(items.size <= MAX_RECYCLE_ITEMS) { "回收站响应超出安全范围" }
            if (data.items.isEmpty() && items.size < total) throw IOException("回收站分页没有继续返回内容")
        } while (items.size < total && page <= MAX_RECYCLE_PAGES)
        require(items.size >= total) { "回收站分页超出安全范围" }
        checkCurrent(expected)
        mutableState.value = state.value.copy(
            recycleItems = items,
            recycleLoaded = true,
            failure = null,
        )
    }

    private suspend fun findMcpNote(api: com.pim.core.network.ApiService, noteId: String): NativeNoteMcpNoteSummaryDto {
        var offset = 0
        do {
            val response = api.listNativeNoteMcpNotes(offset = offset, limit = MCP_PAGE_SIZE)
            requireResponse(response.code, response.message)
            val data = response.data ?: throw IOException("笔记生命周期响应缺少内容")
            data.items.firstOrNull { it.noteId == noteId }?.let { return it }
            offset += data.items.size
            if (data.items.isEmpty()) break
        } while (offset < data.total && offset < MAX_MCP_ITEMS)
        throw IOException("笔记已不在当前账号的可回收列表中，请刷新")
    }

    private fun requireTarget(): Target = target() ?: throw IOException("请登录后操作笔记")

    private fun checkCurrent(expected: Target) {
        val current = target()
        check(current == expected) { "账号或服务器已切换，未应用本次笔记操作" }
    }

    private fun requireResponse(code: Int, message: String) {
        if (code != 0) throw IOException(message.ifBlank { "服务器拒绝了笔记操作" })
    }

    private fun failRead(message: String) {
        mutableState.value = state.value.copy(loading = false, failure = message)
        Log.w(LOG_TAG, "note-organization-read-failed: $message")
    }

    private fun failOperation(message: String) {
        mutableState.value = state.value.copy(operation = null, operationFailure = message)
        Log.w(LOG_TAG, "note-organization-operation-failed: $message")
    }

    private fun organizationErrorText(error: Throwable): String =
        error.message?.takeIf(String::isNotBlank) ?: "笔记组织操作失败，请重试"

    private fun String.isTerminalOperationResult(): Boolean = lowercase() in setOf(
        "applied", "succeeded", "completed", "success", "done",
        "failed", "rejected", "cancelled", "canceled", "not_verified", "conflict",
    )

    private class OrganizationOperationStore(context: Context) {
        private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        private val json = Json { ignoreUnknownKeys = true }

        @Synchronized fun read(key: String): PendingOrganizationOperation? =
            preferences.getString(key, null)?.let { value -> runCatching { json.decodeFromString<PendingOrganizationOperation>(value) }.getOrNull() }

        @Synchronized fun write(key: String, operation: PendingOrganizationOperation) {
            if (!preferences.edit().putString(key, json.encodeToString(operation)).commit()) {
                throw IOException("无法保存笔记操作重试凭证")
            }
        }

        @Synchronized fun readFolderCreation(key: String): PendingFolderCreation? =
            preferences.getString(key, null)?.let { value ->
                runCatching { json.decodeFromString<PendingFolderCreation>(value) }.getOrNull()
            }

        @Synchronized fun writeFolderCreation(key: String, operation: PendingFolderCreation) {
            if (!preferences.edit().putString(key, json.encodeToString(operation)).commit()) {
                throw IOException("无法保存文件夹创建重试凭证")
            }
        }

        @Synchronized fun pendingFolderCreations(binding: BoundUploadSession): List<PendingFolderCreation> =
            preferences.all.entries.asSequence()
                .filter { it.key.startsWith(FOLDER_CREATE_PREFIX) }
                .mapNotNull { (it.value as? String)?.let(::decodeFolderCreation) }
                .filter { it.serverIdentity == binding.serverIdentity && it.ownerId == binding.ownerId }
                .toList()

        @Synchronized fun readFolderDeletion(key: String): PendingFolderDeletion? =
            preferences.getString(key, null)?.let { value ->
                runCatching { json.decodeFromString<PendingFolderDeletion>(value) }.getOrNull()
            }

        @Synchronized fun writeFolderDeletion(key: String, operation: PendingFolderDeletion) {
            if (!preferences.edit().putString(key, json.encodeToString(operation)).commit()) {
                throw IOException("无法保存文件夹回收重试凭证")
            }
        }

        @Synchronized fun pendingFolderDeletions(binding: BoundUploadSession): List<PendingFolderDeletion> =
            preferences.all.entries.asSequence()
                .filter { it.key.startsWith(FOLDER_DELETE_PREFIX) }
                .mapNotNull { (it.value as? String)?.let(::decodeFolderDeletion) }
                .filter { it.serverIdentity == binding.serverIdentity && it.ownerId == binding.ownerId }
                .toList()

        private fun decodeFolderCreation(value: String): PendingFolderCreation? =
            runCatching { json.decodeFromString<PendingFolderCreation>(value) }.getOrNull()

        private fun decodeFolderDeletion(value: String): PendingFolderDeletion? =
            runCatching { json.decodeFromString<PendingFolderDeletion>(value) }.getOrNull()

        @Synchronized fun clear(key: String) {
            if (!preferences.edit().remove(key).commit()) {
                throw IOException("无法清除已完成笔记操作的重试凭证")
            }
        }

        @Synchronized fun pendingRecycleNoteIds(): List<String> =
            preferences.all.keys
                .filter { it.startsWith(RECYCLE_NOTE_PREFIX) }
                .map { it.removePrefix(RECYCLE_NOTE_PREFIX) }
                .filter(String::isNotBlank)
                .sorted()

        private companion object {
            const val RECYCLE_NOTE_PREFIX = "recycle-note:"
        }
    }

    private companion object {
        const val DIRECTORY_PAGE_SIZE = 50
        const val TAG_PAGE_SIZE = 50
        const val RECYCLE_PAGE_SIZE = 50
        const val MAX_DIRECTORY_ITEMS = 2_000
        const val MAX_RECYCLE_ITEMS = 2_000
        const val MAX_RECYCLE_PAGES = 40
        const val MCP_PAGE_SIZE = 50
        const val MAX_MCP_ITEMS = 2_000
        const val PREFERENCES = "note-organization-operations"
        const val LOG_TAG = "PimNoteOrganization"
    }

    private fun recycleItemKey(item: UnifiedRecycleBinItemDto): String =
        item.domain + ":" + item.type + ":" + item.id
}
