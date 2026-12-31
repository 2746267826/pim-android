package com.pim.core.auth

import com.pim.core.contract.AuthResponseApiResponse
import com.pim.core.contract.LoginRequest
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerBindingSnapshot
import com.pim.core.settings.ServerSessionCommitResult
import com.pim.core.settings.ServerSettingsStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

fun interface ServerBoundLoginTransport {
    suspend fun login(
        serverIdentity: String,
        request: LoginRequest
    ): AuthResponseApiResponse
}

sealed interface ServerBoundLoginResult {
    data object Success : ServerBoundLoginResult
    data object StaleServer : ServerBoundLoginResult
    data object SessionSaveFailed : ServerBoundLoginResult
    data class Failure(val error: Throwable) : ServerBoundLoginResult
}

@Singleton
class ServerBoundLoginCoordinator @Inject constructor(
    private val serverSettingsStore: ServerSettingsStore,
    private val tokenManager: TokenManager,
    private val transport: ServerBoundLoginTransport
) {
    suspend fun login(
        username: String,
        password: String,
        expectedServer: ServerBindingSnapshot? = serverSettingsStore.getServerBinding(),
        expectedIdentity: Long = tokenManager.sessionIdentityGeneration(),
        onSessionSaved: (Long) -> Unit = {},
    ): ServerBoundLoginResult {
        val serverUrl = serverSettingsStore.getBaseUrl()
        val serverIdentity = runCatching {
            PimServerEndpoints.from(serverUrl).trustedOrigin
        }.getOrElse { failure ->
            return ServerBoundLoginResult.Failure(failure)
        }
        if (expectedServer?.identity != serverIdentity || serverSettingsStore.getServerBinding() != expectedServer ||
            tokenManager.sessionIdentityGeneration() != expectedIdentity
        ) return ServerBoundLoginResult.StaleServer
        val response = try {
            transport.login(
                serverIdentity,
                LoginRequest(username = username.trim(), password = password)
            )
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            return ServerBoundLoginResult.Failure(failure)
        }
        val caller = currentCoroutineContext()
        caller.ensureActive()
        val auth = response.data
        if (response.code != 0 || auth == null) {
            return ServerBoundLoginResult.Failure(
                IllegalStateException(response.message.orEmpty().ifBlank { "Login failed" })
            )
        }

        var stale = false
        var committedGeneration: Long? = null
        return when (
            serverSettingsStore.commitSessionIfCurrentServer(serverIdentity) {
                val saved = if (serverSettingsStore.getServerBinding() != expectedServer) null
                else tokenManager.saveLoginIfCurrent(expectedIdentity) {
                    caller.ensureActive()
                    tokenManager.saveTokens(
                        auth.accessToken,
                        auth.refreshToken,
                        auth.expiresAt,
                        serverUrl,
                        auth.user.id,
                        auth.user.username
                    ).also { success ->
                        if (success) committedGeneration = tokenManager.sessionIdentityGeneration()
                    }
                }
                stale = saved == null
                saved == true
            }
        ) {
            ServerSessionCommitResult.Committed -> {
                serverSettingsStore.rememberLoginUsername(auth.user.username, serverIdentity)
                onSessionSaved(checkNotNull(committedGeneration))
                ServerBoundLoginResult.Success
            }
            ServerSessionCommitResult.ServerChanged -> ServerBoundLoginResult.StaleServer
            ServerSessionCommitResult.SaveFailed -> if (stale) ServerBoundLoginResult.StaleServer
                else ServerBoundLoginResult.SessionSaveFailed
            ServerSessionCommitResult.InvalidServer -> ServerBoundLoginResult.Failure(
                IllegalStateException("Captured server identity is invalid")
            )
        }
    }
}
