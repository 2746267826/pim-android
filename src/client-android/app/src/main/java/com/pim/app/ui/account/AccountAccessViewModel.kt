package com.pim.app.ui.account

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.status.ConnectionProbeOutcome
import com.pim.app.status.ConnectionProbeService
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginResult
import com.pim.core.auth.TokenManager
import com.pim.core.contract.AdminUserDto
import com.pim.core.contract.CreateUserRequest
import com.pim.core.contract.UpdateUserRoleRequest
import com.pim.core.contract.UpdateUserStatusRequest
import com.pim.core.network.ApiService
import com.pim.core.settings.ServerSettingsStore
import com.pim.core.settings.ServerUrlValidator
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import retrofit2.HttpException

data class AccountAccessUiState(
    val serverAddress: String = "",
    val addressDraft: String = "",
    val addressWarnings: Set<String> = emptySet(),
    val addressError: String? = null,
    val isServerConfigured: Boolean = false,
    val hasCurrentSession: Boolean = false,
    val rememberedUsername: String = "",
    val isBusy: Boolean = false,
    val status: String? = null,
    val adminUsers: List<AdminUserDto>? = null,
    val adminStatus: String? = null,
    val isLoadingAdminUsers: Boolean = false,
    val isAdminOperationBusy: Boolean = false,
    val isCreateUserFormVisible: Boolean = false,
)

@HiltViewModel
class AccountAccessViewModel @Inject constructor(
    private val serverSettingsStore: ServerSettingsStore,
    private val tokenManager: TokenManager,
    private val loginCoordinator: ServerBoundLoginCoordinator,
    private val connectionProbeService: ConnectionProbeService,
    private val api: ApiService,
) : ViewModel() {
    @Volatile
    private var serverConnectFailureObserverForTest: ((Throwable) -> Unit)? = null

    private val initialAddress = serverSettingsStore.getBaseUrl()
    private val initialAddressValidation = ServerUrlValidator.validate(initialAddress)
    private val _state = MutableStateFlow(
        AccountAccessUiState(
            serverAddress = initialAddress,
            addressDraft = initialAddress,
            addressWarnings = initialAddressValidation.warnings,
            addressError = initialAddressValidation.reasonCode
                ?.takeUnless { initialAddressValidation.isValid },
            isServerConfigured = initialAddress.isNotBlank(),
            hasCurrentSession = hasSessionForCurrentServer(),
            rememberedUsername = serverSettingsStore.getLastLoginUsername().orEmpty(),
        )
    )
    val state: StateFlow<AccountAccessUiState> = _state.asStateFlow()

    private var observedAddress = initialAddress
    private var observedSessionIdentity = tokenManager.snapshot().sessionIdentity
    private var observedSessionGeneration = tokenManager.sessionIdentityGeneration()

    init {
        viewModelScope.launch {
            combine(serverSettingsStore.serverBindingChanges, tokenManager.sessionIdentityChanges) { _, _ -> Unit }
                .collect { refreshCurrentSession() }
        }
    }

    fun updateAddressDraft(value: String) {
        val validation = ServerUrlValidator.validate(value)
        _state.update {
            it.copy(
                addressDraft = value,
                addressWarnings = validation.warnings,
                addressError = validation.reasonCode?.takeUnless { validation.isValid },
                status = null,
            )
        }
    }

    fun connectServer() {
        if (_state.value.isBusy) return
        val validation = ServerUrlValidator.validate(_state.value.addressDraft)
        if (!validation.isValid) {
            _state.update {
                it.copy(
                    addressWarnings = validation.warnings,
                    addressError = validation.reasonCode,
                    status = "请输入有效的服务器 API 地址。",
                )
            }
            return
        }

        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, status = "正在连接服务器…") }
            var probeMessage: String? = null
            try {
                val connected = serverSettingsStore.connectForLogin(validation.normalizedUrl) { candidate ->
                    val result = connectionProbeService.probeNativeServer(candidate)
                    probeMessage = result.safeMessage
                    result.outcome == ConnectionProbeOutcome.Reachable
                }
                if (!connected) {
                    _state.update {
                        it.copy(
                            isBusy = false,
                            status = probeMessage ?: "服务器地址或登录状态已变化，请重试。",
                        )
                    }
                } else {
                    refreshCurrentSession()
                    _state.update {
                        it.copy(
                            addressDraft = validation.normalizedUrl,
                            isBusy = false,
                            status = if (it.hasCurrentSession) "服务器连接成功，当前会话仍有效。"
                                else "服务器连接成功，请登录。",
                        )
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                serverConnectFailureObserverForTest?.invoke(failure)
                _state.update {
                    it.copy(isBusy = false, status = probeMessage ?: "无法连接服务器，请检查地址和网络。")
                }
            }
        }
    }

    internal fun observeServerConnectFailureForTest(observer: ((Throwable) -> Unit)?) {
        serverConnectFailureObserverForTest = observer
    }

    fun login(username: String, password: String) {
        val account = username.trim()
        if (account.isBlank() || password.isBlank()) {
            _state.update { it.copy(status = "请输入用户名或邮箱和密码。") }
            return
        }
        val confirmedAddress = serverSettingsStore.getBaseUrl()
        val binding = serverSettingsStore.getServerBinding()
        val draft = ServerUrlValidator.validate(_state.value.addressDraft)
        if (binding == null || confirmedAddress != _state.value.serverAddress ||
            !draft.isValid || draft.normalizedUrl != confirmedAddress
        ) {
            _state.update { it.copy(status = "请先连接并保存当前服务器地址。") }
            return
        }
        if (_state.value.isBusy) return

        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, status = "正在登录…") }
            try {
                when (val result = loginCoordinator.login(account, password)) {
                    ServerBoundLoginResult.Success -> {
                        refreshCurrentSession()
                        _state.update { it.copy(isBusy = false, status = "登录成功。") }
                    }
                    ServerBoundLoginResult.StaleServer -> {
                        _state.update { it.copy(isBusy = false, status = "登录期间服务器地址已变化，请重试。") }
                    }
                    ServerBoundLoginResult.SessionSaveFailed -> {
                        _state.update { it.copy(isBusy = false, status = "登录凭据无法安全保存，请检查设备存储。") }
                    }
                    is ServerBoundLoginResult.Failure -> {
                        _state.update { it.copy(isBusy = false, status = loginFailureMessage(result.error)) }
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                _state.update { it.copy(isBusy = false, status = loginFailureMessage(failure)) }
            }
        }
    }

    fun logout() {
        if (_state.value.isBusy) return
        if (!tokenManager.clear()) {
            _state.update { it.copy(status = "退出失败：安全存储暂时不可用。") }
            return
        }
        refreshCurrentSession()
        _state.update { it.copy(status = "已退出登录。") }
    }

    fun showCreateUserForm(show: Boolean) {
        _state.update { it.copy(isCreateUserFormVisible = show) }
    }

    fun loadAdminUsers() {
        if (_state.value.isLoadingAdminUsers || _state.value.isAdminOperationBusy) return
        val session = captureCurrentSession() ?: run {
            _state.update { it.copy(adminStatus = "请先登录后再管理用户。") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isLoadingAdminUsers = true, adminStatus = null) }
            try {
                val response = api.getAdminUsers()
                if (isCurrentSession(session)) {
                    check(response.code == 0) { "服务器未接受用户列表请求。" }
                    val users = response.data ?: error("服务器未返回用户列表。")
                    _state.update {
                        it.copy(adminUsers = users, isLoadingAdminUsers = false, adminStatus = null)
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (isCurrentSession(session)) {
                    _state.update {
                        it.copy(isLoadingAdminUsers = false, adminStatus = adminFailureMessage(failure))
                    }
                }
            }
        }
    }

    fun createAdminUser(username: String, email: String, password: String, displayName: String, role: String) {
        val normalizedUsername = username.trim()
        val normalizedEmail = email.trim()
        if (normalizedUsername.isBlank() || normalizedEmail.isBlank() || password.isBlank()) {
            _state.update { it.copy(adminStatus = "请填写用户名、邮箱和密码。") }
            return
        }
        runAdminOperation {
            val response = api.createAdminUser(
                CreateUserRequest(
                    username = normalizedUsername,
                    email = normalizedEmail,
                    password = password,
                    displayName = displayName.trim().ifBlank { null },
                    role = role,
                )
            )
            check(response.code == 0 && response.data != null) { "服务器未确认账号创建结果。" }
            "账号已创建。"
        }
    }

    fun updateAdminUserRole(userId: String, role: String) {
        runAdminOperation {
            val response = api.updateAdminUserRole(userId, UpdateUserRoleRequest(role))
            check(response.code == 0 && response.data != null) { "服务器未确认用户角色更新结果。" }
            "用户角色已更新。"
        }
    }

    fun updateAdminUserStatus(userId: String, isActive: Boolean) {
        runAdminOperation {
            val response = api.updateAdminUserStatus(userId, UpdateUserStatusRequest(isActive))
            check(response.code == 0 && response.data != null) { "服务器未确认账号状态更新结果。" }
            if (isActive) "账号已启用。" else "账号已停用。"
        }
    }

    private fun runAdminOperation(operation: suspend () -> String) {
        if (_state.value.isAdminOperationBusy || _state.value.isLoadingAdminUsers) return
        val session = captureCurrentSession() ?: run {
            _state.update { it.copy(adminStatus = "请先登录后再管理用户。") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isAdminOperationBusy = true, adminStatus = null) }
            try {
                val successMessage = operation()
                if (isCurrentSession(session)) {
                    _state.update { it.copy(isAdminOperationBusy = false, adminStatus = successMessage) }
                    loadAdminUsers()
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (isCurrentSession(session)) {
                    _state.update {
                        it.copy(isAdminOperationBusy = false, adminStatus = adminFailureMessage(failure))
                    }
                }
            }
        }
    }

    private fun refreshCurrentSession() {
        val confirmedAddress = serverSettingsStore.getBaseUrl()
        val sessionSnapshot = tokenManager.snapshot()
        val sessionIdentity = sessionSnapshot.sessionIdentity
        val sessionGeneration = tokenManager.sessionIdentityGeneration()
        val accountChanged = sessionIdentity != observedSessionIdentity ||
            sessionGeneration != observedSessionGeneration || confirmedAddress != observedAddress
        if (accountChanged) {
            observedSessionIdentity = sessionIdentity
            observedSessionGeneration = sessionGeneration
            observedAddress = confirmedAddress
        }
        _state.update { current ->
            current.copy(
                serverAddress = confirmedAddress,
                addressDraft = if (accountChanged && current.addressDraft == current.serverAddress) {
                    confirmedAddress
                } else current.addressDraft,
                isServerConfigured = confirmedAddress.isNotBlank(),
                hasCurrentSession = hasSessionForCurrentServer(),
                rememberedUsername = serverSettingsStore.getLastLoginUsername().orEmpty(),
                adminUsers = if (accountChanged) null else current.adminUsers,
                adminStatus = if (accountChanged) null else current.adminStatus,
                isLoadingAdminUsers = if (accountChanged) false else current.isLoadingAdminUsers,
                isAdminOperationBusy = if (accountChanged) false else current.isAdminOperationBusy,
                isCreateUserFormVisible = if (accountChanged) false else current.isCreateUserFormVisible,
            )
        }
    }

    private fun hasSessionForCurrentServer(): Boolean {
        val binding = serverSettingsStore.getServerBinding() ?: return false
        val snapshot = tokenManager.snapshot()
        return snapshot.tokens != null && snapshot.serverIdentity == binding.identity
    }

    private fun captureCurrentSession(): CapturedSession? {
        if (!hasSessionForCurrentServer()) return null
        val snapshot = tokenManager.snapshot()
        val identity = snapshot.sessionIdentity ?: return null
        val serverIdentity = snapshot.serverIdentity ?: return null
        return CapturedSession(identity, serverIdentity, tokenManager.sessionIdentityGeneration())
    }

    private fun isCurrentSession(expected: CapturedSession): Boolean {
        val current = tokenManager.snapshot()
        val binding = serverSettingsStore.getServerBinding()
        return tokenManager.sessionIdentityGeneration() == expected.generation &&
            current.sessionIdentity == expected.identity &&
            current.serverIdentity == expected.serverIdentity &&
            binding?.identity == expected.serverIdentity
    }

    private fun loginFailureMessage(failure: Throwable): String = when (failure) {
        is HttpException -> when (failure.code()) {
            401 -> "用户名或密码不正确，请重试。"
            403 -> "账号已停用或当前账号无权登录。"
            429 -> "尝试次数过多，请稍后重试。"
            else -> "登录请求失败，请检查服务器后重试。"
        }
        else -> failure.message?.takeIf { it.isNotBlank() } ?: "登录失败，请检查账号与网络后重试。"
    }

    private fun adminFailureMessage(failure: Throwable): String = when (failure) {
        is HttpException -> when (failure.code()) {
            401 -> "登录已失效，请重新登录。"
            403 -> "仅管理员可管理用户。"
            404 -> "用户不存在或已变化，请刷新列表。"
            400, 409 -> "服务器未接受操作，请检查输入或管理员保护规则。"
            else -> "用户管理请求失败，请重试。"
        }
        else -> "网络暂不可用或用户管理失败，请重试。"
    }

    private data class CapturedSession(
        val identity: String,
        val serverIdentity: String,
        val generation: Long,
    )
}
