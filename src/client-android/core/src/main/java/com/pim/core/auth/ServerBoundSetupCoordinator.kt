package com.pim.core.auth

import com.pim.core.contract.SetupInitializeRequest
import com.pim.core.contract.SetupStatusResponse
import com.pim.core.contract.StringApiResponse
import com.pim.core.settings.PimServerEndpoints
import kotlinx.coroutines.CancellationException

data class SetupServerBinding(
    val identity: String,
    val generation: Long
)

fun interface SetupServerIdentitySource {
    /** 原子返回当前 trusted origin 与换服代次；地址无效时返回 null，由协调器 fail-closed。 */
    fun currentServerBinding(): SetupServerBinding?
}

interface ServerBoundSetupTransport {
    suspend fun getStatus(serverIdentity: String): SetupStatusResponse

    suspend fun initialize(
        serverIdentity: String,
        request: SetupInitializeRequest
    ): StringApiResponse
}

sealed interface ServerBoundSetupResult<out T> {
    data class Success<T>(val value: T) : ServerBoundSetupResult<T>
    data object InvalidServer : ServerBoundSetupResult<Nothing>
    data object StaleServer : ServerBoundSetupResult<Nothing>
    data class InvalidRequest(val field: String) : ServerBoundSetupResult<Nothing>
    data class Failure(val error: Throwable) : ServerBoundSetupResult<Nothing>
}

/**
 * Q01 首启 setup 的服务器绑定层。
 *
 * 请求开始前捕获当前 trusted origin 与服务器代次，请求结束后两者都必须一致；期间即使
 * 服务器从 A 切到 B 再切回 A，代次也已前进，响应会被丢弃并返回
 * [ServerBoundSetupResult.StaleServer]，避免把旧服务器上的结果用于新配置。
 * 传输层由 [ApiClientProvider] 的匿名客户端实现，不携带任何已有账号令牌。
 */
class ServerBoundSetupCoordinator(
    private val serverIdentitySource: SetupServerIdentitySource,
    private val transport: ServerBoundSetupTransport
) {
    suspend fun getStatus(): ServerBoundSetupResult<SetupStatusResponse> =
        boundCall { serverIdentity -> transport.getStatus(serverIdentity) }

    suspend fun initialize(
        request: SetupInitializeRequest
    ): ServerBoundSetupResult<StringApiResponse> {
        invalidField(request)?.let { field ->
            return ServerBoundSetupResult.InvalidRequest(field)
        }
        return boundCall { serverIdentity -> transport.initialize(serverIdentity, request) }
    }

    private suspend fun <T> boundCall(
        call: suspend (serverIdentity: String) -> T
    ): ServerBoundSetupResult<T> {
        val captured = serverIdentitySource.currentServerBinding()
            ?: return ServerBoundSetupResult.InvalidServer
        val normalized = runCatching {
            PimServerEndpoints.normalizeTrustedOrigin(captured.identity)
        }.getOrNull() ?: return ServerBoundSetupResult.InvalidServer
        // 只接受已经是规范 trusted origin 的单个明确服务器；带路径/凭据/查询的地址一律拒绝。
        if (normalized != captured.identity) return ServerBoundSetupResult.InvalidServer

        val value = try {
            call(normalized)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            return ServerBoundSetupResult.Failure(failure)
        }

        val current = runCatching {
            serverIdentitySource.currentServerBinding()
        }.getOrNull()
        if (current == null ||
            current.identity != normalized ||
            current.generation != captured.generation
        ) {
            return ServerBoundSetupResult.StaleServer
        }
        return ServerBoundSetupResult.Success(value)
    }

    private fun invalidField(request: SetupInitializeRequest): String? {
        if (request.token.isBlank() || request.token.length > TOKEN_MAX_LENGTH) return "token"
        if (request.username.isBlank() || request.username.length > USERNAME_MAX_LENGTH) return "username"
        if (request.password.length !in PASSWORD_MIN_LENGTH..PASSWORD_MAX_LENGTH) {
            return "password"
        }
        return null
    }

    private companion object {
        const val TOKEN_MAX_LENGTH = 128
        const val USERNAME_MAX_LENGTH = 50
        const val PASSWORD_MIN_LENGTH = 8
        const val PASSWORD_MAX_LENGTH = 100
    }
}
