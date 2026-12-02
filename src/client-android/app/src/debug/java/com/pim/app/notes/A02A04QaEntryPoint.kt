package com.pim.app.notes

import com.pim.app.recording.RecordingRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Debug-only QA hook for the A02/A04 acceptance tests. Gives the instrumented
 * test the same production singletons the Notes destination itself uses.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface NotesDepsEntryPoint {
    fun notes(): NoteRepository
    fun recordings(): RecordingRepository
    fun uploads(): NoteUploadRepository
    fun materials(): NoteMaterialRepository
    fun materialSaves(): NoteMaterialSaveCoordinator
    fun retention(): NoteRetentionRepository
    fun usage(): NoteMaterialUsage
    fun cloudNotes(): CloudNoteRepository
}
