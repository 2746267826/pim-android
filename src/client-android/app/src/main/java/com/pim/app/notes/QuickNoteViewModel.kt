package com.pim.app.notes

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.status.ConnectionProbeOutcome
import com.pim.app.status.ConnectionProbeService
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginResult
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import com.pim.core.settings.ServerUrlValidator
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import timber.log.Timber

@HiltViewModel
internal class QuickNoteViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    private val coordinator: QuickNoteCoordinator,
    private val settings: ServerSettingsStore,
    private val sessions: TokenManager,
    private val probe: ConnectionProbeService,
    private val login: ServerBoundLoginCoordinator,
) : ViewModel() {
    private val request = coordinator.begin(saved[REQUEST]).also { saved[REQUEST] = it }
    private val mutableResult = MutableStateFlow<QuickNoteResult>(QuickNoteResult.Working)
    val result = mutableResult.asStateFlow()
    private var action: Job? = null
    private var loginServer = settings.getServerBinding()
    private var loginIdentity = sessions.sessionIdentityGeneration()
    val serverUrl get() = settings.getBaseUrl()

    init {
        if (saved.get<Boolean>(CONNECTING) == true || loginServer == null) editServer() else retry()
    }

    fun editServer() {
        saved[CONNECTING] = true
        mutableResult.value = QuickNoteResult.Server()
    }

    fun connect(address: String) = runAction("connect") {
        val validation = ServerUrlValidator.validate(address)
        if (!validation.isValid) {
            return@runAction QuickNoteResult.Server("请输入有效的 HTTPS 服务器地址，路径为 /api/v1/。")
        }
        val identity = sessions.sessionIdentityGeneration()
        var problem: String? = null
        val connected = try {
            withContext(Dispatchers.IO) {
                settings.connectForLogin(validation.normalizedUrl, identity) { candidate ->
                    val response = probe.probeNativeServer(candidate)
                    if (response.outcome != ConnectionProbeOutcome.Reachable) {
                        problem = response.safeMessage ?: "无法连接 PIM 服务器，请检查地址和网络。"
                    }
                    problem == null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            return@runAction QuickNoteResult.Server("无法保存服务器地址，请检查本机存储后重试。")
        }
        if (!connected || settings.getBaseUrl() != validation.normalizedUrl) {
            return@runAction QuickNoteResult.Server(problem ?: "账号或服务器已更换，请确认地址后重新连接。")
        }
        saved[CONNECTING] = false
        coordinator.prepare(request)
    }

    fun signIn(username: String, secret: String) = runAction("login") {
        var signedInGeneration: Long? = null
        val response = withContext(Dispatchers.IO) {
            login.login(username, secret, loginServer, loginIdentity) { signedInGeneration = it }
        }
        when (response) {
            ServerBoundLoginResult.Success -> coordinator.prepare(request, checkNotNull(signedInGeneration))
            ServerBoundLoginResult.StaleServer -> QuickNoteResult.Retry("账号或服务器已变化，请重新确认当前登录状态。")
            ServerBoundLoginResult.SessionSaveFailed -> QuickNoteResult.Login("无法安全保存登录信息，请检查设备存储。", username)
            is ServerBoundLoginResult.Failure -> QuickNoteResult.Login(loginError(response.error), username)
        }
    }

    fun resume() {
        if (result.value is QuickNoteResult.Login &&
            (loginServer != settings.getServerBinding() || loginIdentity != sessions.sessionIdentityGeneration())
        ) retry()
    }

    fun retry() = runAction("prepare") {
        if (settings.getServerBinding() == null || saved.get<Boolean>(CONNECTING) == true) QuickNoteResult.Server()
        else coordinator.prepare(request)
    }

    fun open(ready: QuickNoteResult.Ready, launch: (String) -> Unit) {
        publish(coordinator.open(ready, launch))
    }

    fun cancel() {
        action?.cancel()
        coordinator.cancel(request)
        mutableResult.value = QuickNoteResult.Done
    }

    override fun onCleared() {
        cancel()
    }

    private fun runAction(stage: String, perform: suspend () -> QuickNoteResult) {
        if (action?.isActive == true || result.value == QuickNoteResult.Done) return
        mutableResult.value = QuickNoteResult.Working
        action = viewModelScope.launch {
            val next = try {
                perform()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.w("Quick note %s failed (%s)", stage, error.javaClass.simpleName)
                QuickNoteResult.Retry("新建笔记暂时遇到问题，请重试。")
            }
            if (next is QuickNoteResult.Server || next is QuickNoteResult.Login || next is QuickNoteResult.Retry) {
                Timber.i("Quick note %s returned to %s", stage, next.javaClass.simpleName)
            }
            publish(next)
        }
    }

    private fun publish(next: QuickNoteResult) {
        if (next is QuickNoteResult.Login) {
            loginServer = settings.getServerBinding()
            loginIdentity = sessions.sessionIdentityGeneration()
        }
        mutableResult.value = next
    }

    private fun loginError(error: Throwable): String = when (error) {
        is HttpException -> when (error.code()) {
            400, 401 -> "用户名或邮箱与密码不匹配，请重试。"
            403 -> "当前账号已停用或无权登录。"
            429 -> "登录尝试过多，请稍后再试。"
            else -> "服务器暂时无法完成登录，请稍后重试。"
        }
        is IOException -> "无法连接服务器，请检查网络后重试。"
        else -> "登录失败，请检查账号和密码后重试。"
    }

    private companion object {
        const val REQUEST = "quickNoteRequest"
        const val CONNECTING = "quickNoteConnecting"
    }
}
