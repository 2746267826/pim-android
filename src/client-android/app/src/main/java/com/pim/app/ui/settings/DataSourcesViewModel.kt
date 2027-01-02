package com.pim.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.files.FilesFailure
import com.pim.app.files.FilesLoader
import com.pim.app.files.FilesRepository
import com.pim.app.files.FilesRequestException
import com.pim.core.contract.FileProviderDto
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DataSourcesUiState(
    val providers: List<FileProviderDto> = emptyList(),
    val isLoading: Boolean = true,
    val failure: FilesFailure? = null,
)

/** The settings detail only reads account metadata through the files read-only API. */
@HiltViewModel
class DataSourcesViewModel private constructor(
    private val repository: FilesRepository,
    private val readSessionScope: () -> DataSourcesSessionScope?,
    private val sessionChanges: Flow<Unit>,
) : ViewModel() {
    @Inject
    constructor(
        repository: FilesRepository,
        serverSettingsStore: ServerSettingsStore,
        tokenManager: TokenManager,
    ) : this(
        repository,
        { readDataSourcesSessionScope(serverSettingsStore, tokenManager) },
        combine(serverSettingsStore.serverBindingChanges, tokenManager.sessionIdentityChanges) { _, _ -> Unit },
    )

    constructor(loader: FilesLoader) : this(
        FilesRepository.withLoader(loader),
        { TEST_DATA_SOURCES_SCOPE },
        emptyFlow(),
    )

    internal constructor(
        loader: FilesLoader,
        readScope: () -> DataSourcesSessionScope?,
    ) : this(FilesRepository.withLoader(loader), readScope, emptyFlow())

    internal constructor(
        loader: FilesLoader,
        readScope: () -> DataSourcesSessionScope?,
        sessionChanges: Flow<Unit>,
    ) : this(FilesRepository.withLoader(loader), readScope, sessionChanges)

    private val mutableState = MutableStateFlow(DataSourcesUiState())
    val state: StateFlow<DataSourcesUiState> = mutableState.asStateFlow()

    private var refreshJob: Job? = null
    private var generation = 0L
    private var observedRequestScope: DataSourcesSessionScope? = readSessionScope()
    private var providersScope: DataSourcesSessionScope? = null

    init {
        viewModelScope.launch {
            sessionChanges.collect {
                val currentScope = readSessionScope()
                val previousScope = observedRequestScope
                if (previousScope != currentScope) {
                    generation++
                    refreshJob?.cancel()
                    observedRequestScope = currentScope
                    providersScope = null
                    mutableState.value = if (currentScope == null) {
                        DataSourcesUiState(
                            isLoading = false,
                            failure = FilesFailure(message = "账号或服务器已切换，请重新登录后刷新"),
                        )
                    } else {
                        DataSourcesUiState()
                    }
                    if (currentScope != null) refresh()
                }
            }
        }
    }

    fun refresh() {
        val requestScope = readSessionScope()
        if (requestScope == null) {
            generation++
            refreshJob?.cancel()
            observedRequestScope = null
            providersScope = null
            mutableState.value = DataSourcesUiState(
                isLoading = false,
                failure = FilesFailure(message = "请先登录当前服务器，再查看数据来源"),
            )
            return
        }
        val requestGeneration = ++generation
        if (requestScope != providersScope) {
            refreshJob?.cancel()
            providersScope = null
            mutableState.value = DataSourcesUiState()
        }
        observedRequestScope = requestScope
        mutableState.update { it.copy(isLoading = true, failure = null) }
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            try {
                val providers = repository.loader().providers()
                if (!isCurrentRequest(requestGeneration, requestScope)) return@launch
                providersScope = requestScope
                mutableState.value = DataSourcesUiState(
                    providers = providers,
                    isLoading = false,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: FilesRequestException) {
                if (!isCurrentRequest(requestGeneration, requestScope)) return@launch
                mutableState.update { it.copy(isLoading = false, failure = error.failure) }
            } catch (error: Exception) {
                if (!isCurrentRequest(requestGeneration, requestScope)) return@launch
                mutableState.update {
                    it.copy(
                        isLoading = false,
                        failure = FilesFailure(message = "数据来源加载失败，请重试"),
                    )
                }
            }
        }
    }

    private fun isCurrentRequest(
        requestGeneration: Long,
        requestScope: DataSourcesSessionScope,
    ): Boolean {
        if (requestGeneration != generation) return false
        if (requestScope == readSessionScope()) return true
        providersScope = null
        mutableState.value = DataSourcesUiState(
            isLoading = false,
            failure = FilesFailure(message = "账号或服务器已切换，请刷新数据来源"),
        )
        return false
    }

    private companion object {
        val TEST_DATA_SOURCES_SCOPE = DataSourcesSessionScope("test-server", 1, "test-owner", "test-session", 1)
    }
}

private fun readDataSourcesSessionScope(
    serverSettingsStore: ServerSettingsStore,
    tokenManager: TokenManager,
): DataSourcesSessionScope? {
    val server = serverSettingsStore.getServerBinding() ?: return null
    val session = tokenManager.snapshot()
    val ownerId = session.ownerId?.takeIf(String::isNotBlank) ?: return null
    val sessionIdentity = session.sessionIdentity?.takeIf(String::isNotBlank) ?: return null
    if (session.tokens == null || session.serverIdentity != server.identity) return null
    return DataSourcesSessionScope(
        serverIdentity = server.identity,
        serverGeneration = server.generation,
        ownerId = ownerId,
        sessionIdentity = sessionIdentity,
        sessionGeneration = tokenManager.sessionIdentityGeneration(),
    )
}

internal data class DataSourcesSessionScope(
    val serverIdentity: String,
    val serverGeneration: Long,
    val ownerId: String,
    val sessionIdentity: String,
    val sessionGeneration: Long,
)
