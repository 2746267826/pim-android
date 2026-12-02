package com.pim.app.notes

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
import javax.inject.Inject
import javax.inject.Singleton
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
) {
    /** Test seam for the narrow window between IO validation and the main-thread publish. */
    internal var afterResponseValidatedForTests: (() -> Unit)? = null

    fun currentTarget(): BoundUploadSession? = target()?.binding
    fun currentSearchTarget(): BoundNoteSearchTarget? = target()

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
        expected: BoundNoteSearchTarget,
        query: String,
        match: NoteSearchMatch,
        sort: NoteSearchSort,
        page: Int,
        pageSize: Int = PAGE_SIZE,
    ): NoteSearchPage = withContext(Dispatchers.IO) {
        val normalized = query.trim()
        require(normalized.isNotEmpty()) { "请输入搜索关键词" }
        require(page >= 1 && pageSize in 1..MAX_PAGE_SIZE) { "搜索分页参数无效" }
        checkCurrent(expected)
        try {
            val response = clients.noteSearchApiService(expected.binding).search(
                query = normalized,
                scope = "note",
                match = match.wireValue,
                sort = sort.wireValue,
                page = page,
                pageSize = pageSize,
            )
            checkCurrent(expected)
            if (response.code != 0) {
                throw NoteSearchRequestException(NoteSearchFailure(
                    message = response.message.ifBlank { "搜索服务返回业务错误" },
                    code = response.code.toString(),
                    retryable = false,
                ))
            }
            val data = response.data ?: throw IOException("搜索响应缺少结果")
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
            val hits = group.items.map(::toHit)
            checkCurrent(expected)
            afterResponseValidatedForTests?.invoke()
            NoteSearchPage(
                items = hits,
                totalCount = group.totalCount,
                page = data.page,
                pageSize = data.pageSize,
                totalPages = data.totalPages,
                target = expected,
            )
        } catch (error: NoteSearchRequestException) {
            throw error
        } catch (error: NoteSearchSessionChangedException) {
            throw error
        } catch (error: InvalidSearchResponseException) {
            checkCurrent(expected)
            throw NoteSearchRequestException(NoteSearchFailure(
                message = error.message ?: "搜索响应格式无效",
                retryable = true,
            ))
        } catch (error: UploadSessionChangedException) {
            throw NoteSearchSessionChangedException()
        } catch (error: HttpException) {
            checkCurrent(expected)
            throw NoteSearchRequestException(httpFailure(error))
        } catch (error: SocketTimeoutException) {
            checkCurrent(expected)
            throw NoteSearchRequestException(NoteSearchFailure(
                message = "查询超时，未收到服务器响应",
                retryable = true,
            ))
        } catch (error: SerializationException) {
            checkCurrent(expected)
            throw NoteSearchRequestException(NoteSearchFailure(
                message = "搜索响应无法解析，请重试",
                retryable = true,
            ))
        } catch (error: IOException) {
            checkCurrent(expected)
            throw NoteSearchRequestException(NoteSearchFailure(
                message = "未连接到服务器或连接中断",
                retryable = true,
            ))
        }
    }

    private fun toHit(item: SearchResult): NoteSearchHit {
        if (item.domain != "note" || !validNoteId(item.id)) {
            throw InvalidSearchResponseException("搜索响应包含无效笔记身份")
        }
        val locations = item.fieldLocations.orEmpty()
        if (locations.any { location -> !validFieldLocation(location) }) {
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
        )
    }

    /**
     * The server owns the location model. API-built transcript hits are zero-based
     * (a successful transcription can legitimately point at index 0), while the
     * editable body and its derived prose stay one-based. Unknown prose fields keep
     * the strict one-based default instead of being silently accepted.
     */
    private fun validFieldLocation(location: SearchFieldLocation): Boolean {
        val index = location.index ?: return true
        return when (location.field) {
            "transcript" -> index >= 0
            "title", "tags" -> index >= 0
            else -> index > 0
        }
    }

    private fun preferredField(locations: List<SearchFieldLocation>): SearchFieldLocation? {
        for (field in FIELD_PRIORITY) {
            locations.firstOrNull { it.field == field }?.let { return it }
        }
        return locations.firstOrNull()
    }

    private fun httpFailure(error: HttpException): NoteSearchFailure {
        val status = error.code()
        val correlationId = error.response()?.headers()?.get("X-Correlation-Id")
        val message = when (status) {
            401, 403 -> "登录已失效或当前账号无权搜索"
            408, 504 -> "查询超时，未收到服务器响应"
            503 -> "服务暂不可用（503）"
            else -> "搜索服务请求失败（$status）"
        }
        return NoteSearchFailure(
            message = message,
            correlationId = correlationId,
            retryable = status !in setOf(401, 403),
        )
    }

    private fun checkCurrent(expected: BoundNoteSearchTarget) {
        if (target() != expected) throw NoteSearchSessionChangedException()
    }

    companion object {
        const val PAGE_SIZE = 20
        private const val MAX_PAGE_SIZE = 50
        private val FIELD_PRIORITY = listOf(
            "title", "tags", "body", "summary", "overview",
            "record", "analysis", "transcript", "image", "handwriting",
        )
    }
}
