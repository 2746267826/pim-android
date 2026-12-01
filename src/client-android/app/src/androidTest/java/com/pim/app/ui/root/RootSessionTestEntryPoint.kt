package com.pim.app.ui.root

import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface RootSessionTestEntryPoint {
    fun tokenManager(): TokenManager

    fun serverSettingsStore(): ServerSettingsStore
}
