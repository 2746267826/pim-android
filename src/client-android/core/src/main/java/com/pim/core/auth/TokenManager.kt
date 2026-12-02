package com.pim.core.auth

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.pim.core.settings.PimServerEndpoints
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface SecurePreferencesFactory {
    fun open(): SharedPreferences
}

open class SecureStorageCorruptionException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

class SecureStorageUnavailableException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

class AndroidSecurePreferencesFactory(
    private val context: Context
) : SecurePreferencesFactory {
    override fun open(): SharedPreferences {
        val masterKey = try {
            MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
        } catch (failure: Exception) {
            throw SecureStorageUnavailableException("Android master key is unavailable", failure)
        }
        return try {
            EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (failure: Exception) {
            throw SecureStorageCorruptionException("Encrypted preferences could not be opened", failure)
        }
    }

    private companion object {
        const val PREFS_NAME = "pim_auth"
    }
}

class TokenManager(
    private val securePreferencesFactory: SecurePreferencesFactory,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val reportStorageError: (String, Throwable) -> Unit = { _, _ -> }
) : AuthSessionStore {
    constructor(context: Context) : this(
        securePreferencesFactory = AndroidSecurePreferencesFactory(context.applicationContext),
        reportStorageError = { message, failure -> Log.e(TAG, message, failure) }
    )

    private val lock = Any()
    private var prefs: SharedPreferences?
    private var currentSnapshot: AuthSessionSnapshot
    private var identityGeneration: Long = 0L
    private val sessionChanges = MutableStateFlow(0L)

    /** Bumped whenever the in-memory/persisted session identity or tokens change. */
    val sessionRevision: StateFlow<Long> = sessionChanges.asStateFlow()

    init {
        val (p, snapshot) = try {
            val prefs = securePreferencesFactory.open()
            val session = prefs.readSession()
            Pair(prefs, session)
        } catch (failure: Exception) {
            reportStorageError("Secure token storage initialization failed", failure)
            Pair(null, null)
        }
        prefs = p
        currentSnapshot = AuthSessionSnapshot(
            tokens = snapshot?.tokens,
            serverIdentity = snapshot?.serverIdentity,
            ownerId = snapshot?.ownerId,
            ownerName = snapshot?.ownerName
        )
    }

    fun saveTokens(
        accessToken: String,
        refreshToken: String,
        expiresAt: String?,
        serverUrl: String,
        ownerId: String? = null,
        ownerName: String? = null
    ): Boolean {
        val expiresAtUtcMillis = expiresAt
            ?.takeIf(String::isNotBlank)
            ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
            ?: return false
        val serverIdentity = runCatching {
            PimServerEndpoints.from(serverUrl).trustedOrigin
        }.getOrNull() ?: return false
        return if (ownerId != null) saveOwned(accessToken, refreshToken, expiresAtUtcMillis, serverIdentity, ownerId, ownerName)
            else save(accessToken, refreshToken, expiresAtUtcMillis, serverIdentity)
    }

    override fun snapshot(): AuthSessionSnapshot = synchronized(lock) { currentSnapshot }

    /**
     * Monotonic owner/server epoch. Token refreshes for the same owner do not
     * change it, while logout, login, or an owner/server change always does.
     */
    fun sessionIdentityGeneration(): Long = synchronized(lock) { identityGeneration }

    override fun save(
        accessToken: String,
        refreshToken: String,
        expiresAtUtcMillis: Long,
        serverIdentity: String
    ): Boolean = persist(accessToken, refreshToken, expiresAtUtcMillis, serverIdentity, null, null)

    override fun saveOwned(accessToken: String, refreshToken: String, expiresAtUtcMillis: Long,
        serverIdentity: String, ownerId: String, ownerName: String?): Boolean {
        if (!validOwnerId(ownerId)) return false
        return persist(accessToken, refreshToken, expiresAtUtcMillis, serverIdentity, ownerId.lowercase(), ownerName?.take(200))
    }

    override fun saveRefreshed(expected: AuthSessionSnapshot, tokens: AuthTokens, ownerId: String?, ownerName: String?): Boolean = synchronized(lock) {
        if (currentSnapshot != expected || expected.serverIdentity == null) return@synchronized false
        if (expected.ownerId != null && ownerId != expected.ownerId) return@synchronized false
        if (ownerId != null) saveOwned(tokens.accessToken, tokens.refreshToken, tokens.expiresAtUtcMillis, expected.serverIdentity, ownerId, ownerName)
        else save(tokens.accessToken, tokens.refreshToken, tokens.expiresAtUtcMillis, expected.serverIdentity)
    }

    override fun clearIfCurrent(expected: AuthSessionSnapshot): Boolean = synchronized(lock) {
        if (currentSnapshot != expected) false else clear()
    }

    private fun persist(accessToken: String, refreshToken: String, expiresAtUtcMillis: Long,
        serverIdentity: String, ownerId: String?, ownerName: String?): Boolean {
        val tokens = AuthTokens(accessToken, refreshToken, expiresAtUtcMillis)
        if (!tokens.isValidAt(nowMillis())) return false
        val normalizedIdentity = runCatching {
            PimServerEndpoints.normalizeTrustedOrigin(serverIdentity)
        }.getOrNull() ?: return false

        return synchronized(lock) {
            try {
                if (prefs == null) throw IllegalStateException("Secure storage is unavailable")
                val committed = prefs!!.edit()
                    .putString("access_token", tokens.accessToken)
                    .putString("refresh_token", tokens.refreshToken)
                    .putLong("expires_at", tokens.expiresAtUtcMillis)
                    .putString("server_identity", normalizedIdentity)
                    .putString("owner_id", ownerId)
                    .putString("owner_name", ownerName)
                    .commit()
                if (!committed) throw IllegalStateException("Secure token storage write failed")
                val nextSnapshot = AuthSessionSnapshot(
                    tokens = tokens,
                    serverIdentity = normalizedIdentity,
                    ownerId = ownerId,
                    ownerName = ownerName
                )
                advanceIdentityGeneration(currentSnapshot, nextSnapshot)
                currentSnapshot = nextSnapshot
                sessionChanges.value += 1
                true
            } catch (failure: Exception) {
                reportStorageError("Token save failed", failure)
                advanceIdentityGeneration(
                    currentSnapshot,
                    AuthSessionSnapshot(null)
                )
                currentSnapshot = AuthSessionSnapshot(null)
                prefs = null
                sessionChanges.value += 1
                false
            }
        }
    }

    override fun clear(): Boolean {
        return synchronized(lock) {
            val previous = currentSnapshot
            try {
                if (prefs == null) throw IllegalStateException("Secure storage is unavailable")
                val committed = prefs!!.edit().clear().commit()
                if (!committed) throw IllegalStateException("Secure token storage clear failed")
                advanceIdentityGeneration(
                    previous,
                    AuthSessionSnapshot(null)
                )
                currentSnapshot = AuthSessionSnapshot(null)
                sessionChanges.value += 1
                true
            } catch (failure: Exception) {
                reportStorageError("Token clear failed", failure)
                // SharedPreferences.commit() updates the in-process map before the
                // disk write. A false result therefore does not prove the old bytes
                // are gone; restore them so the existing session stays usable and a
                // later process start does not silently lose a valid login.
                restore(previous)
                currentSnapshot = previous
                false
            }
        }
    }

    private fun restore(snapshot: AuthSessionSnapshot) {
        val preferences = prefs ?: return
        val editor = preferences.edit().clear()
        snapshot.tokens?.let { tokens ->
            editor
                .putString("access_token", tokens.accessToken)
                .putString("refresh_token", tokens.refreshToken)
                .putLong("expires_at", tokens.expiresAtUtcMillis)
            snapshot.serverIdentity?.let { editor.putString("server_identity", it) }
            snapshot.ownerId?.let { editor.putString("owner_id", it) }
            snapshot.ownerName?.let { editor.putString("owner_name", it) }
        }
        runCatching { editor.commit() }
    }

    fun getAccessToken(): String? = accessToken()

    fun getAccessTokenForServer(serverUrl: String): String? {
        val serverIdentity = runCatching {
            PimServerEndpoints.from(serverUrl).trustedOrigin
        }.getOrNull() ?: return null
        return accessTokenForServerIdentity(serverIdentity)
    }

    fun isExpiredForServer(serverUrl: String): Boolean {
        val serverIdentity = runCatching {
            PimServerEndpoints.from(serverUrl).trustedOrigin
        }.getOrNull() ?: return true
        val current = snapshot()
        if (current.serverIdentity != serverIdentity) return true
        return current.tokens?.expiresAtUtcMillis?.let { nowMillis() >= it } ?: true
    }


    fun isExpired(): Boolean {
        return expiresAtUtcMillis()?.let { nowMillis() >= it } ?: true
    }

    private fun advanceIdentityGeneration(
        previous: AuthSessionSnapshot,
        next: AuthSessionSnapshot
    ) {
        val previousBinding = previous.serverIdentity to previous.ownerId
        val nextBinding = next.serverIdentity to next.ownerId
        if (previousBinding != nextBinding) identityGeneration++
    }

    private fun SharedPreferences.readSession(): StoredSession? {
        val accessToken = getString("access_token", null)?.takeIf(String::isNotBlank)
        val refreshToken = getString("refresh_token", null)?.takeIf(String::isNotBlank)
        val serverIdentity = getString("server_identity", null)
            ?.takeIf(String::isNotBlank)
            ?.let { runCatching { PimServerEndpoints.normalizeTrustedOrigin(it) }.getOrNull() }
        val hasExpiry = contains("expires_at")
        if (accessToken == null || refreshToken == null || serverIdentity == null || !hasExpiry) {
            return null
        }
        return StoredSession(
            tokens = AuthTokens(accessToken, refreshToken, getLong("expires_at", 0L)),
            serverIdentity = serverIdentity,
            ownerId = getString("owner_id", null)?.takeIf(::validOwnerId),
            ownerName = getString("owner_name", null)?.take(200)
        )
    }

    private fun AuthTokens.isValidAt(now: Long): Boolean {
        return accessToken.isNotBlank() &&
            refreshToken.isNotBlank() &&
            expiresAtUtcMillis > now
    }

    private data class StoredSession(
        val tokens: AuthTokens,
        val serverIdentity: String,
        val ownerId: String?,
        val ownerName: String?
    )

    private companion object {
        const val TAG = "TokenManager"
    }
}

fun validOwnerId(value: String): Boolean = value.length == 36 && runCatching {
    java.util.UUID.fromString(value).toString() == value.lowercase()
}.getOrDefault(false)
