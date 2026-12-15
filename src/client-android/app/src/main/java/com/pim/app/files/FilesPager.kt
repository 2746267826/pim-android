package com.pim.app.files

import com.pim.core.contract.FileItemDto

/**
 * Paging state machine for one (provider, folder) window.
 *
 * First page replaces the window; continuation appends with de-duplication
 * by id. A 409 resets to the first page (the caller re-issues page 1). A
 * failed page keeps every already-loaded item and retries only that page —
 * and, at source level, only the failed source (see [FilesViewModel]).
 */
internal class FilesPager(
    private val loader: FilesLoader,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
) {
    /** Loads [page] for ([providerId], [folderId]); [current] keeps loaded items on failure/continuation. */
    suspend fun load(
        providerId: String?,
        folderId: String?,
        page: Int,
        current: FilesPageState,
    ): FilesPageState {
        require(page >= 1) { "page 必须大于等于 1" }
        return try {
            val loaded = loader.list(providerId, folderId, page, pageSize)
            val merged = if (page == 1) {
                loaded.items
            } else {
                dedupeItems(current.items + loaded.items)
            }
            FilesPageState(
                providerId = providerId,
                folderId = folderId,
                items = merged,
                page = loaded.page,
                pageSize = loaded.pageSize,
                totalCount = loaded.totalCount,
                totalPages = loaded.totalPages,
                failure = null,
                loading = false,
                loadingMore = false,
            )
        } catch (error: FilesRequestException) {
            val failure = error.failure
            if (failure.httpStatus == 409 && page > 1) {
                // Stale continuation: restart from page 1, keeping nothing stale.
                return load(providerId, folderId, 1, FilesPageState(providerId = providerId, folderId = folderId))
            }
            current.copy(
                providerId = providerId,
                folderId = folderId,
                failure = failure,
                loading = false,
                loadingMore = false,
            )
        }
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 20
    }
}

/** One unreadable item stays behind its own marker; siblings are untouched. */
data class FilesItemRowState(
    val item: FileItemDto,
    val readable: Boolean = true,
    val failure: FilesFailure? = null,
)
