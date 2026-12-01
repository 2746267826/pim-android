package com.pim.app.ui.root

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginResult
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import retrofit2.HttpException

data class LoginUiState(
    val serverAddress: String = "",
    val username: String = "",
    val password: String = "",
    val showPassword: Boolean = false,
    val isBusy: Boolean = false,
    val error: String? = null
)

@HiltViewModel
class LoginViewModel @Inject constructor(
    private val serverSettingsStore: ServerSettingsStore,
    private val loginCoordinator: ServerBoundLoginCoordinator
) : ViewModel() {
    private val _state = MutableStateFlow(
        LoginUiState(
            serverAddress = serverSettingsStore.getBaseUrl(),
            username = serverSettingsStore.getLastLoginUsername().orEmpty()
        )
    )
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    fun updateUsername(value: String) {
        _state.update { it.copy(username = value, error = null) }
    }

    fun updatePassword(value: String) {
        _state.update { it.copy(password = value, error = null) }
    }

    fun togglePasswordVisibility() {
        _state.update { it.copy(showPassword = !it.showPassword) }
    }

    /** Re-entering this screen must reflect the server and account chosen last. */
    fun reloadServerState() {
        val address = serverSettingsStore.getBaseUrl()
        val lastUsername = serverSettingsStore.getLastLoginUsername().orEmpty()
        _state.update { current ->
            val serverChanged = current.serverAddress != address
            current.copy(
                serverAddress = address,
                username = if (serverChanged) lastUsername else current.username.ifBlank { lastUsername },
                password = if (serverChanged) "" else current.password,
                error = if (serverChanged) null else current.error
            )
        }
    }

    fun login() {
        val current = _state.value
        if (current.isBusy) return
        if (current.username.isBlank() || current.password.isBlank()) {
            _state.update { it.copy(error = "请输入用户名和密码。") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, error = null) }
            val result = try {
                loginCoordinator.login(current.username, current.password)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { it.copy(isBusy = false, error = loginError(failure)) }
                return@launch
            }
            when (result) {
                ServerBoundLoginResult.Success -> {
                    _state.update { it.copy(isBusy = false, password = "", error = null) }
                }
                ServerBoundLoginResult.StaleServer -> {
                    _state.update {
                        it.copy(isBusy = false, error = "登录期间服务器地址已更改，请重新连接。")
                    }
                }
                ServerBoundLoginResult.SessionSaveFailed -> {
                    _state.update {
                        it.copy(isBusy = false, error = "登录凭据无法安全保存，请重试。")
                    }
                }
                is ServerBoundLoginResult.Failure -> {
                    _state.update { it.copy(isBusy = false, error = loginError(result.error)) }
                }
            }
        }
    }
}

private fun loginError(failure: Throwable): String {
    return when (failure) {
        is HttpException -> when (failure.code()) {
            401 -> "用户名或密码不正确。"
            403 -> "账号已停用或没有登录权限。"
            429 -> "登录尝试过多，请稍后重试。"
            else -> "登录失败（HTTP ${failure.code()}），请重试。"
        }
        is IOException -> "无法连接服务器，请检查网络。当前登录状态保持不变。"
        else -> failure.message?.takeIf { it.isNotBlank() }?.take(200) ?: "登录失败，请重试。"
    }
}

@Composable
fun LoginScreen(
    onChangeServer: () -> Unit,
    viewModel: LoginViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        viewModel.reloadServerState()
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp)
            .testTag("login-screen"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("登录", style = MaterialTheme.typography.headlineMedium)
        Text(
            state.serverAddress.ifBlank { "尚未配置服务器" },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("login-server")
        )
        OutlinedTextField(
            value = state.username,
            onValueChange = viewModel::updateUsername,
            modifier = Modifier.fillMaxWidth().testTag("login-username"),
            label = { Text("用户名或邮箱") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None)
        )
        OutlinedTextField(
            value = state.password,
            onValueChange = viewModel::updatePassword,
            modifier = Modifier.fillMaxWidth().testTag("login-password"),
            label = { Text("密码") },
            singleLine = true,
            visualTransformation = if (state.showPassword) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                keyboardType = KeyboardType.Password
            ),
            trailingIcon = {
                IconButton(
                    onClick = viewModel::togglePasswordVisibility,
                    modifier = Modifier.testTag("login-password-toggle")
                ) {
                    Icon(
                        if (state.showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (state.showPassword) "隐藏密码" else "显示密码"
                    )
                }
            }
        )
        state.error?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("login-error")
            )
        }
        Button(
            onClick = viewModel::login,
            enabled = !state.isBusy && state.username.isNotBlank() && state.password.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("login-submit")
        ) {
            Text(if (state.isBusy) "登录中" else "登录")
        }
        Text(
            "已有有效登录会自动恢复；断网时保留原会话并使用本机缓存。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            TextButton(
                onClick = onChangeServer,
                modifier = Modifier.testTag("login-change-server")
            ) {
                Text("更换服务器")
            }
        }
    }
}
