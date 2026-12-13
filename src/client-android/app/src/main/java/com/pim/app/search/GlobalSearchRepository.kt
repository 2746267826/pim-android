package com.pim.app.search

import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json

data class GlobalSearchTarget(
    val binding: BoundUploadSession,
    val generation: Long,
)

/**
 * Binds one search window to the account/server visible when the view opened.
 * The HTTP route is the existing `/api/v1/search` bound-session route: a delayed
 * response can only read search, never any write endpoint.
 */
@Singleton
class GlobalSearchRepository @Inject constructor(
    private val clients: ApiClientProvider,
    private val sessions: TokenManager,
    private val settings: ServerSettingsStore,
    private val json: Json,
) {
    fun target(): GlobalSearchTarget? = runCatching {
        val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
        var result: GlobalSearchTarget? = null
        settings.commitSessionIfCurrentServer(origin) {
            val before = sessions.sessionIdentityGeneration()
            val session = sessions.snapshot()
            val after = sessions.sessionIdentityGeneration()
            val ownerId = session.ownerId
            if (before != after || session.tokens == null || session.serverIdentity != origin || ownerId == null) {
                false
            } else {
                result = GlobalSearchTarget(BoundUploadSession(origin, ownerId), after)
                true
            }
        }
        result
    }.getOrNull()

    internal fun loader(target: GlobalSearchTarget): GlobalSearchLoader =
        GlobalSearchHttpLoader(
            api = clients.noteSearchApiService(target.binding),
            json = json,
            checkCurrent = { checkCurrent(target) },
        )

    private fun checkCurrent(target: GlobalSearchTarget) {
        if (sessions.sessionIdentityGeneration() != target.generation) {
            throw GlobalSearchSessionChangedException()
        }
        val session = sessions.snapshot()
        if (session.tokens == null ||
            session.serverIdentity != target.binding.serverIdentity ||
            session.ownerId != target.binding.ownerId
        ) {
            throw GlobalSearchSessionChangedException()
        }
    }
}
