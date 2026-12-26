package com.pim.app.notes

import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Debug-only QA access to production note repositories and their account-bound clients. */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface NotesQaEntryPoint {
    fun notes(): NoteRepository
    fun cloudNotes(): CloudNoteRepository
    fun organization(): NoteOrganizationRepository
    fun apiClientProvider(): ApiClientProvider
    fun tokens(): TokenManager
    fun settings(): ServerSettingsStore
}
