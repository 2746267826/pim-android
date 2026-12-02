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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.pim.app.status.ConnectionFailureKind
import com.pim.app.status.ConnectionProbe
import com.pim.app.status.ConnectionProbeOutcome
import com.pim.app.status.ConnectionProbeResult
import com.pim.core.settings.ServerSettingsStore
import com.pim.core.settings.ServerUrlValidator
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class FirstRunServerUiState(
    val address: String = "",
    val warnings: Set<String> = emptySet(),
    val error: String? = null,
    val isBusy: Boolean = false,
    val canReturnToLogin: Boolean = false
)

@HiltViewModel
class FirstRunServerViewModel @Inject constructor(
    private val serverSettingsStore: ServerSettingsStore,
    private val connectionProbe: ConnectionProbe
) : ViewModel() {
    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<FirstRunServerUiState> = _state.asStateFlow()
    private val _connected = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val connected: SharedFlow<Unit> = _connected.asSharedFlow()

    private fun initialState(): FirstRunServerUiState {
        val saved = serverSettingsStore.getBaseUrl()
        val validation = ServerUrlValidator.validate(saved)
        return FirstRunServerUiState(
            address = saved,
            warnings = validation.warnings,
            error = null,
            canReturnToLogin = validation.isValid && saved.isNotBlank()
        )
    }

    /** RED-only seam: the old screen has no in-flight cancellation. */
    fun cancelPendingConnection() {}

    fun updateAddress(value: String) {
        val validation = ServerUrlValidator.validate(value)
        _state.update {
            it.copy(
                address = value,
                warnings = validation.warnings,
                error = validation.reasonCode?.takeUnless { validation.isValid || value.isBlank() }
            )
        }
    }

    /** Re-entering this screen must reflect the currently persisted address. */
    fun reloadSavedAddress() {
        val saved = serverSettingsStore.getBaseUrl()
        val validation = ServerUrlValidator.validate(saved)
        _state.update {
            it.copy(
                address = saved,
                warnings = validation.warnings,
                error = null,
                canReturnToLogin = validation.isValid && saved.isNotBlank()
            )
        }
    }

    fun connectAndContinue() {
        if (_state.value.isBusy) return
        val validation = ServerUrlValidator.validate(_state.value.address)
        if (!validation.isValid) {
            _state.update { it.copy(error = validation.reasonCode ?: "invalid-api-url") }
            return
        }
        val target = validation.normalizedUrl
        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, error = null) }
            // L09 L60: a failed address commit must stop before probing or offering login.
            val saved = runCatching { serverSettingsStore.setBaseUrl(target) }.isSuccess
            if (!saved) {
                val persisted = ServerUrlValidator.validate(serverSettingsStore.getBaseUrl())
                _state.update {
                    it.copy(
                        isBusy = false,
                        error = "服务器地址无法保存，请重试。",
                        canReturnToLogin = persisted.isValid && persisted.normalizedUrl.isNotBlank(),
                    )
                }
                return@launch
            }
            _state.update { it.copy(canReturnToLogin = true) }
            val probeResult = try {
                connectionProbe.probe(target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e(TAG, "First-run server probe failed", failure)
                _state.update {
                    it.copy(isBusy = false, error = "无法连接服务器，请检查地址和网络。")
                }
                return@launch
            }
            if (!probeResult.supportsNativeLogin()) {
                _state.update {
                    it.copy(isBusy = false, error = probeResult.rejectionMessage())
                }
                return@launch
            }
            _state.update { it.copy(isBusy = false, error = null, canReturnToLogin = true) }
            _connected.tryEmit(Unit)
        }
    }

    private companion object {
        const val TAG = "FirstRunServer"
    }
}

private fun ConnectionProbeResult.supportsNativeLogin(): Boolean {
    return capabilities.mobileItemResultsV1 && outcome != ConnectionProbeOutcome.Blocked
}

private fun ConnectionProbeResult.rejectionMessage(): String {
    return when (failureKind) {
        ConnectionFailureKind.InvalidUrl -> "API 地址无效。"
        ConnectionFailureKind.Dns -> "无法解析服务器地址。"
        ConnectionFailureKind.Connect -> "无法连接服务器。"
        ConnectionFailureKind.Timeout -> "连接服务器超时。"
        ConnectionFailureKind.Tls -> "TLS 安全连接失败。"
        ConnectionFailureKind.Http -> safeMessage ?: "服务器返回了 HTTP 错误。"
        ConnectionFailureKind.WrongPath -> "API 路径不正确，请使用 /api/v1/ 地址。"
        ConnectionFailureKind.Unauthorized -> "服务器拒绝了当前会话，请重新登录。"
        ConnectionFailureKind.IncompatibleVersion -> safeMessage ?: "服务器版本不兼容。"
        null -> "无法连接服务器。"
    }
}

@Composable
fun FirstRunServerScreen(
    onConnected: () -> Unit = {},
    onBackToLogin: () -> Unit = {},
    viewModel: FirstRunServerViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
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
        OutlinedTextField(
            value = state.address,
            onValueChange = viewModel::updateAddress,
            modifier = Modifier.fillMaxWidth().testTag("first-run-server"),
            label = { Text("API 地址") },
            placeholder = { Text("https://pim.example.com/api/v1/") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                keyboardType = KeyboardType.Uri
            )
        )
        if (state.warnings.contains("real-device-localhost")) {
            Text(
                "真机上的 127.0.0.1 指向手机本机，通常无法连接你的服务器。",
                color = MaterialTheme.colorScheme.tertiary
            )
        }
        if (state.warnings.contains("cleartext-http")) {
            Text(
                "当前使用本机或模拟器开发地址的 HTTP 连接；正式服务器必须使用 HTTPS。",
                color = MaterialTheme.colorScheme.tertiary
            )
        }
        state.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("first-run-error"))
        }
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
                onClick = onBackToLogin,
                modifier = Modifier.testTag("first-run-back")
            ) {
                Text("返回登录")
            }
        }
        Text(
            "Android 只提供登录与令牌续期。首次管理员初始化及后续用户管理请在 Web 完成。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
