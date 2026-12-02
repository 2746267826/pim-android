package com.pim.app.ui.root

import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Debug-only QA hook so AndroidTest rules can seed and clear the production
 * singleton session instead of creating a separate in-memory TokenManager.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface RootSessionTestEntryPoint {
    fun tokenManager(): TokenManager

    fun serverSettingsStore(): ServerSettingsStore
}
