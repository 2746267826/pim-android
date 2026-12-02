package com.pim.app.ui.root

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.core.auth.TokenManager
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed interface RootGateState {
    /** No usable server address has been stored yet. */
    data object NeedsServer : RootGateState

    /** A server is configured, but it has no session. The username is not a secret. */
    data class NeedsLogin(val username: String?) : RootGateState

    /**
     * A session is bound to the configured server. Expiry is deliberately not part
     * of this state: an offline device keeps its session and enters Today, while a
     * rejected refresh clears the token and comes back here as [NeedsLogin].
     */
    data object Ready : RootGateState
}

@Singleton
class RootSessionGate @Inject constructor(
    private val serverSettingsStore: ServerSettingsStore,
    private val tokenManager: TokenManager,
    private val refreshCoordinator: AuthRefreshCoordinator
) {
    val serverChanges: StateFlow<Long> = serverSettingsStore.changeFlow
    val sessionChanges: StateFlow<Long> = tokenManager.sessionRevision

    fun current(): RootGateState {
        val configured = serverSettingsStore.getBaseUrl()
        if (configured.isBlank()) return RootGateState.NeedsServer
        val identity = runCatching {
            PimServerEndpoints.from(configured).trustedOrigin
        }.getOrNull() ?: return RootGateState.NeedsServer
        val snapshot = tokenManager.snapshot()
        val boundSession = snapshot.tokens != null && snapshot.serverIdentity == identity
        return if (boundSession) {
            RootGateState.Ready
        } else {
            RootGateState.NeedsLogin(serverSettingsStore.getLastLoginUsername())
        }
    }

    /**
     * Best-effort restore for an expired access token. A network failure leaves the
     * session as-is (A01/F04 offline behaviour); only an authentication rejection
     * clears it inside [AuthRefreshCoordinator].
     */
    suspend fun refreshIfSessionExpired() {
        if (current() != RootGateState.Ready) return
        val identity = runCatching {
            PimServerEndpoints.from(serverSettingsStore.getBaseUrl()).trustedOrigin
        }.getOrNull() ?: return
        try {
            refreshCoordinator.refreshIfExpired(identity)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Offline/timeout: keep the existing session and enter the main UI.
        }
    }
}

@HiltViewModel
class RootSessionViewModel @Inject constructor(
    private val gate: RootSessionGate
) : ViewModel() {
    private val forceServerSetup = MutableStateFlow(false)
    private val _state = MutableStateFlow(effectiveState())
    val state: StateFlow<RootGateState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(gate.serverChanges, gate.sessionChanges, forceServerSetup) { _, _, _ ->
                effectiveState()
            }
                .collect { _state.value = it }
        }
        viewModelScope.launch {
            gate.refreshIfSessionExpired()
            _state.value = effectiveState()
        }
    }

    private fun effectiveState(): RootGateState {
        return if (forceServerSetup.value) RootGateState.NeedsServer else gate.current()
    }

    fun requestServerSetup() {
        forceServerSetup.value = true
        _state.value = effectiveState()
    }

    fun cancelServerSetup() {
        forceServerSetup.value = false
        _state.value = effectiveState()
    }

    fun onServerConnected() {
        forceServerSetup.value = false
        _state.value = effectiveState()
    }

    fun onResume() {
        _state.value = effectiveState()
        viewModelScope.launch {
            gate.refreshIfSessionExpired()
            _state.value = effectiveState()
        }
    }
}
