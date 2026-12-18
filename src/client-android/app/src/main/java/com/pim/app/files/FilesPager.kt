package com.pim.app.files

import com.pim.core.contract.FileItemDto

/**
 * Paging state machine for one (provider, folder) window.
 *
 * First-page success replaces the window; continuation appends with
 * de-duplication by id. A 409 resets to the first page. Failed requests keep
 * the last successful window and record the page that must be retried.
 */
internal class FilesPager(
    private val loader: FilesLoader,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
) {
    /** Loads [page] for ([providerId], [folderPath], [folderId]) and retains same-window content on failure. */
    suspend fun load(
        providerId: String?,
        folderPath: String,
        folderId: String?,
        page: Int,
        current: FilesPageState,
    ): FilesPageState {
        require(page >= 1) { "page 必须大于等于 1" }
        val existing = if (
            current.providerId == providerId &&
            current.folderPath == folderPath &&
            current.folderId == folderId
        ) {
            current
        } else {
            FilesPageState(providerId = providerId, folderId = folderId, folderPath = folderPath)
        }
        return try {
            val loaded = loader.list(providerId, folderPath, folderId, page, pageSize)
            val merged = if (page == 1) {
                loaded.items
            } else {
                dedupeItems(existing.items + loaded.items)
            }
            FilesPageState(
                providerId = providerId,
                folderId = folderId,
                folderPath = folderPath,
                items = merged,
                page = loaded.page,
                pageSize = loaded.pageSize,
                totalCount = loaded.totalCount,
                totalPages = loaded.totalPages,
                failure = null,
                failedPage = null,
                loading = false,
                loadingMore = false,
            )
        } catch (error: FilesRequestException) {
            val failure = error.failure
            if (failure.httpStatus == 409 && page > 1) {
                return load(providerId, folderPath, folderId, 1, existing)
            }
            existing.copy(
                providerId = providerId,
                folderId = folderId,
                folderPath = folderPath,
                failure = failure,
                failedPage = page,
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
