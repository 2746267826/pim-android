package com.pim.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.files.FilesFailure
import com.pim.app.files.FilesLoader
import com.pim.app.files.FilesRepository
import com.pim.app.files.FilesRequestException
import com.pim.core.contract.FileProviderDto
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DataSourcesUiState(
    val providers: List<FileProviderDto> = emptyList(),
    val isLoading: Boolean = true,
    val failure: FilesFailure? = null,
)

/** The settings detail only reads account metadata through the files read-only API. */
@HiltViewModel
class DataSourcesViewModel @Inject constructor(
    private val repository: FilesRepository,
) : ViewModel() {

    constructor(loader: FilesLoader) : this(FilesRepository.withLoader(loader))

    private val mutableState = MutableStateFlow(DataSourcesUiState())
    val state: StateFlow<DataSourcesUiState> = mutableState.asStateFlow()

    private var refreshJob: Job? = null
    private var generation = 0L

    fun refresh() {
        val requestGeneration = ++generation
        mutableState.update { it.copy(isLoading = true, failure = null) }
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            try {
                val providers = repository.loader().providers()
                if (requestGeneration != generation) return@launch
                mutableState.value = DataSourcesUiState(
                    providers = providers,
                    isLoading = false,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: FilesRequestException) {
                if (requestGeneration != generation) return@launch
                mutableState.update { it.copy(isLoading = false, failure = error.failure) }
            } catch (error: Exception) {
                if (requestGeneration != generation) return@launch
                mutableState.update {
                    it.copy(
                        isLoading = false,
                        failure = FilesFailure(message = "数据来源加载失败，请重试"),
                    )
                }
            }
        }
    }
}
