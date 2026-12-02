package com.pim.core.settings

import android.content.Context
import android.content.SharedPreferences
import com.pim.core.auth.AuthSessionStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ServerSessionCommitResult {
    Committed,
    ServerChanged,
    SaveFailed,
    InvalidServer
}

class ServerSessionClearException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

class ServerAddressCommitException(
    message: String,
    val memoryRolledBack: Boolean,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

@Singleton
class ServerSettingsStore @Inject constructor(
    @ApplicationContext context: Context,
    private val authSessionStore: AuthSessionStore
) {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val revisions = MutableStateFlow(0L)

    /**
     * Bumped whenever the persisted server address changes. The root session gate
     * uses it to leave/enter the first-run and login screens without a restart.
     */
    val changeFlow: StateFlow<Long> = revisions.asStateFlow()

    @Synchronized
    fun getBaseUrl(): String {
        return normalizeBaseUrl(prefs.getString(KEY_SERVER_BASE_URL, DEFAULT_BASE_URL))
    }

    @Synchronized
    fun setBaseUrl(baseUrl: String): String {
        val validation = ServerUrlValidator.validate(baseUrl)
        require(validation.isValid) {
            "API address is not configured or invalid: ${validation.reasonCode ?: "unknown"}"
        }
        val normalized = validation.normalizedUrl
        val serverIdentity = PimServerEndpoints.from(normalized).trustedOrigin
        val previousUrl = getBaseUrl()
        val committed = prefs.edit()
            .putString(KEY_SERVER_BASE_URL, normalized)
            .commit()
        if (!committed) {
            // Android 14's SharedPreferencesImpl calls commitToMemory() before the disk
            // write. A false result therefore does not mean the process still sees the old
            // target. Restore the previous value before this failure can leak into readers.
            val rolledBack = prefs.edit()
                .apply {
                    if (previousUrl.isBlank()) remove(KEY_SERVER_BASE_URL)
                    else putString(KEY_SERVER_BASE_URL, previousUrl)
                }
                .commit()
            if (!rolledBack) {
                // commitToMemory() still runs synchronously for apply(), so this is the last
                // safe in-process restoration even when the disk write itself keeps failing.
                prefs.edit()
                    .apply {
                        if (previousUrl.isBlank()) remove(KEY_SERVER_BASE_URL)
                        else putString(KEY_SERVER_BASE_URL, previousUrl)
                    }
                    .apply()
            }
            throw ServerAddressCommitException(
                "API address could not be persisted; previous target restored",
                memoryRolledBack = true,
            )
        }

        val session = authSessionStore.snapshot()
        if (session.tokens != null && session.serverIdentity != serverIdentity) {
            val cleared = runCatching {
                invalidateSessionBoundToAnotherServer(serverIdentity)
            }
            if (cleared.isFailure) {
                val rolledBack = prefs.edit()
                    .apply {
                        if (previousUrl.isBlank()) remove(KEY_SERVER_BASE_URL)
                        else putString(KEY_SERVER_BASE_URL, previousUrl)
                    }
                    .commit()
                revisions.value += 1
                if (!rolledBack) {
                    throw ServerSessionClearException(
                        "API address changed but the previous session could not be cleared; rollback failed",
                        cleared.exceptionOrNull()
                    )
                }
                throw ServerSessionClearException(
                    "Existing authentication session could not be cleared",
                    cleared.exceptionOrNull()
                )
            }
        }
        revisions.value += 1
        return normalized
    }

    /**
     * Persists a first-run candidate without publishing it. The official address,
     * changeFlow and the current session are untouched, so a pending, rejected or
     * cancelled probe can never make the root gate expose the login form.
     */
    @Synchronized
    fun stageCandidateBaseUrl(baseUrl: String, requestId: String): String {
        require(requestId.isNotBlank()) { "Candidate request identity is required" }
        val validation = ServerUrlValidator.validate(baseUrl)
        require(validation.isValid) {
            "API address is not configured or invalid: ${validation.reasonCode ?: "unknown"}"
        }
        val normalized = validation.normalizedUrl
        val previous = prefs.getString(KEY_STAGED_SERVER_BASE_URL, null)
        val previousOwner = prefs.getString(KEY_STAGED_SERVER_OWNER, null)
        val committed = prefs.edit()
            .putString(KEY_STAGED_SERVER_BASE_URL, normalized)
            .putString(KEY_STAGED_SERVER_OWNER, requestId)
            .commit()
        if (!committed) {
            restorePreference(KEY_STAGED_SERVER_BASE_URL, previous)
            restorePreference(KEY_STAGED_SERVER_OWNER, previousOwner)
            throw ServerAddressCommitException(
                "Candidate API address could not be persisted; previous target kept",
                memoryRolledBack = true,
            )
        }
        return normalized
    }

    /**
     * Publishes the staged candidate through the same atomic path as a direct
     * address change. The stage is discarded on both success and failure.
     */
    @Synchronized
    fun publishStagedBaseUrl(expected: String, requestId: String): String {
        val staged = prefs.getString(KEY_STAGED_SERVER_BASE_URL, null)
            ?: throw ServerAddressCommitException(
                "No staged API address is available",
                memoryRolledBack = false,
            )
        if (prefs.getString(KEY_STAGED_SERVER_OWNER, null) != requestId) {
            throw ServerAddressCommitException(
                "Staged API address belongs to another request",
                memoryRolledBack = false,
            )
        }
        val validation = ServerUrlValidator.validate(staged)
        require(validation.isValid) {
            "Staged API address is invalid: ${validation.reasonCode ?: "unknown"}"
        }
        require(validation.normalizedUrl == expected) {
            "Staged API address no longer matches the probed candidate"
        }
        return try {
            setBaseUrl(validation.normalizedUrl)
        } finally {
            if (prefs.getString(KEY_STAGED_SERVER_OWNER, null) == requestId) {
                prefs.edit()
                    .remove(KEY_STAGED_SERVER_BASE_URL)
                    .remove(KEY_STAGED_SERVER_OWNER)
                    .apply()
            }
        }
    }

    @Synchronized
    fun discardStagedBaseUrl(requestId: String) {
        if (prefs.getString(KEY_STAGED_SERVER_OWNER, null) != requestId) return
        prefs.edit()
            .remove(KEY_STAGED_SERVER_BASE_URL)
            .remove(KEY_STAGED_SERVER_OWNER)
            .apply()
    }

    private fun restorePreference(key: String, previous: String?) {
        val restored = prefs.edit()
            .apply {
                if (previous == null) remove(key)
                else putString(key, previous)
            }
            .commit()
        if (!restored) {
            // apply() still updates the in-process memory synchronously.
            prefs.edit()
                .apply {
                    if (previous == null) remove(key)
                    else putString(key, previous)
                }
                .apply()
        }
    }

    @Synchronized
    fun getLastLoginUsername(): String? {
        val serverIdentity = runCatching {
            PimServerEndpoints.from(getBaseUrl()).trustedOrigin
        }.getOrNull() ?: return null
        if (prefs.getString(KEY_LAST_LOGIN_SERVER, null) != serverIdentity) return null
        return prefs.getString(KEY_LAST_LOGIN_USERNAME, null)?.takeIf(String::isNotBlank)
    }

    /**
     * Keeps the last known account name for the same server so a real expiry can
     * show "已知账号 + 空密码" without keeping the password or token around.
     */
    @Synchronized
    fun rememberLoginUsername(username: String, serverIdentity: String) {
        val normalizedIdentity = runCatching {
            PimServerEndpoints.normalizeTrustedOrigin(serverIdentity)
        }.getOrNull() ?: return
        prefs.edit()
            .putString(KEY_LAST_LOGIN_USERNAME, username)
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

    private fun invalidateSessionBoundToAnotherServer(serverIdentity: String) {
        val current = authSessionStore.snapshot()
        if (current.tokens == null || current.serverIdentity == serverIdentity) return
        if (!authSessionStore.clear()) {
            throw IllegalStateException("Existing authentication session could not be cleared")
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = ""
        const val KEY_SERVER_BASE_URL = "server_base_url"
        private const val KEY_STAGED_SERVER_BASE_URL = "server_base_url_staged"
        private const val KEY_STAGED_SERVER_OWNER = "server_base_url_staged_owner"
        private const val KEY_LAST_LOGIN_USERNAME = "last_login_username"
        private const val KEY_LAST_LOGIN_SERVER = "last_login_server"
        private const val PREFS_NAME = "pim_server_settings"

        fun normalizeBaseUrl(value: String?): String {
            return ServerUrlValidator.validate(value).normalizedUrl
        }
    }
}
