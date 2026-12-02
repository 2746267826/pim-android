package com.pim.app.ui.root

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.pim.app.status.ConnectionProbe
import com.pim.app.ui.server.ServerAddressFieldState
import com.pim.app.ui.server.ServerConnectionForm
import com.pim.app.ui.server.ServerConnectionFormLogic
import com.pim.core.settings.ServerSettingsStore
import com.pim.core.settings.ServerSessionClearException
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FirstRunServerUiState(
    val form: ServerAddressFieldState = ServerAddressFieldState(),
    val isBusy: Boolean = false,
    val status: String? = null,
    val canReturnToLogin: Boolean = false
) {
    val address: String get() = form.value
    val warnings: Set<String> get() = form.warnings
    val error: String? get() = form.error
}

@HiltViewModel
class FirstRunServerViewModel @Inject constructor(
    private val serverSettingsStore: ServerSettingsStore,
    private val connectionProbe: ConnectionProbe
) : ViewModel() {
    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<FirstRunServerUiState> = _state.asStateFlow()
    private val _connected = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val connected: SharedFlow<Unit> = _connected.asSharedFlow()
    private var connectJob: Job? = null
    private var activeRequestId: String? = null
    /** Deterministic test seam; production leaves it null. */
    internal var cancellationCleanupGate: (suspend () -> Unit)? = null

    private fun initialState(): FirstRunServerUiState {
        return FirstRunServerUiState(
            form = ServerConnectionFormLogic.fromPersisted(serverSettingsStore.getBaseUrl()),
            canReturnToLogin = hasPersistedTarget(),
        )
    }

    fun updateAddress(value: String) {
        _state.update {
            it.copy(form = ServerConnectionFormLogic.edit(it.form, value), status = null)
        }
    }

    /** Re-entering this screen must reflect the currently persisted address. */
    fun reloadSavedAddress() {
        _state.update {
            it.copy(
                form = ServerConnectionFormLogic.fromPersisted(serverSettingsStore.getBaseUrl()),
                status = null,
                canReturnToLogin = hasPersistedTarget(),
            )
        }
    }

    fun connectAndContinue() {
        if (_state.value.isBusy) return
        val validation = ServerConnectionFormLogic.validationOf(_state.value.address)
        if (!validation.isValid) {
            _state.update {
                it.copy(
                    form = it.form.copy(
                        warnings = validation.warnings,
                        error = ServerConnectionFormLogic.errorText(validation.reasonCode),
                    ),
                    status = null,
                )
            }
            return
        }
        val target = validation.normalizedUrl
        // A page instance is recreated when the user leaves and re-enters first-run.
        // A UUID keeps the old page's delayed cleanup from ever matching the new
        // page's staged candidate, even for a same-address retry.
        val requestId = UUID.randomUUID().toString()
        activeRequestId = requestId
        // First prove the candidate can be persisted at all. This write goes to a
        // private staged key, not the official address, so it cannot bump changeFlow
        // or expose login while the probe is pending.
        val staged = runCatching { serverSettingsStore.stageCandidateBaseUrl(target, requestId) }
        if (staged.isFailure) {
            if (activeRequestId == requestId) activeRequestId = null
            _state.update {
                it.copy(
                    isBusy = false,
                    status = null,
                    form = it.form.copy(error = ServerConnectionFormLogic.COMMIT_FAILED_TEXT),
                    canReturnToLogin = hasPersistedTarget(),
                )
            }
            return
        }
        connectJob = viewModelScope.launch {
            _state.update {
                it.copy(isBusy = true, status = ServerConnectionFormLogic.CONNECTING_TEXT, form = it.form.copy(error = null))
            }
            // L09 L53/L62 and the ccb8 review: the new address stays an unpublished
            // draft until the probe and native-login capability check both succeed.
            // Nothing here may bump ServerSettingsStore.changeFlow before that point,
            // otherwise RootSessionGate could render the login form for a failed or
            // still-pending probe.
            val probeResult = try {
                connectionProbe.probe(target)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { cancellationCleanupGate?.invoke() }
                if (activeRequestId == requestId) activeRequestId = null
                serverSettingsStore.discardStagedBaseUrl(requestId)
                throw cancelled
            } catch (failure: Exception) {
                serverSettingsStore.discardStagedBaseUrl(requestId)
                if (activeRequestId != requestId) return@launch
                activeRequestId = null
                Log.e(TAG, "First-run server probe failed", failure)
                _state.update {
                    it.copy(
                        isBusy = false,
                        status = null,
                        form = it.form.copy(error = "无法连接服务器，请检查地址和网络。"),
                        canReturnToLogin = hasPersistedTarget(),
                    )
                }
                return@launch
            }
            if (!ServerConnectionFormLogic.supportsNativeLogin(probeResult)) {
                serverSettingsStore.discardStagedBaseUrl(requestId)
                if (activeRequestId != requestId) return@launch
                activeRequestId = null
                _state.update {
                    it.copy(
                        isBusy = false,
                        status = null,
                        form = it.form.copy(
                            error = ServerConnectionFormLogic.probeError(probeResult),
                        ),
                        canReturnToLogin = hasPersistedTarget(),
                    )
                }
                return@launch
            }
            // The probe succeeded. setBaseUrl() is the single atomic publish point:
            // it writes the address, clears a session bound to another server, and
            // only then bumps changeFlow. A failed write rolls the in-memory value
            // back and throws, so the old target/session stays authoritative.
            val saved = runCatching { serverSettingsStore.publishStagedBaseUrl(target, requestId) }
            if (saved.isFailure) {
                if (activeRequestId != requestId) return@launch
                val error = if (saved.exceptionOrNull() is ServerSessionClearException) {
                    ServerConnectionFormLogic.SESSION_CLEAR_FAILED_TEXT
                } else {
                    ServerConnectionFormLogic.COMMIT_FAILED_TEXT
                }
                _state.update {
                    it.copy(
                        isBusy = false,
                        status = null,
                        form = it.form.copy(error = error),
                        canReturnToLogin = hasPersistedTarget(),
                    )
                }
                activeRequestId = null
                return@launch
            }
            if (activeRequestId != requestId) return@launch
            _state.update {
                it.copy(
                    form = ServerConnectionFormLogic.fromPersisted(serverSettingsStore.getBaseUrl()),
                    isBusy = false,
                    status = ServerConnectionFormLogic.CONNECTED_TEXT,
                    canReturnToLogin = true,
                )
            }
            activeRequestId = null
            _connected.tryEmit(Unit)
        }
    }

    /**
     * Leaving first-run (for example the explicit "返回登录" action while a probe
     * is pending) must not let the late probe result publish a server the user
     * already abandoned. The draft address stays on screen for an explicit retry.
     */
    fun cancelPendingConnection() {
        val requestId = activeRequestId
        activeRequestId = null
        connectJob?.cancel()
        connectJob = null
        if (requestId != null) serverSettingsStore.discardStagedBaseUrl(requestId)
        _state.update {
            if (!it.isBusy) it
            else it.copy(isBusy = false, status = null, canReturnToLogin = hasPersistedTarget())
        }
    }

    private fun hasPersistedTarget(): Boolean {
        val persisted = ServerConnectionFormLogic.validationOf(serverSettingsStore.getBaseUrl())
        return persisted.isValid && persisted.normalizedUrl.isNotBlank()
    }

    private companion object {
        const val TAG = "FirstRunServer"
    }
}

@Composable
fun FirstRunServerScreen(
    onConnected: () -> Unit = {},
    onBackToLogin: () -> Unit = {},
    viewModel: FirstRunServerViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) {
        onDispose { viewModel.cancelPendingConnection() }
    }
    LaunchedEffect(Unit) {
        viewModel.reloadSavedAddress()
    }
    LaunchedEffect(viewModel) {
        viewModel.connected.collect { onConnected() }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp)
            .testTag("first-run-screen"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("连接服务器", style = MaterialTheme.typography.headlineMedium)
        Text(
            "首次使用先填写 PIM 服务器地址。连接并继续后使用账号登录，登录成功直接进入今日。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        ServerConnectionForm(
            state = state.form,
            isBusy = state.isBusy,
            status = state.status,
            addressTag = "first-run-server",
            errorTag = "first-run-error",
            onAddressChange = viewModel::updateAddress,
        ) {
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = viewModel::connectAndContinue,
                enabled = !state.isBusy,
                modifier = Modifier.fillMaxWidth().testTag("first-run-connect")
            ) {
                if (state.isBusy) {
                    CircularProgressIndicator()
                } else {
                    Text("连接并继续")
                }
            }
            if (state.canReturnToLogin) {
                TextButton(
                    onClick = {
                        viewModel.cancelPendingConnection()
                        onBackToLogin()
                    },
                    modifier = Modifier.testTag("first-run-back")
                ) {
                    Text("返回登录")
                }
            }
        }
        Text(
            "Android 只提供登录与令牌续期。首次管理员初始化及后续用户管理请在 Web 完成。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
