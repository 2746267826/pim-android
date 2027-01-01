package com.pim.app.ui.account

import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface AccountAccessQaEntryPoint {
    fun serverSettingsStore(): ServerSettingsStore
    fun tokenManager(): TokenManager
}
