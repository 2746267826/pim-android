package com.pim.app.search

import com.pim.core.contract.SearchGroupFailure
import kotlinx.coroutines.CancellationException

sealed interface GlobalSearchPagerEvent {
    data class Loaded(val state: GlobalSearchPageState) : GlobalSearchPagerEvent
    data class Reset(val state: GlobalSearchPageState) : GlobalSearchPagerEvent
    data class Failed(
        val state: GlobalSearchPageState,
        val failure: GlobalSearchFailure,
        val page: Int,
    ) : GlobalSearchPagerEvent
    data class Unavailable(val state: GlobalSearchPageState) : GlobalSearchPagerEvent
    data class DomainRetried(
        val state: GlobalSearchPageState,
        val domain: String,
        val failure: GlobalSearchFailure? = null,
    ) : GlobalSearchPagerEvent
}

/**
 * Owns the stable result-set window. A next page always carries the revision
 * returned by the first page. HTTP 4001 (cross-domain) and 40901 (notes), as
 * well as a missing/changed revision on a continuation, discard the old window
 * and re-query page one with the same conditions.
 */
internal class GlobalSearchPager(
    private val loader: GlobalSearchLoader,
    private val pageSize: Int = GlobalSearchPageState.DEFAULT_PAGE_SIZE,
) {
    var state: GlobalSearchPageState = GlobalSearchPageState(pageSize = pageSize)
        private set

    suspend fun search(
        conditions: GlobalSearchConditions,
        preserveExistingOnFailure: Boolean = false,
    ): GlobalSearchPagerEvent {
        val normalized = conditions.copy(query = conditions.query.trim())
        val previous = state
        val base = if (preserveExistingOnFailure) previous else GlobalSearchPageState(pageSize = pageSize)
        state = base.copy(
            conditions = normalized,
            pageSize = pageSize,
            revisionReset = null,
        )
        return try {
            val page = loader.load(GlobalSearchRequest(normalized, page = 1, pageSize = pageSize))
            state = page.toState(base, append = false)
            GlobalSearchPagerEvent.Loaded(state)
        } catch (error: GlobalSearchRequestException) {
            state = base.copy(conditions = normalized, pageSize = pageSize)
            GlobalSearchPagerEvent.Failed(state, error.failure, page = 1)
        }
    }

    suspend fun loadMore(): GlobalSearchPagerEvent {
        val current = state
        val conditions = current.conditions ?: return GlobalSearchPagerEvent.Unavailable(current)
        if (!current.canLoadMore) return GlobalSearchPagerEvent.Unavailable(current)
        val revision = current.resultSetRevision
            ?: return GlobalSearchPagerEvent.Unavailable(current)
        val nextPage = current.page + 1
        return try {
            val page = loader.load(
                GlobalSearchRequest(
                    conditions = conditions,
                    page = nextPage,
                    pageSize = pageSize,
                    resultSetRevision = revision,
                ),
            )
            if (page.resultSetRevision != revision) {
                resetToFirstPage(staleCode = staleCodeFor(conditions.scope))
            } else {
                state = page.toState(current, append = true)
                GlobalSearchPagerEvent.Loaded(state)
            }
        } catch (error: GlobalSearchRequestException) {
            if (error.failure.staleRevision) {
                resetToFirstPage(staleCode = error.failure.code ?: staleCodeFor(conditions.scope))
            } else {
                GlobalSearchPagerEvent.Failed(state, error.failure, page = nextPage)
            }
        }
    }

    suspend fun refresh(): GlobalSearchPagerEvent {
        val conditions = state.conditions ?: return GlobalSearchPagerEvent.Unavailable(state)
        return search(conditions, preserveExistingOnFailure = true)
    }

    /**
     * Re-queries only the failed domain. The returned group replaces that
     * domain in place; healthy groups are not cleared or re-fetched.
     */
    suspend fun retryDomain(domain: String): GlobalSearchPagerEvent {
        val current = state
        val conditions = current.conditions ?: return GlobalSearchPagerEvent.Unavailable(current)
        if (current.groups.none { it.domain == domain && it.hasFailure }) {
            return GlobalSearchPagerEvent.Unavailable(current)
        }
        val scope = GlobalSearchDomain.scopeFor(domain)
            ?: return GlobalSearchPagerEvent.Unavailable(current)
        return try {
            val page = loader.load(
                GlobalSearchRequest(
                    conditions = conditions.copy(scope = scope),
                    page = 1,
                    pageSize = pageSize,
                ),
            )
            val group = page.groups.singleOrNull { it.domain == domain }
                ?: throw InvalidGlobalSearchResponseException("搜索响应缺少重试领域")
            state = current.withDomainGroup(
                domain = domain,
                label = group.label,
                domainTotalCount = group.totalCount,
                domainItems = group.items,
                failure = group.failure,
            )
            GlobalSearchPagerEvent.DomainRetried(state, domain)
        } catch (error: GlobalSearchSessionChangedException) {
            throw error
        } catch (error: CancellationException) {
            throw error
        } catch (error: GlobalSearchRequestException) {
            val failure = error.failure
            val groupFailure = SearchGroupFailure(
                code = failure.code ?: SERVER_ERROR_CODE,
                correlationId = failure.correlationId ?: failure.diagnosticId.orEmpty(),
                message = failure.message,
                retryable = failure.retryable,
            )
            state = current.withDomainFailure(domain, groupFailure)
            GlobalSearchPagerEvent.DomainRetried(state, domain, failure)
        } catch (error: InvalidGlobalSearchResponseException) {
            val failure = GlobalSearchFailure(
                message = error.message ?: "搜索响应缺少重试领域",
                code = SERVER_ERROR_CODE,
                retryable = true,
            )
            val groupFailure = SearchGroupFailure(
                code = failure.code ?: SERVER_ERROR_CODE,
                correlationId = failure.correlationId ?: failure.diagnosticId.orEmpty(),
                message = failure.message,
                retryable = failure.retryable,
            )
            state = current.withDomainFailure(domain, groupFailure)
            GlobalSearchPagerEvent.DomainRetried(state, domain, failure)
        }
    }

    private suspend fun resetToFirstPage(staleCode: String?): GlobalSearchPagerEvent {
        val previous = state
        val conditions = previous.conditions ?: return GlobalSearchPagerEvent.Unavailable(previous)
        return try {
            val page = loader.load(GlobalSearchRequest(conditions, page = 1, pageSize = pageSize))
            state = page.toState(
                base = GlobalSearchPageState(pageSize = pageSize),
                append = false,
            ).copy(revisionReset = staleCode)
            GlobalSearchPagerEvent.Reset(state)
        } catch (error: GlobalSearchRequestException) {
            state = previous
            GlobalSearchPagerEvent.Failed(state, error.failure, page = 1)
        }
    }

    private fun staleCodeFor(scope: GlobalSearchScope): String =
        if (scope == GlobalSearchScope.Note) NOTE_STALE_CODE else CROSS_DOMAIN_STALE_CODE

    companion object {
        internal const val CROSS_DOMAIN_STALE_CODE = "4001"
        internal const val NOTE_STALE_CODE = "40901"
        private const val SERVER_ERROR_CODE = "50001"
    }
}
