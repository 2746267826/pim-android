package com.pim.app.testutil

import android.content.Context
import com.pim.app.ui.root.RootSessionTestEntryPoint
import dagger.hilt.android.EntryPointAccessors

internal object ReadyRootSession {
    private const val SERVER_URL = "https://ready-session.example/api/v1/"
    private const val SERVER_IDENTITY = "https://ready-session.example"
    private const val OWNER_ID = "00000000-0000-4000-8000-000000000001"

    fun seed(context: Context) {
        val entryPoint = EntryPointAccessors.fromApplication(
            context,
            RootSessionTestEntryPoint::class.java,
        )
        val tokens = entryPoint.tokenManager()
        tokens.clear()
        entryPoint.serverSettingsStore().setBaseUrl(SERVER_URL)
        check(
            tokens.saveOwned(
                accessToken = "ready-access",
                refreshToken = "ready-refresh",
                expiresAtUtcMillis = Long.MAX_VALUE,
                serverIdentity = SERVER_IDENTITY,
                ownerId = OWNER_ID,
                ownerName = "ready-session",
            ),
        ) { "ready root session was not persisted" }
    }
}
