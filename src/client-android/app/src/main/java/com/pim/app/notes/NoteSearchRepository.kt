package com.pim.app.notes

import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.core.auth.TokenManager
import com.pim.core.contract.SearchFieldLocation
import com.pim.core.contract.SearchResult
import com.pim.core.network.ApiClientProvider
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import retrofit2.HttpException

data class BoundNoteSearchTarget(val binding: BoundUploadSession, val generation: Long)

private class InvalidSearchResponseException(message: String) : Exception(message)

/**
 * Reads the server-owned full-text search contract. Matching, scope, ordering and paging
 * stay on the API; this repository only binds the query to one account/server snapshot
 * and maps the returned field locations for navigation.
 */
@Singleton
class NoteSearchRepository @Inject constructor(
    private val clients: ApiClientProvider,
    private val sessions: TokenManager,
    private val settings: ServerSettingsStore,
    private val logs: StructuredLogRepository,
) {
    val sessionIdentityChanges = sessions.sessionIdentityChanges

    fun target(): BoundNoteSearchTarget? = runCatching {
        val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
        var result: BoundNoteSearchTarget? = null
        settings.commitSessionIfCurrentServer(origin) {
            val before = sessions.sessionIdentityGeneration()
            val session = sessions.snapshot()
            val after = sessions.sessionIdentityGeneration()
            val ownerId = session.ownerId
            if (before != after || session.tokens == null || session.serverIdentity != origin || ownerId == null) false
            else {
                result = BoundNoteSearchTarget(BoundUploadSession(origin, ownerId), after)
                true
            }
        }
        result
    }.getOrNull()

    suspend fun search(
        query: String,
        match: NoteSearchMatch,
        sort: NoteSearchSort,
        page: Int,
        expected: BoundNoteSearchTarget,
        pageSize: Int = PAGE_SIZE,
        retryOf: String? = null,
        scopes: Set<NoteSearchScope> = NoteSearchScope.entries.toSet(),
        resultSetRevision: String? = null,
    ): NoteSearchPage = withContext(Dispatchers.IO) {
        val normalized = query.trim()
        require(normalized.isNotEmpty()) { "请输入搜索关键词" }
        require(page >= 1 && pageSize in 1..MAX_PAGE_SIZE) { "搜索分页参数无效" }
        require(resultSetRevision == null || page > 1) { "第一页不能携带结果版本" }
        require(resultSetRevision == null || SEARCH_REVISION.matches(resultSetRevision)) {
            "结果版本必须是 64 位十六进制"
        }
        checkCurrent(expected)
        try {
            val noteFields = noteSearchFields(scopes)
            val response = clients.noteSearchApiService(expected.binding).search(
                query = normalized,
                scope = "note",
                match = match.wireValue,
                sort = sort.wireValue,
                page = page,
                pageSize = pageSize,
                noteFields = noteFields,
                resultSetRevision = resultSetRevision,
            )
            checkCurrent(expected)
            if (response.code != 0) {
                throw NoteSearchRequestException(NoteSearchFailure(
                    message = response.message.ifBlank { "搜索服务返回业务错误" },
                    code = response.code.toString(),
                    retryable = false,
                ))
            }
            val data = response.data ?: throw InvalidSearchResponseException("搜索响应缺少结果")
            if (data.noteFields != noteFields) {
                throw InvalidSearchResponseException("搜索响应中的笔记搜索范围与请求不一致")
            }
            if (data.query != normalized
                || data.scope != "note"
                || data.match != match.wireValue
                || data.sort != sort.wireValue
                || data.page != page
                || data.pageSize != pageSize
                || data.totalCount < 0
                || data.totalPages < 0) {
                throw InvalidSearchResponseException("搜索响应与请求条件不一致")
            }
            val group = data.groups.singleOrNull { it.domain == "note" }
                ?: throw InvalidSearchResponseException("搜索响应缺少笔记领域")
            group.failure?.let { failure ->
                throw NoteSearchRequestException(NoteSearchFailure(
                    message = failure.message,
                    code = failure.code,
                    correlationId = failure.correlationId,
                    retryable = failure.retryable,
                ))
            }
            if (group.totalCount != data.totalCount
                || group.totalCount < 0
                || group.items.map { it.id } != data.items.map { it.id }) {
                throw InvalidSearchResponseException("搜索响应中的笔记分页信息不一致")
            }
            val expectedPages = if (data.totalCount == 0) 0
                else (data.totalCount + data.pageSize - 1) / data.pageSize
            if (data.totalPages != expectedPages) {
                throw InvalidSearchResponseException("搜索响应中的总页数无效")
            }
            val revision = data.resultSetRevision
            if (revision == null || !SEARCH_REVISION.matches(revision)) {
                throw InvalidSearchResponseException("搜索响应缺少有效的结果版本")
            }
            if (resultSetRevision != null && !resultSetRevision.equals(revision, ignoreCase = true)) {
                throw InvalidSearchResponseException("搜索响应的结果版本与请求不一致")
            }
            val hits = group.items.map(::toHit)
            val result = NoteSearchPage(
                items = hits,
                totalCount = group.totalCount,
                page = data.page,
                pageSize = data.pageSize,
                totalPages = data.totalPages,
                resultSetRevision = revision,
            )
            if (retryOf != null) {
                logs.info(SEARCH_RETRY_LOG, "笔记搜索重试成功", mapOf("retryOf" to retryOf, "page" to page))
            }
            result
        } catch (error: Exception) {
            when (error) {
                is CancellationException, is NoteSearchSessionChangedException -> throw error
                is UploadSessionChangedException -> throw NoteSearchSessionChangedException()
            }
            checkCurrent(expected)
            val (reason, failure) = when (error) {
                is NoteSearchRequestException -> "business" to error.failure
                is InvalidSearchResponseException -> "invalid_response" to
                    NoteSearchFailure(error.message ?: "搜索响应格式无效")
                is HttpException -> "http" to httpFailure(error)
                is SocketTimeoutException -> "timeout" to
                    NoteSearchFailure("查询超时，未收到服务器响应", network = true)
                is SerializationException -> "parse" to NoteSearchFailure("搜索响应无法解析，请重试")
                is IOException -> "connection" to
                    NoteSearchFailure("未连接到服务器或连接中断", network = true)
                else -> "client" to NoteSearchFailure("全文搜索失败，请重试")
            }
            recordFailure(failure, reason, page, retryOf)
        }
    }

    private suspend fun recordFailure(
        failure: NoteSearchFailure,
        reason: String,
        page: Int,
        retryOf: String?,
    ): Nothing {
        val diagnosticId = UUID.randomUUID().toString()
        val correlationId = failure.correlationId?.takeIf(SERVER_CORRELATION_ID::matches)
        val code = failure.code?.takeIf { it.toIntOrNull() != null }
        logs.warn(SEARCH_FAILURE_LOG, "笔记搜索请求失败", mapOf(
            "diagnosticId" to diagnosticId,
            "phase" to if (page == 1) "first_page" else "next_page",
            "page" to page,
            "reason" to reason,
            "errorCode" to code,
            "httpStatus" to failure.httpStatus,
            "correlationId" to correlationId,
            "retryable" to failure.retryable,
            "retryOf" to retryOf,
        ))
        throw NoteSearchRequestException(failure.copy(
            code = code,
            correlationId = correlationId,
            diagnosticId = diagnosticId,
        ))
    }

    private fun toHit(item: SearchResult): NoteSearchHit {
        if (item.domain != "note" || !validNoteId(item.id)) {
            throw InvalidSearchResponseException("搜索响应包含无效笔记身份")
        }
        val locations = item.fieldLocations.orEmpty()
        if (locations.any { location ->
                val index = location.index
                index != null && index <= 0
            }) {
            throw InvalidSearchResponseException("搜索响应包含无效命中位置")
        }
        val primary = preferredField(locations)
        return NoteSearchHit(
            noteId = item.id,
            title = item.title.ifBlank { "未命名笔记" },
            snippet = item.snippet,
            fields = locations.map {
                NoteSearchField(field = it.field, label = it.label, index = it.index)
            },
            field = primary?.field,
            index = primary?.index,
            updatedAt = item.updatedAt,
            folderPath = item.folderPath.orEmpty(),
            isPinned = item.isPinned == true,
            isFavorite = item.isFavorite == true,
        )
    }

    private fun preferredField(locations: List<SearchFieldLocation>): SearchFieldLocation? {
        for (field in FIELD_PRIORITY) {
            locations.firstOrNull { it.field == field }?.let { return it }
        }
        return locations.firstOrNull()
    }

    private fun httpFailure(error: HttpException): NoteSearchFailure {
        val status = error.code()
        val staleRevision = status == 409
        val correlationId = error.response()?.headers()?.get("X-Correlation-Id")
        val message = when {
            staleRevision -> "搜索结果已更新，请从第一页重新搜索"
            status == 401 || status == 403 -> "登录已失效或当前账号无权搜索"
            status == 408 || status == 504 -> "搜索服务响应超时（$status）"
            status == 503 -> "服务暂不可用（503）"
            else -> "搜索服务请求失败（$status）"
        }
        return NoteSearchFailure(
            message = message,
            code = if (staleRevision) "40901" else null,
            correlationId = correlationId,
            retryable = status !in setOf(401, 403),
            httpStatus = status,
        )
    }

    private fun checkCurrent(expected: BoundNoteSearchTarget) {
        if (target() != expected) throw NoteSearchSessionChangedException()
    }

    companion object {
        const val PAGE_SIZE = 20
        internal const val SEARCH_FAILURE_LOG = "notes.search.failure"
        internal const val SEARCH_RETRY_LOG = "notes.search.retry"
        private const val MAX_PAGE_SIZE = 50
        private val SERVER_CORRELATION_ID = Regex("[0-9a-fA-F]{32}")
        private val SEARCH_REVISION = Regex("[0-9a-fA-F]{64}")
        // Same primary preference as the Web client: title first, then the
        // original body. Tags must not steal a body hit just because the server
        // also matched a tag on the same note.
        private val FIELD_PRIORITY = listOf(
            "title", "body", "summary", "overview",
            "record", "analysis", "transcript", "image", "handwriting", "tags",
        )
    }
}
