package com.pim.core.settings

import android.content.Context
import android.content.SharedPreferences
import com.pim.core.auth.AuthSessionStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ServerSessionCommitResult {
    Committed,
    ServerChanged,
    SaveFailed,
    InvalidServer
}

data class ServerBindingSnapshot(
    val identity: String,
    val generation: Long
)

private data class ConfirmedServerState(
    val baseUrl: String,
    val generation: Long,
    val identity: String?
) {
    val binding: ServerBindingSnapshot?
        get() = identity?.let { ServerBindingSnapshot(it, generation) }
}

@Singleton
class ServerSettingsStore @Inject constructor(
    @ApplicationContext context: Context,
    private val authSessionStore: AuthSessionStore
) {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var confirmedState: ConfirmedServerState = loadConfirmedState()
    private var setupBindingUnavailable: Boolean = false
    private val serverChanges = MutableStateFlow(confirmedState.generation)

    /** Changes only after a server address has been persisted and confirmed. */
    val changeFlow: StateFlow<Long> = serverChanges.asStateFlow()

    @Synchronized
    fun getBaseUrl(): String {
        return confirmedState.baseUrl
    }

    /**
     * 原子读取当前 trusted origin 与服务器代次。
     *
     * 只返回最后一次确认写盘成功的绑定。Android 的同步 commit 失败时可能已经更新进程内
     * 映射，因此这里不能直接读 SharedPreferences；回滚也无法确认时返回 null，由 setup
     * 调用方 fail-closed。
     */
    @Synchronized
    fun getServerBinding(): ServerBindingSnapshot? {
        if (setupBindingUnavailable) return null
        return confirmedState.binding
    }

    @Synchronized
    fun setBaseUrl(baseUrl: String): String {
        return saveServer(validatedBaseUrl(baseUrl), clearAfterSave = false)
    }

    /** Restore the unconfigured state in both preferences and the confirmed in-memory binding. */
    @Synchronized
    fun clearBaseUrl() {
        saveServer(null, clearAfterSave = false)
    }

    /** Stage a first-run address without exposing an unverified target to authenticated clients. */
    suspend fun connectForLogin(baseUrl: String, checkApi: suspend (String) -> Boolean): Boolean =
        connectForLogin(baseUrl, authSessionStore.sessionIdentityGeneration(), checkApi)

    suspend fun connectForLogin(
        baseUrl: String,
        expectedIdentityGeneration: Long,
        checkApi: suspend (String) -> Boolean,
    ): Boolean {
        val normalized = validatedBaseUrl(baseUrl)
        val caller = currentCoroutineContext()
        val previous = synchronized(this) {
            caller.ensureActive()
            check(prefs.edit().putString(KEY_LOGIN_CANDIDATE, normalized).commit()) {
                "Could not persist the candidate API address"
            }
            confirmedState
        }
        if (!checkApi(normalized)) return false
        return synchronized(this) {
            caller.ensureActive()
            if (confirmedState != previous || prefs.getString(KEY_LOGIN_CANDIDATE, null) != normalized) {
                return@synchronized false
            }
            authSessionStore.runIfIdentityGeneration(expectedIdentityGeneration) {
                saveServer(normalized, clearAfterSave = true)
                true
            }
        }
    }

    private fun validatedBaseUrl(baseUrl: String): String {
        val validation = ServerUrlValidator.validate(baseUrl)
        require(validation.isValid) {
            "API address is not configured or invalid: ${validation.reasonCode ?: "unknown"}"
        }
        return validation.normalizedUrl
    }

    private fun saveServer(normalized: String?, clearAfterSave: Boolean): String {
        val serverIdentity = normalized?.let { PimServerEndpoints.from(it).trustedOrigin }
        if (!clearAfterSave) invalidateSessionBoundToAnotherServer(serverIdentity)
        val nextGeneration = confirmedState.generation + 1
        val committed = prefs.edit()
            .remove(KEY_LOGIN_CANDIDATE)
            .putString(KEY_SERVER_BASE_URL, normalized)
            .putLong(KEY_SERVER_GENERATION, nextGeneration)
            .commit()
        if (!committed) {
            rollbackOrPoisonConfirmedState()
            throw IllegalStateException("API address could not be persisted")
        }
        if (clearAfterSave) {
            try {
                invalidateSessionBoundToAnotherServer(serverIdentity)
            } catch (failure: Exception) {
                rollbackOrPoisonConfirmedState()
                throw failure
            }
        }
        confirmedState = ConfirmedServerState(
            baseUrl = normalized.orEmpty(),
            generation = nextGeneration,
            identity = serverIdentity
        )
        setupBindingUnavailable = false
        serverChanges.value = nextGeneration
        return confirmedState.baseUrl
    }

    @Synchronized
    fun getLastLoginUsername(): String? {
        val identity = getServerBinding()?.identity ?: return null
        if (prefs.getString(KEY_LAST_LOGIN_SERVER, null) != identity) return null
        return prefs.getString(KEY_LAST_LOGIN_USERNAME, null)?.takeIf(String::isNotBlank)
    }

    @Synchronized
    fun rememberLoginUsername(username: String, serverIdentity: String) {
        val normalizedIdentity = runCatching {
            PimServerEndpoints.normalizeTrustedOrigin(serverIdentity)
        }.getOrNull() ?: return
        val normalizedUsername = username.trim().take(50)
        if (normalizedUsername.isBlank()) return
        prefs.edit()
            .putString(KEY_LAST_LOGIN_USERNAME, normalizedUsername)
            .putString(KEY_LAST_LOGIN_SERVER, normalizedIdentity)
            .apply()
    }

    @Synchronized
    fun saveSessionIfCurrentServer(
        expectedServerIdentity: String,
        saveSession: () -> Boolean
    ): Boolean {
        return commitSessionIfCurrentServer(expectedServerIdentity, saveSession) ==
            ServerSessionCommitResult.Committed
    }

    @Synchronized
    fun commitSessionIfCurrentServer(
        expectedServerIdentity: String,
        saveSession: () -> Boolean
    ): ServerSessionCommitResult {
        val normalizedIdentity = runCatching {
            PimServerEndpoints.normalizeTrustedOrigin(expectedServerIdentity)
        }.getOrNull() ?: return ServerSessionCommitResult.InvalidServer
        val currentIdentity = runCatching {
            PimServerEndpoints.from(getBaseUrl()).trustedOrigin
        }.getOrNull() ?: return ServerSessionCommitResult.InvalidServer
        if (currentIdentity != normalizedIdentity) {
            return ServerSessionCommitResult.ServerChanged
        }
        return if (saveSession()) {
            ServerSessionCommitResult.Committed
        } else {
            ServerSessionCommitResult.SaveFailed
        }
    }

    private fun invalidateSessionBoundToAnotherServer(serverIdentity: String?) {
        val current = authSessionStore.snapshot()
        if (current.tokens == null || current.serverIdentity == serverIdentity) return
        if (!authSessionStore.clear()) {
            throw IllegalStateException("Existing authentication session could not be cleared")
        }
    }

    private fun rollbackOrPoisonConfirmedState() {
        val previous = confirmedState
        val rolledBack = prefs.edit()
            .putString(KEY_SERVER_BASE_URL, previous.baseUrl)
            .putLong(KEY_SERVER_GENERATION, previous.generation)
            .commit()
        setupBindingUnavailable = !rolledBack
    }

    private fun loadConfirmedState(): ConfirmedServerState {
        val baseUrl = normalizeBaseUrl(prefs.getString(KEY_SERVER_BASE_URL, DEFAULT_BASE_URL))
        val generation = prefs.getLong(KEY_SERVER_GENERATION, 0L)
        val identity = runCatching {
            PimServerEndpoints.from(baseUrl).trustedOrigin
        }.getOrNull()
        return ConfirmedServerState(
            baseUrl = baseUrl,
            generation = generation,
            identity = identity
        )
    }

    companion object {
        const val DEFAULT_BASE_URL = ""
        const val KEY_SERVER_BASE_URL = "server_base_url"
        private const val PREFS_NAME = "pim_server_settings"
        private const val KEY_SERVER_GENERATION = "server_generation"
        private const val KEY_LOGIN_CANDIDATE = "login_server_candidate"
        private const val KEY_LAST_LOGIN_USERNAME = "last_login_username"
        private const val KEY_LAST_LOGIN_SERVER = "last_login_server"

        fun normalizeBaseUrl(value: String?): String {
            return ServerUrlValidator.validate(value).normalizedUrl
        }
    }
}
