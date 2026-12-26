package com.pim.app.files

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pim.core.contract.FileItemDto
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
 * Read-only browsing state: default source, source switch, folder drill-in
 * and back, paging, search, single-item detail (text / download link).
 *
 * Failure keeps already-loaded content; retry re-issues only the failed
 * source's first page (or the failed continuation page), never healthy
 * sources. A 409 continuation resets that source to page 1 inside the pager.
 */
@HiltViewModel
class FilesViewModel @Inject constructor(
    private val repository: FilesRepository,
) : ViewModel() {

    /** Test seam: drive the view model from a fake [FilesLoader] without Hilt. */
    constructor(loader: FilesLoader) : this(FilesRepository.withLoader(loader))

    private val mutableState = MutableStateFlow(FilesUiState())
    val state: StateFlow<FilesUiState> = mutableState.asStateFlow()

    private var job: Job? = null
    private var generation = 0L
    private var observedSessionGeneration = repository.sessionIdentityChanges.value
    private val storageJobs = mutableMapOf<String, Job>()
    private val storageRequests = mutableMapOf<String, Long>()
    private var nextStorageRequestId = 0L

    init {
        viewModelScope.launch {
            repository.sessionIdentityChanges.collect { sessionGeneration ->
                if (sessionGeneration != observedSessionGeneration) {
                    observedSessionGeneration = sessionGeneration
                    loadProviders(clearStorage = true)
                }
            }
        }
        loadProviders()
    }

    fun loadProviders() = loadProviders(clearStorage = false)

    private fun loadProviders(clearStorage: Boolean) {
        val gen = ++generation
        storageJobs.values.forEach { it.cancel() }
        storageJobs.clear()
        storageRequests.clear()
        mutableState.update {
            it.copy(
                loadingProviders = true,
                loading = true,
                error = null,
                storageDialogOpen = false,
                storageProviderId = null,
                providers = if (clearStorage) emptyList() else it.providers,
                selectedProviderId = if (clearStorage) null else it.selectedProviderId,
                sources = if (clearStorage) emptyList() else it.sources,
                path = if (clearStorage) listOf(FilesFolder(null, "根目录")) else it.path,
                query = if (clearStorage) "" else it.query,
                submittedQuery = if (clearStorage) "" else it.submittedQuery,
                searchItems = if (clearStorage) emptyList() else it.searchItems,
                searchFailure = if (clearStorage) null else it.searchFailure,
                searching = if (clearStorage) false else it.searching,
                loadingMore = if (clearStorage) false else it.loadingMore,
                detailItem = if (clearStorage) null else it.detailItem,
                detailText = if (clearStorage) null else it.detailText,
                detailTextTruncated = if (clearStorage) false else it.detailTextTruncated,
                detailFailure = if (clearStorage) null else it.detailFailure,
                detailLoading = if (clearStorage) false else it.detailLoading,
                storageByProviderId = if (clearStorage) emptyMap() else it.storageByProviderId.mapValues { (_, storage) ->
                    storage.copy(loading = false)
                },
            )
        }
        job?.cancel()
        job = viewModelScope.launch {
            try {
                val loader = repository.loader()
                val providers = loader.providers()
                if (gen != generation) return@launch
                val selected = defaultProvider(providers)
                mutableState.update {
                    it.copy(
                        loadingProviders = false,
                        providers = providers,
                        selectedProviderId = selected?.id,
                        sources = providers.map { provider -> FilesSourceState(provider) },
                        path = listOf(FilesFolder(null, "根目录")),
                        searchItems = emptyList(),
                        submittedQuery = "",
                        searchFailure = null,
                        error = null,
                        storageByProviderId = it.storageByProviderId.filterKeys { providerId ->
                            providers.any { provider -> provider.id == providerId }
                        },
                    )
                }
                if (selected != null) {
                    loadStorageSnapshot(selected.id)
                    loadSourceRoot(selected.id, loader)
                } else {
                    mutableState.update { current -> current.copy(loading = false) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: FilesRequestException) {
                if (gen != generation) return@launch
                mutableState.update {
                    it.copy(loadingProviders = false, loading = false, error = error.failure)
                }
            } catch (error: Exception) {
                if (gen != generation) return@launch
                mutableState.update {
                    it.copy(
                        loadingProviders = false,
                        loading = false,
                        error = FilesFailure(message = "文件来源加载失败，请重试"),
                    )
                }
            }
        }
    }

    fun openStorageSpace() {
        val providers = mutableState.value.providers
        if (providers.isEmpty()) return
        mutableState.update { it.copy(storageDialogOpen = true, storageProviderId = null) }
        providers.forEach { provider -> loadStorageSnapshot(provider.id) }
    }

    fun closeStorageSpace() {
        mutableState.update { it.copy(storageDialogOpen = false, storageProviderId = null) }
    }

    fun selectStorageProvider(providerId: String?) {
        if (providerId != null && mutableState.value.providers.none { it.id == providerId }) return
        mutableState.update { it.copy(storageProviderId = providerId) }
        if (providerId != null && providerId !in mutableState.value.storageByProviderId) {
            loadStorageSnapshot(providerId)
        }
    }

    fun refreshStorage(providerId: String? = null) {
        val providers = mutableState.value.providers
        if (providerId != null) {
            if (providers.any { it.id == providerId }) loadStorageSnapshot(providerId)
            return
        }
        providers.forEach { provider -> loadStorageSnapshot(provider.id) }
    }

    private fun loadStorageSnapshot(providerId: String) {
        val provider = mutableState.value.providers.firstOrNull { it.id == providerId } ?: return
        val requestId = ++nextStorageRequestId
        storageRequests[providerId] = requestId
        storageJobs[providerId]?.cancel()
        if (!provider.status.equals("connected", ignoreCase = true)) {
            storageJobs.remove(providerId)
            mutableState.update { state ->
                val existing = state.storageByProviderId[providerId] ?: FilesStorageSourceState()
                state.copy(
                    storageByProviderId = state.storageByProviderId +
                        (providerId to existing.copy(
                            failure = FilesFailure("来源授权不可用，暂时无法读取容量"),
                            loading = false,
                        )),
                )
            }
            return
        }
        mutableState.update { state ->
            val existing = state.storageByProviderId[providerId] ?: FilesStorageSourceState()
            state.copy(
                storageByProviderId = state.storageByProviderId +
                    (providerId to existing.copy(failure = null, loading = true)),
            )
        }
        storageJobs[providerId] = viewModelScope.launch {
            try {
                val snapshot = repository.loader().storageSnapshot(providerId)
                if (storageRequests[providerId] != requestId) return@launch
                mutableState.update { state ->
                    val previous = state.storageByProviderId[providerId] ?: FilesStorageSourceState()
                    val updated = if (snapshot.state == "error") {
                        previous.copy(
                            failure = FilesFailure(
                                snapshot.verificationIssue ?: "存储空间读取失败，请重试",
                            ),
                            loading = false,
                        )
                    } else {
                        FilesStorageSourceState(snapshot = snapshot)
                    }
                    state.copy(storageByProviderId = state.storageByProviderId + (providerId to updated))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: FilesRequestException) {
                if (storageRequests[providerId] != requestId) return@launch
                mutableState.update { state ->
                    val existing = state.storageByProviderId[providerId] ?: FilesStorageSourceState()
                    state.copy(
                        storageByProviderId = state.storageByProviderId +
                            (providerId to existing.copy(failure = error.failure, loading = false)),
                    )
                }
            } catch (error: Exception) {
                if (storageRequests[providerId] != requestId) return@launch
                mutableState.update { state ->
                    val existing = state.storageByProviderId[providerId] ?: FilesStorageSourceState()
                    state.copy(
                        storageByProviderId = state.storageByProviderId +
                            (providerId to existing.copy(
                                failure = FilesFailure("存储空间读取失败，请重试"),
                                loading = false,
                            )),
                    )
                }
            } finally {
                if (storageRequests[providerId] == requestId) storageJobs.remove(providerId)
            }
        }
    }

    fun selectSource(providerId: String) {
        val current = mutableState.value
        if (providerId == current.selectedProviderId) return
        if (current.providers.none { it.id == providerId }) return
        generation++
        mutableState.update {
            it.copy(
                selectedProviderId = providerId,
                path = listOf(FilesFolder(null, "根目录")),
                submittedQuery = "",
                query = "",
                searchItems = emptyList(),
                searchFailure = null,
                error = null,
            )
        }
        val source = mutableState.value.sources.firstOrNull { it.provider.id == providerId }
        if (source == null || source.pageFor(ROOT_PATH, null).page == 0) {
            loadSourceRoot(providerId)
        }
    }

    fun openFolder(item: FileItemDto) {
        if (!item.isFolder()) {
            openItem(item.id)
            return
        }
        mutableState.update {
            it.copy(
                path = it.path + FilesFolder(item.id, item.name, item.path),
                submittedQuery = "",
                searchItems = emptyList(),
                searchFailure = null,
            )
        }
        loadCurrentPage(reset = true)
    }

    fun goBack() {
        val current = mutableState.value
        if (current.submittedQuery.isNotBlank()) {
            mutableState.update { it.copy(submittedQuery = "", query = "", searchItems = emptyList(), searchFailure = null) }
            return
        }
        if (current.path.size <= 1) return
        mutableState.update { it.copy(path = it.path.dropLast(1)) }
        loadCurrentPage(reset = true)
    }

    fun updateQuery(value: String) {
        mutableState.update { it.copy(query = value.take(MAX_QUERY_LENGTH)) }
    }

    fun submitSearch() {
        val current = mutableState.value
        val query = current.query.trim()
        if (query.isEmpty()) {
            mutableState.update { it.copy(submittedQuery = "", searchItems = emptyList(), searchFailure = null) }
            return
        }
        val gen = ++generation
        mutableState.update {
            it.copy(
                submittedQuery = query,
                searching = true,
                searchFailure = null,
                searchItems = emptyList(),
            )
        }
        job?.cancel()
        job = viewModelScope.launch {
            try {
                val loader = repository.loader()
                val items = loader.search(query, current.selectedProviderId, 1, FilesPager.DEFAULT_PAGE_SIZE)
                if (gen != generation) return@launch
                mutableState.update { it.copy(searching = false, searchItems = dedupeItems(items)) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: FilesRequestException) {
                if (gen != generation) return@launch
                mutableState.update { it.copy(searching = false, searchFailure = error.failure) }
            }
        }
    }

    fun loadMore() {
        val current = mutableState.value
        if (current.submittedQuery.isNotBlank()) return
        val source = current.currentSource ?: return
        val page = current.currentPage ?: return
        if (!page.canLoadMore) return
        loadCurrentPage(reset = false, nextPage = page.page + 1)
    }

    /** Retries only the failed source (its current folder/page); healthy sources are untouched. */
    fun retryFailedSource(providerId: String? = null) {
        val current = mutableState.value
        val targetId = providerId ?: current.selectedProviderId ?: return
        val target = current.sources.firstOrNull { it.provider.id == targetId } ?: return
        val targetPage = if (targetId == current.selectedProviderId) {
            target.pageFor(current.currentFolderPath, current.currentFolderId)
        } else {
            target.pageFor(ROOT_PATH, null)
        }
        if (target.failure == null && targetPage.failure == null) return
        if (targetId != current.selectedProviderId) {
            mutableState.update {
                it.copy(
                    selectedProviderId = targetId,
                    path = listOf(FilesFolder(null, "根目录", ROOT_PATH)),
                )
            }
        }
        val failedPage = targetPage.failedPage ?: if (targetPage.page == 0) 1 else targetPage.page
        loadCurrentPage(reset = failedPage == 1, nextPage = failedPage)
    }

    fun retry() {
        val current = mutableState.value
        when {
            current.searchFailure != null -> submitSearch()
            current.currentSource?.displayFailure != null -> retryFailedSource()
            current.error != null -> loadProviders()
            else -> loadCurrentPage(reset = true)
        }
    }

    fun openItem(id: String) {
        val gen = ++generation
        mutableState.update {
            it.copy(detailItem = null, detailText = null, detailTextTruncated = false, detailFailure = null, detailLoading = true)
        }
        job?.cancel()
        job = viewModelScope.launch {
            try {
                val loader = repository.loader()
                val item = loader.item(id)
                if (gen != generation) return@launch
                mutableState.update { it.copy(detailItem = item, detailLoading = false) }
                if (!item.isFolder()) {
                    runCatching { loader.text(id) }
                        .onSuccess { (content, truncated) ->
                            if (gen != generation) return@launch
                            mutableState.update {
                                it.copy(detailText = content, detailTextTruncated = truncated)
                            }
                        }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            if (gen != generation) return@launch
                            val failure = (error as? FilesRequestException)?.failure
                                ?: FilesFailure(message = "文本读取失败")
                            mutableState.update { it.copy(detailFailure = failure) }
                        }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: FilesRequestException) {
                if (gen != generation) return@launch
                mutableState.update {
                    it.copy(detailLoading = false, detailFailure = error.failure)
                }
            }
        }
    }

    fun closeDetail() {
        generation++
        mutableState.update {
            it.copy(detailItem = null, detailText = null, detailFailure = null, detailLoading = false)
        }
    }

    private fun loadSourceRoot(providerId: String, loaderOverride: FilesLoader? = null) {
        val gen = ++generation
        val source = mutableState.value.sources.firstOrNull { it.provider.id == providerId }
        val root = source?.pageFor(ROOT_PATH, null) ?: FilesPageState(providerId = providerId, folderPath = ROOT_PATH)
        mutableState.update { state ->
            state.copy(
                loading = true,
                sources = state.sources.map { source ->
                    if (source.provider.id == providerId) {
                        source.withPage(root.copy(loading = true, loadingMore = false, failure = null))
                    } else source
                },
            )
        }
        job?.cancel()
        job = viewModelScope.launch {
            try {
                val loader = loaderOverride ?: repository.loader()
                val pager = FilesPager(loader)
                val loaded = pager.load(providerId, ROOT_PATH, null, 1, root)
                if (gen != generation) return@launch
                mutableState.update { it.withSourcePage(providerId, loaded).copy(loading = false) }
            } catch (error: CancellationException) {
                throw error
            }
        }
    }

    private fun loadCurrentPage(reset: Boolean, nextPage: Int = 1) {
        val current = mutableState.value
        val providerId = current.selectedProviderId
        val folderId = current.currentFolderId
        val folderPath = current.currentFolderPath
        val gen = ++generation
        val source = current.currentSource
        val base = source?.pageFor(folderPath, folderId)
            ?: FilesPageState(providerId = providerId, folderId = folderId, folderPath = folderPath)
        val targetPage = if (reset) 1 else nextPage
        mutableState.update { state ->
            state.copy(
                loading = targetPage == 1,
                loadingMore = targetPage > 1,
                sources = state.sources.map { entry ->
                    if (entry.provider.id == providerId) {
                        entry.withPage(
                            base.copy(
                                loading = targetPage == 1,
                                loadingMore = targetPage > 1,
                                failure = null,
                            ),
                        )
                    } else entry
                },
            )
        }
        job?.cancel()
        job = viewModelScope.launch {
            try {
                val loader = repository.loader()
                val pager = FilesPager(loader)
                val loaded = pager.load(providerId, folderPath, folderId, targetPage, base)
                if (gen != generation) return@launch
                mutableState.update {
                    it.withSourcePage(providerId ?: "", loaded).copy(loading = false, loadingMore = false)
                }
            } catch (error: CancellationException) {
                throw error
            }
        }
    }

    companion object {
        const val MAX_QUERY_LENGTH = 200
        private const val ROOT_PATH = "/"

        internal fun factory(loader: FilesLoader): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(FilesViewModel::class.java))
                    return FilesViewModel(loader) as T
                }
            }
    }
}
