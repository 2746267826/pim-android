package com.pim.app.notes

import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Debug-only QA hook. AndroidTest uses the production singleton graph to seed and
 * verify note storage before an Activity starts, without exposing a release switch.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface NotesQaEntryPoint {
    fun notes(): NoteRepository
    fun cloudNotes(): CloudNoteRepository
    fun apiClientProvider(): ApiClientProvider
    fun tokens(): TokenManager
    fun settings(): ServerSettingsStore
}
