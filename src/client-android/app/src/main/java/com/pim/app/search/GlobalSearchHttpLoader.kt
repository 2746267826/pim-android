package com.pim.app.search

import com.pim.core.contract.GlobalSearchResult
import com.pim.core.contract.StringApiResponse
import com.pim.core.network.UploadSessionChangedException
import com.pim.core.network.WorkspaceApi
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import retrofit2.HttpException

internal fun interface GlobalSearchLoader {
    suspend fun load(request: GlobalSearchRequest): GlobalSearchPage
}

/**
 * The loader owns HTTP, contract-shape validation and the mapping from transport
 * failures to one user-visible failure. Paging and revision resets live in
 * [GlobalSearchPager], so both can be tested without an Activity.
 */
internal class GlobalSearchHttpLoader(
    private val api: WorkspaceApi,
    private val json: Json,
    private val checkCurrent: () -> Unit = {},
) : GlobalSearchLoader {

    override suspend fun load(request: GlobalSearchRequest): GlobalSearchPage {
        checkCurrent()
        try {
            val response = api.search(
                query = request.conditions.query,
                type = null,
                scope = request.conditions.scope.wireValue,
                match = request.conditions.match.wireValue,
                sort = request.conditions.sort.wireValue,
                page = request.page,
                pageSize = request.pageSize,
                noteFields = null,
                resultSetRevision = request.resultSetRevision,
            )
            checkCurrent()
            if (response.code != 0) {
                throw GlobalSearchRequestException(GlobalSearchFailure(
                    message = response.message.ifBlank { "搜索服务返回业务错误" },
                    code = response.code.toString(),
                    retryable = false,
                ))
            }
            val data = response.data ?: throw InvalidGlobalSearchResponseException("搜索响应缺少结果")
            return validate(request, data)
        } catch (error: Exception) {
            when (error) {
                is CancellationException,
                is GlobalSearchSessionChangedException,
                is GlobalSearchRequestException -> throw error
                is UploadSessionChangedException -> throw GlobalSearchSessionChangedException()
                is HttpException -> throw GlobalSearchRequestException(httpFailure(request, error), error)
                is SocketTimeoutException -> throw GlobalSearchRequestException(
                    GlobalSearchFailure(
                        message = "查询超时，未收到服务器响应",
                        network = true,
                        retryable = true,
                    ),
                    error,
                )
                is SerializationException -> throw GlobalSearchRequestException(
                    GlobalSearchFailure(
                        message = "搜索响应无法解析，请重试",
                        retryable = true,
                    ),
                    error,
                )
                is IOException -> throw GlobalSearchRequestException(
                    GlobalSearchFailure(
                        message = "未连接到服务器或连接中断",
                        network = true,
                        retryable = true,
                    ),
                    error,
                )
                is InvalidGlobalSearchResponseException -> throw GlobalSearchRequestException(
                    GlobalSearchFailure(
                        message = error.message ?: "搜索响应格式无效",
                        retryable = true,
                    ),
                    error,
                )
                else -> throw GlobalSearchRequestException(
                    GlobalSearchFailure(
                        message = "全局搜索失败，请重试",
                        retryable = true,
                    ),
                    error,
                )
            }
        }
    }

    private fun validate(
        request: GlobalSearchRequest,
        data: GlobalSearchResult,
    ): GlobalSearchPage {
        val expectedScope = request.conditions.scope.wireValue
        val expectedDomains = expectedDomains(request.conditions.scope)
        val invalid = { message: String -> InvalidGlobalSearchResponseException(message) }

        if (data.query != request.conditions.query) throw invalid("搜索响应与请求关键词不一致")
        if (data.scope != expectedScope) throw invalid("搜索响应与请求范围不一致")
        if (data.match != request.conditions.match.wireValue) throw invalid("搜索响应与请求匹配方式不一致")
        if (data.sort != request.conditions.sort.wireValue) throw invalid("搜索响应与请求排序不一致")
        if (data.page != request.page) throw invalid("搜索响应页码与请求不一致")
        if (data.pageSize != request.pageSize) throw invalid("搜索响应页大小与请求不一致")
        if (data.totalCount < 0) throw invalid("搜索响应总数为负数")
        val expectedPages = if (data.totalCount == 0) {
            0
        } else {
            (data.totalCount + data.pageSize - 1) / data.pageSize
        }
        if (data.totalPages != expectedPages) throw invalid("搜索响应总页数无效")

        val groups = data.groups
        if (groups.map { it.domain }.sorted() != expectedDomains.sorted()) {
            throw invalid("搜索响应缺少请求范围内的领域分组")
        }
        if (groups.map { it.domain }.distinct().size != groups.size) {
            throw invalid("搜索响应包含重复的领域分组")
        }
        groups.forEach { group ->
            if (group.label.isBlank()) throw invalid("搜索响应领域分组缺少标题")
            if (group.totalCount < 0) throw invalid("搜索响应领域总数为负数")
            if (group.totalCount < group.items.size) throw invalid("搜索响应领域总数小于当前页结果数")
            if (group.failure != null && group.items.isNotEmpty()) {
                throw invalid("失败领域不应携带结果")
            }
            group.items.forEach { item ->
                if (item.domainOrDefault() != group.domain) {
                    throw invalid("搜索结果出现在错误的领域分组中")
                }
            }
        }
        if (groups.sumOf { it.totalCount } != data.totalCount) {
            throw invalid("搜索响应领域总数与总结果数不一致")
        }

        val groupItems = groups.flatMap { it.items }
        val itemKeys = data.items.map { it.stableKey() }
        val groupKeys = groupItems.map { it.stableKey() }
        if (itemKeys.size != itemKeys.distinct().size) throw invalid("搜索响应当前页包含重复结果")
        if (itemKeys.toSet() != groupKeys.toSet()) {
            throw invalid("搜索响应结果与领域分组不一致")
        }

        val hasFailure = groups.any { it.failure != null }
        val revision = data.resultSetRevision?.takeIf(String::isNotBlank)
        if (revision != null && !GlobalSearchRequest.RESULT_SET_REVISION.matches(revision)) {
            throw invalid("搜索响应结果集版本不是 64 位十六进制")
        }
        if (request.page > 1 && !hasFailure) {
            val requestedRevision = request.resultSetRevision
            if (revision == null || revision != requestedRevision) {
                throw GlobalSearchRequestException(staleRevisionFailure(request.conditions.scope))
            }
        }
        if (hasFailure && revision != null) {
            throw invalid("部分领域失败时不应返回结果集版本")
        }
        val revisionRequired = when (request.conditions.scope) {
            GlobalSearchScope.All, GlobalSearchScope.Note -> true
            GlobalSearchScope.Task, GlobalSearchScope.Event -> false
        }
        if (!hasFailure && revision == null && revisionRequired) {
            throw invalid("搜索响应缺少结果集版本")
        }

        return GlobalSearchPage(
            conditions = request.conditions,
            page = data.page,
            pageSize = data.pageSize,
            totalCount = data.totalCount,
            totalPages = data.totalPages,
            resultSetRevision = revision,
            groups = groups.map { group ->
                GlobalSearchGroup(
                    domain = group.domain,
                    label = group.label,
                    totalCount = group.totalCount,
                    items = group.items,
                    failure = group.failure,
                )
            },
            items = data.items,
        )
    }

    private fun httpFailure(
        request: GlobalSearchRequest,
        error: HttpException,
    ): GlobalSearchFailure {
        val status = error.code()
        val response = error.response()
        val body = runCatching { response?.errorBody()?.string() }.getOrNull()
        val parsed = body?.takeIf(String::isNotBlank)?.let { value ->
            runCatching { json.decodeFromString<StringApiResponse>(value) }.getOrNull()
        }
        val code = parsed?.code?.toString()
        val correlationId = response?.headers()?.get(CORRELATION_HEADER)
            ?.takeIf { CORRELATION_ID.matches(it) }
        val stale = status == 409 &&
            request.page > 1 &&
            request.resultSetRevision != null &&
            (parsed?.code == 4001 || parsed?.code == 40901)
        return GlobalSearchFailure(
            message = parsed?.message?.takeIf(String::isNotBlank)
                ?: when (status) {
                    401 -> "登录状态已失效，请重新登录"
                    409 -> "搜索结果已更新，请从第一页重新搜索"
                    else -> "搜索请求失败（HTTP $status）"
                },
            code = code,
            correlationId = correlationId,
            retryable = status != 401 && parsed?.code != 40001,
            httpStatus = status,
            diagnosticId = UUID.randomUUID().toString(),
            staleRevision = stale,
        )
    }

    private fun staleRevisionFailure(scope: GlobalSearchScope): GlobalSearchFailure =
        GlobalSearchFailure(
            message = "搜索结果已更新，请从第一页重新搜索",
            code = if (scope == GlobalSearchScope.Note) "40901" else "4001",
            retryable = true,
            staleRevision = true,
        )

    companion object {
        private const val CORRELATION_HEADER = "X-Correlation-Id"
        private val CORRELATION_ID = Regex("^[A-Za-z0-9._:-]{1,128}$")

        internal fun expectedDomains(scope: GlobalSearchScope): List<String> = when (scope) {
            GlobalSearchScope.All -> GlobalSearchDomain.ordered.map { it.wireValue }
            GlobalSearchScope.Note -> listOf(GlobalSearchDomain.Note.wireValue)
            GlobalSearchScope.Task -> listOf(GlobalSearchDomain.Task.wireValue)
            GlobalSearchScope.Event -> listOf(GlobalSearchDomain.Event.wireValue)
        }
    }
}
