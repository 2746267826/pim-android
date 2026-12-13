package com.pim.app.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.core.auth.TokenManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One search window over the published cross-domain contract. The first page
 * owns the visible result set and its revision; continuation either appends the
 * same revision or resets the whole window after 4001/40901. A failed domain
 * keeps its own state and can be retried without touching healthy groups.
 */
@HiltViewModel
class GlobalSearchViewModel @Inject constructor(
    private val repository: GlobalSearchRepository,
    private val sessions: TokenManager,
) : ViewModel() {

    private val mutableState = MutableStateFlow(GlobalSearchUiState())
    val state: StateFlow<GlobalSearchUiState> = mutableState.asStateFlow()

    private var pager: GlobalSearchPager? = null
    private var target: GlobalSearchTarget? = null
    private var job: Job? = null
    private var requestGeneration = 0L

    init {
        viewModelScope.launch {
            var observed = sessions.sessionIdentityGeneration()
            sessions.sessionIdentityChanges.collect { generation ->
                if (generation == observed) return@collect
                observed = generation
                if (target != null) handleSessionChanged()
            }
        }
    }

    fun updateQuery(value: String) {
        mutableState.update {
            it.copy(query = value.take(GlobalSearchConditions.MAX_QUERY_LENGTH))
        }
    }

    fun selectScope(scope: GlobalSearchScope) {
        if (scope == mutableState.value.scope) return
        mutableState.update { it.copy(scope = scope) }
        reSearchIfSubmitted()
    }

    fun selectMatch(match: GlobalSearchMatch) {
        if (match == mutableState.value.match) return
        mutableState.update { it.copy(match = match) }
        reSearchIfSubmitted()
    }

    fun selectSort(sort: GlobalSearchSort) {
        if (sort == mutableState.value.sort) return
        mutableState.update { it.copy(sort = sort) }
        reSearchIfSubmitted()
    }

    fun submit() {
        val current = mutableState.value
        val normalized = current.query.trim()
        if (normalized.isEmpty()) {
            mutableState.update {
                it.copy(
                    loading = false,
                    loadingMore = false,
                    hasSearched = false,
                    error = GlobalSearchFailure("请输入搜索关键词", retryable = false),
                )
            }
            return
        }
        val conditions = GlobalSearchConditions(
            query = normalized,
            scope = current.scope,
            match = current.match,
            sort = current.sort,
        )
        startNewSearch(conditions)
    }

    fun loadMore() {
        val current = mutableState.value
        if (!current.canLoadMore || current.loading || current.loadingMore) return
        mutableState.update { it.copy(loadingMore = true, pageError = null) }
        launchRequest { activePager ->
            activePager.loadMore()
        }
    }

    fun retryPage() {
        val current = mutableState.value
        if (current.pageError == null) return
        loadMore()
    }

    fun retryDomain(domain: String) {
        val current = mutableState.value
        if (current.loading || current.loadingMore) return
        val group = current.groups.firstOrNull { it.domain == domain } ?: return
        if (!group.hasFailure || domain in current.loadingDomains) return
        mutableState.update {
            it.copy(loadingDomains = it.loadingDomains + domain, error = null, pageError = null)
        }
        launchRequest { activePager ->
            activePager.retryDomain(domain)
        }
    }

    fun dismissError() {
        mutableState.update { it.copy(error = null, pageError = null) }
    }

    fun refresh() {
        val current = mutableState.value
        if (!current.hasSearched || current.loading) return
        mutableState.update {
            it.copy(loading = true, error = null, pageError = null)
        }
        launchRequest { activePager -> activePager.refresh() }
    }

    private fun reSearchIfSubmitted() {
        val current = mutableState.value
        if (!current.hasSearched || current.loading) return
        val conditions = current.conditionsOrNull() ?: return
        startNewSearch(conditions)
    }

    private fun GlobalSearchUiState.conditionsOrNull(): GlobalSearchConditions? {
        if (submittedQuery.isBlank()) return null
        return runCatching {
            GlobalSearchConditions(
                query = submittedQuery,
                scope = scope,
                match = match,
                sort = sort,
            )
        }.getOrNull()
    }

    private fun startNewSearch(conditions: GlobalSearchConditions) {
        job?.cancel()
        pager = null
        mutableState.update {
            it.copy(
                query = conditions.query,
                submittedQuery = conditions.query,
                scope = conditions.scope,
                match = conditions.match,
                sort = conditions.sort,
                loading = true,
                loadingMore = false,
                loadingDomains = emptySet(),
                hasSearched = true,
                groups = emptyList(),
                items = emptyList(),
                totalCount = 0,
                page = 0,
                totalPages = 0,
                resultSetRevision = null,
                canLoadMore = false,
                error = null,
                pageError = null,
                revisionReset = null,
                sessionChanged = false,
            )
        }
        launchRequest { activePager -> activePager.search(conditions) }
    }

    private fun launchRequest(
        block: suspend (GlobalSearchPager) -> GlobalSearchPagerEvent,
    ) {
        job?.cancel()
        val activeTarget = repository.target()
        if (activeTarget == null) {
            mutableState.update {
                it.copy(
                    loading = false,
                    loadingMore = false,
                    loadingDomains = emptySet(),
                    error = GlobalSearchFailure(
                        "当前未登录或服务器地址无效，无法搜索",
                        retryable = false,
                    ),
                )
            }
            return
        }
        val activePager = if (pager == null || target?.binding != activeTarget.binding) {
            GlobalSearchPager(repository.loader(activeTarget)).also {
                pager = it
                target = activeTarget
            }
        } else {
            checkNotNull(pager)
        }
        val generation = ++requestGeneration
        job = viewModelScope.launch {
            try {
                val event = block(activePager)
                if (generation == requestGeneration) apply(event)
            } catch (_: GlobalSearchSessionChangedException) {
                if (generation == requestGeneration) handleSessionChanged()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (generation == requestGeneration) {
                    mutableState.update {
                        it.copy(
                            loading = false,
                            loadingMore = false,
                            loadingDomains = emptySet(),
                            pageError = GlobalSearchFailure("全局搜索失败，请重试"),
                        )
                    }
                }
            }
        }
    }

    private fun apply(event: GlobalSearchPagerEvent) {
        when (event) {
            is GlobalSearchPagerEvent.Loaded -> applyPage(event.state)
            is GlobalSearchPagerEvent.Reset -> applyPage(event.state)
            is GlobalSearchPagerEvent.DomainRetried -> applyPage(event.state)
            is GlobalSearchPagerEvent.Failed -> {
                mutableState.update {
                    it.copy(
                        submittedQuery = event.state.conditions?.query ?: it.submittedQuery,
                        scope = event.state.conditions?.scope ?: it.scope,
                        match = event.state.conditions?.match ?: it.match,
                        sort = event.state.conditions?.sort ?: it.sort,
                        groups = event.state.groups,
                        items = event.state.items,
                        totalCount = event.state.totalCount,
                        page = event.state.page,
                        pageSize = event.state.pageSize,
                        totalPages = event.state.totalPages,
                        resultSetRevision = event.state.resultSetRevision,
                        canLoadMore = event.state.canLoadMore,
                        loading = false,
                        loadingMore = false,
                        loadingDomains = emptySet(),
                        error = if (event.page == 1) event.failure else it.error,
                        pageError = if (event.page == 1) null else event.failure,
                        revisionReset = event.state.revisionReset,
                    )
                }
            }
            is GlobalSearchPagerEvent.Unavailable -> {
                mutableState.update {
                    it.copy(loading = false, loadingMore = false, loadingDomains = emptySet())
                }
            }
        }
    }

    private fun applyPage(page: GlobalSearchPageState) {
        val conditions = page.conditions
        mutableState.update { current ->
            current.copy(
                query = current.query,
                submittedQuery = conditions?.query ?: current.submittedQuery,
                scope = conditions?.scope ?: current.scope,
                match = conditions?.match ?: current.match,
                sort = conditions?.sort ?: current.sort,
                loading = false,
                loadingMore = false,
                loadingDomains = emptySet(),
                hasSearched = true,
                groups = page.groups,
                items = page.items,
                totalCount = page.totalCount,
                page = page.page,
                pageSize = page.pageSize,
                totalPages = page.totalPages,
                resultSetRevision = page.resultSetRevision,
                canLoadMore = page.canLoadMore,
                error = null,
                pageError = null,
                revisionReset = page.revisionReset,
                sessionChanged = false,
            )
        }
    }

    private fun handleSessionChanged() {
        job?.cancel()
        pager = null
        target = null
        requestGeneration++
        mutableState.update {
            it.copy(
                loading = false,
                loadingMore = false,
                loadingDomains = emptySet(),
                hasSearched = false,
                groups = emptyList(),
                items = emptyList(),
                totalCount = 0,
                page = 0,
                totalPages = 0,
                resultSetRevision = null,
                canLoadMore = false,
                error = null,
                pageError = null,
                revisionReset = null,
                sessionChanged = true,
            )
        }
    }
}
