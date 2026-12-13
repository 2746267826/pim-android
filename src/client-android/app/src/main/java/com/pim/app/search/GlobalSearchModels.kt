package com.pim.app.search

import com.pim.core.contract.SearchGroupFailure
import com.pim.core.contract.SearchResult

enum class GlobalSearchScope(val wireValue: String, val label: String) {
    All("all", "全部"),
    Note("note", "笔记"),
    Task("task", "任务"),
    Event("event", "日程");

    companion object {
        fun fromWire(value: String?): GlobalSearchScope? =
            entries.firstOrNull { it.wireValue == value }
    }
}

enum class GlobalSearchMatch(val wireValue: String, val label: String) {
    All("all", "全部包含"),
    Any("any", "任一包含"),
}

enum class GlobalSearchSort(val wireValue: String, val label: String) {
    Relevance("relevance", "相关程度"),
    RecentEdited("recent_edited", "最近编辑"),
    RecentCreated("recent_created", "最近创建"),
}

data class GlobalSearchConditions(
    val query: String,
    val scope: GlobalSearchScope = GlobalSearchScope.All,
    val match: GlobalSearchMatch = GlobalSearchMatch.All,
    val sort: GlobalSearchSort = GlobalSearchSort.Relevance,
) {
    init {
        require(query.isNotBlank()) { "搜索关键词不能为空" }
        require(query.length <= MAX_QUERY_LENGTH) { "搜索关键词最多 $MAX_QUERY_LENGTH 个字符" }
    }

    companion object {
        const val MAX_QUERY_LENGTH = 200
    }
}

data class GlobalSearchRequest(
    val conditions: GlobalSearchConditions,
    val page: Int,
    val pageSize: Int,
    val resultSetRevision: String? = null,
) {
    init {
        require(page >= 1) { "page 必须大于等于 1" }
        require(pageSize in 1..MAX_PAGE_SIZE) { "pageSize 必须在 1 到 $MAX_PAGE_SIZE 之间" }
        require(resultSetRevision == null || page > 1) { "第一页不接受 resultSetRevision" }
        require(resultSetRevision == null || RESULT_SET_REVISION.matches(resultSetRevision)) {
            "resultSetRevision 必须是 64 位十六进制"
        }
    }

    companion object {
        const val MAX_PAGE_SIZE = 100
        val RESULT_SET_REVISION = Regex("^[0-9a-fA-F]{64}$")
    }
}

data class GlobalSearchGroup(
    val domain: String,
    val label: String,
    val totalCount: Int,
    val items: List<SearchResult>,
    val failure: SearchGroupFailure? = null,
)

data class GlobalSearchPage(
    val conditions: GlobalSearchConditions,
    val page: Int,
    val pageSize: Int,
    val totalCount: Int,
    val totalPages: Int,
    val resultSetRevision: String?,
    val groups: List<GlobalSearchGroup>,
    val items: List<SearchResult>,
)

data class GlobalSearchFailure(
    val message: String,
    val code: String? = null,
    val correlationId: String? = null,
    val retryable: Boolean = true,
    val httpStatus: Int? = null,
    val network: Boolean = false,
    val diagnosticId: String? = null,
    val staleRevision: Boolean = false,
)

class GlobalSearchRequestException(
    val failure: GlobalSearchFailure,
    cause: Throwable? = null,
) : Exception(failure.message, cause)

class GlobalSearchSessionChangedException :
    Exception("账号或服务器已切换，已停止旧搜索请求")

class InvalidGlobalSearchResponseException(message: String) : Exception(message)

data class GlobalSearchGroupState(
    val domain: String,
    val label: String,
    val totalCount: Int = 0,
    val items: List<SearchResult> = emptyList(),
    val failure: SearchGroupFailure? = null,
) {
    val hasFailure: Boolean get() = failure != null
}

data class GlobalSearchPageState(
    val conditions: GlobalSearchConditions? = null,
    val groups: List<GlobalSearchGroupState> = emptyList(),
    val items: List<SearchResult> = emptyList(),
    val totalCount: Int = 0,
    val page: Int = 0,
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    val totalPages: Int = 0,
    val resultSetRevision: String? = null,
    val revisionReset: String? = null,
) {
    val hasDomainFailure: Boolean get() = groups.any { it.hasFailure }
    val canLoadMore: Boolean
        get() = conditions != null &&
            resultSetRevision != null &&
            page in 1 until totalPages &&
            !hasDomainFailure

    companion object {
        const val DEFAULT_PAGE_SIZE = 20
    }
}

data class GlobalSearchUiState(
    val query: String = "",
    val scope: GlobalSearchScope = GlobalSearchScope.All,
    val match: GlobalSearchMatch = GlobalSearchMatch.All,
    val sort: GlobalSearchSort = GlobalSearchSort.Relevance,
    val submittedQuery: String = "",
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val loadingDomains: Set<String> = emptySet(),
    val hasSearched: Boolean = false,
    val groups: List<GlobalSearchGroupState> = emptyList(),
    val items: List<SearchResult> = emptyList(),
    val totalCount: Int = 0,
    val page: Int = 0,
    val pageSize: Int = GlobalSearchPageState.DEFAULT_PAGE_SIZE,
    val totalPages: Int = 0,
    val resultSetRevision: String? = null,
    val canLoadMore: Boolean = false,
    val error: GlobalSearchFailure? = null,
    val pageError: GlobalSearchFailure? = null,
    val revisionReset: String? = null,
    val sessionChanged: Boolean = false,
) {
    val hasDomainFailure: Boolean get() = groups.any { it.hasFailure }
    val isEmpty: Boolean
        get() = hasSearched && !loading && groups.all { it.items.isEmpty() && !it.hasFailure }
}

enum class GlobalSearchDomain(val wireValue: String, val label: String) {
    Note("note", "笔记"),
    Task("task", "任务"),
    Event("event", "日程");

    companion object {
        val ordered = listOf(Note, Task, Event)
        fun fromWire(value: String?): GlobalSearchDomain? =
            entries.firstOrNull { it.wireValue == value }

        fun scopeFor(value: String?): GlobalSearchScope? = when (fromWire(value)) {
            Note -> GlobalSearchScope.Note
            Task -> GlobalSearchScope.Task
            Event -> GlobalSearchScope.Event
            null -> null
        }
    }
}

internal fun SearchResult.stableKey(): String = buildString {
    append(domainOrDefault())
    append('|')
    append(id)
    eventOccurrence?.recurrenceId?.takeIf(String::isNotBlank)?.let {
        append('|')
        append(it)
    }
}

internal fun SearchResult.domainOrDefault(): String =
    domain?.takeIf(String::isNotBlank) ?: moduleName

internal fun globalSearchFieldLabel(field: String?): String = when (field) {
    "title" -> "标题"
    "body" -> "正文"
    "transcript" -> "转写"
    "summary" -> "总结"
    "overview" -> "概览"
    "tags" -> "标签"
    "description" -> "描述"
    "checklist" -> "清单"
    "taskBook" -> "任务本"
    "due" -> "截止时间"
    "schedule" -> "安排"
    "location" -> "地点"
    "participants" -> "参与人"
    "meetingLink" -> "会议链接"
    "recurrence" -> "重复日程"
    else -> "命中"
}
