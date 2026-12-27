package com.pim.app.notes

import com.pim.core.contract.NativeNoteFolderPathSegmentDto

enum class NoteSearchMatch(val wireValue: String, val label: String) {
    All("all", "全部包含"),
    Any("any", "任一包含"),
}

enum class NoteSearchSort(val wireValue: String, val label: String) {
    Relevance("relevance", "相关程度"),
    RecentEdited("recent_edited", "最近编辑"),
    RecentCreated("recent_created", "最近创建"),
}

enum class NoteSearchScope(val wireValue: String, val label: String) {
    Title("title", "标题"),
    Body("body", "正文"),
    Transcript("transcript", "转写"),
    Summary("summary", "总结"),
    Overview("overview", "概览"),
    Tags("tags", "标签"),
}

internal fun noteSearchFields(scopes: Set<NoteSearchScope>): String = NoteSearchScope.entries
    .filter(scopes::contains)
    .joinToString(",") { it.wireValue }

enum class NoteSearchSyncState { None, Syncing, Synced, Conflict }

enum class NoteSearchLocalField(val wireValue: String, val label: String) {
    Title("title", "标题"),
    Body("body", "正文"),
}

internal val DefaultNoteSearchLocalFields = setOf(NoteSearchLocalField.Title, NoteSearchLocalField.Body)

data class NoteSearchField(
    val field: String,
    val label: String,
    val index: Int? = null,
)

data class NoteSearchHit(
    val noteId: String,
    val title: String,
    val snippet: String,
    val fields: List<NoteSearchField>,
    val field: String?,
    val index: Int?,
    val updatedAt: String?,
    val folderPath: List<NativeNoteFolderPathSegmentDto> = emptyList(),
    val isPinned: Boolean = false,
    val isFavorite: Boolean = false,
    val syncState: NoteSearchSyncState = NoteSearchSyncState.None,
    val localCache: Boolean = false,
)

data class NoteSearchFailure(
    val message: String,
    val code: String? = null,
    val correlationId: String? = null,
    val retryable: Boolean = true,
    val httpStatus: Int? = null,
    val diagnosticId: String? = null,
    val network: Boolean = false,
) {
    val restartFromFirstPage: Boolean get() = httpStatus == 409 && code == "40901"
}

data class NoteSearchPage(
    val items: List<NoteSearchHit>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int,
    val totalPages: Int,
    val resultSetRevision: String? = null,
    /** Server total before local pending-edit overlay; keeps continuation independent of filtering. */
    val serverTotalCount: Int = totalCount,
    /** Change to the displayed unique count introduced by this page's local overlay. */
    val localCountDelta: Int = 0,
)

data class NoteSearchReturnFocus(val noteId: String?)

data class NoteSearchUiState(
    val visible: Boolean = false,
    val query: String = "",
    val match: NoteSearchMatch = NoteSearchMatch.All,
    val sort: NoteSearchSort = NoteSearchSort.Relevance,
    val scopes: Set<NoteSearchScope> = NoteSearchScope.entries.toSet(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val hasSearched: Boolean = false,
    val items: List<NoteSearchHit> = emptyList(),
    val totalCount: Int = 0,
    val page: Int = 0,
    val totalPages: Int = 0,
    val resultSetRevision: String? = null,
    val error: NoteSearchFailure? = null,
    val retryPage: Int? = null,
    val offline: Boolean = false,
    val cacheOnly: Boolean = false,
    val localFields: Set<NoteSearchLocalField> = setOf(NoteSearchLocalField.Title, NoteSearchLocalField.Body),
    val localCountDelta: Int = 0,
    val sessionGeneration: Long = 0,
    val returnFocus: NoteSearchReturnFocus? = null,
) {
    val hasMore: Boolean get() = page > 0 && page < totalPages
}

internal fun mergeNoteSearchHits(
    existing: List<NoteSearchHit>,
    incoming: List<NoteSearchHit>,
): List<NoteSearchHit> = (existing + incoming).distinctBy { it.noteId }

data class NativeNoteSearchTarget(
    val noteId: String,
    val query: String,
    val field: String?,
    val index: Int?,
)

class NoteSearchSessionChangedException :
    Exception("账号或服务器已切换，已停止旧搜索请求")

class NoteSearchRequestException(val failure: NoteSearchFailure) : Exception(failure.message)

fun noteSearchFieldLabel(field: String?): String = when (field) {
    "title" -> "标题"
    "body" -> "正文"
    "summary" -> "总结"
    "overview" -> "概览"
    "tags" -> "标签"
    "record" -> "完整记录"
    "analysis" -> "独立分析"
    "transcript" -> "转写"
    "image" -> "图片文字"
    "handwriting" -> "手写文字"
    else -> "笔记"
}
