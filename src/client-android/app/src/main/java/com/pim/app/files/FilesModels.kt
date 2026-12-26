package com.pim.app.files

import com.pim.core.contract.FileItemDto
import com.pim.core.contract.FileProviderDto
import com.pim.core.contract.StorageSnapshotDto

/** Root folder ids used by the files list endpoint for the two built-in scopes. */
object FilesFolderIds {
    const val INBOX = "inbox"
    const val ROOT = "root"
}

/** Folder detection from the wire `itemType`; unknown types render as files. */
fun FileItemDto.isFolder(): Boolean =
    itemType.equals("folder", ignoreCase = true) ||
        itemType.equals("directory", ignoreCase = true)

/** Default source: the provider flagged default, else the first provider. */
fun defaultProvider(providers: List<FileProviderDto>): FileProviderDto? =
    providers.firstOrNull { it.isDefault == true } ?: providers.firstOrNull()

data class FilesFolder(
    val folderId: String?,
    val label: String,
    val path: String = "/",
)

data class FilesFailure(
    val message: String,
    val code: String? = null,
    val retryable: Boolean = true,
    val httpStatus: Int? = null,
    val network: Boolean = false,
)

class FilesRequestException(
    val failure: FilesFailure,
    cause: Throwable? = null,
) : Exception(failure.message, cause)

class InvalidFilesResponseException(message: String) : Exception(message)

data class FilesListPage(
    val items: List<FileItemDto>,
    val page: Int,
    val pageSize: Int,
    val totalCount: Int,
    val totalPages: Int,
    val folderId: String? = null,
)

data class FilesPageState(
    val providerId: String? = null,
    val folderId: String? = null,
    val folderPath: String = "/",
    val items: List<FileItemDto> = emptyList(),
    val page: Int = 0,
    val pageSize: Int = FilesPager.DEFAULT_PAGE_SIZE,
    val totalCount: Int = 0,
    val totalPages: Int = 0,
    val failure: FilesFailure? = null,
    val failedPage: Int? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
) {
    val canLoadMore: Boolean
        get() = page in 1 until totalPages && failure == null && !loading && !loadingMore
    val hasLoaded: Boolean get() = page > 0
    val isEmptyFolder: Boolean
        get() = hasLoaded && items.isEmpty() && failure == null && !loading
}

data class FilesFolderIdentity(
    val path: String,
    val folderId: String?,
)

data class FilesSourceState(
    val provider: FileProviderDto,
    val page: FilesPageState = FilesPageState(providerId = provider.id),
    val failure: FilesFailure? = null,
    val loadingProviders: Boolean = false,
    val pagesByFolder: Map<FilesFolderIdentity, FilesPageState> = emptyMap(),
) {
    val hasFailure: Boolean
        get() = failure != null || page.failure != null || pagesByFolder.values.any { it.failure != null }

    val displayFailure: FilesFailure?
        get() = failure ?: page.failure ?: pagesByFolder.values.firstOrNull { it.failure != null }?.failure

    fun pageFor(path: String, folderId: String?): FilesPageState {
        val identity = FilesFolderIdentity(path, folderId)
        return pagesByFolder[identity]
            ?: page.takeIf { it.folderPath == path && it.folderId == folderId }
            ?: FilesPageState(providerId = provider.id, folderId = folderId, folderPath = path)
    }

    fun withPage(page: FilesPageState): FilesSourceState = copy(
        page = page,
        pagesByFolder = pagesByFolder + (FilesFolderIdentity(page.folderPath, page.folderId) to page),
    )
}

data class FilesStorageSourceState(
    val snapshot: StorageSnapshotDto? = null,
    val failure: FilesFailure? = null,
    val loading: Boolean = false,
)

data class FilesUiState(
    val loadingProviders: Boolean = false,
    val providers: List<FileProviderDto> = emptyList(),
    val selectedProviderId: String? = null,
    val sources: List<FilesSourceState> = emptyList(),
    val path: List<FilesFolder> = listOf(FilesFolder(null, "根目录")),
    val query: String = "",
    val submittedQuery: String = "",
    val searchItems: List<FileItemDto> = emptyList(),
    val searchFailure: FilesFailure? = null,
    val searching: Boolean = false,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: FilesFailure? = null,
    val detailItem: FileItemDto? = null,
    val detailText: String? = null,
    val detailTextTruncated: Boolean = false,
    val detailFailure: FilesFailure? = null,
    val detailLoading: Boolean = false,
    val storageDialogOpen: Boolean = false,
    val storageProviderId: String? = null,
    val storageByProviderId: Map<String, FilesStorageSourceState> = emptyMap(),
) {
    val currentFolderId: String? get() = path.lastOrNull()?.folderId
    val currentFolderPath: String get() = path.lastOrNull()?.path ?: "/"
    val currentSource: FilesSourceState?
        get() = sources.firstOrNull { it.provider.id == selectedProviderId }
    val currentPage: FilesPageState?
        get() = currentSource?.pageFor(currentFolderPath, currentFolderId)
    val currentItems: List<FileItemDto>
        get() = if (submittedQuery.isNotBlank()) searchItems else currentPage?.items ?: emptyList()
    val currentFailure: FilesFailure?
        get() = if (submittedQuery.isNotBlank()) searchFailure else currentPage?.failure ?: error
    val hasLoadedCurrent: Boolean
        get() = if (submittedQuery.isNotBlank()) !searching else currentPage?.hasLoaded == true
    val isEmptyFolder: Boolean
        get() = submittedQuery.isBlank() &&
            currentPage?.isEmptyFolder == true
    val canLoadMore: Boolean
        get() = submittedQuery.isBlank() && (currentPage?.canLoadMore == true)

    fun withSourcePage(providerId: String, page: FilesPageState): FilesUiState =
        copy(sources = sources.map { source ->
            if (source.provider.id == providerId) source.withPage(page).copy(failure = null) else source
        })

    fun withSourceFailure(providerId: String, failure: FilesFailure): FilesUiState =
        copy(sources = sources.map { source ->
            if (source.provider.id == providerId) {
                source.withPage(
                    source.page.copy(failure = failure, loading = false, loadingMore = false),
                ).copy(failure = failure)
            } else source
        })
}
