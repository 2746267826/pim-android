package com.pim.app.di

import com.pim.app.notes.NoteMaterialRepository
import com.pim.app.notes.NoteMaterialSaveCoordinator
import com.pim.app.notes.NoteRepository
import com.pim.app.recording.RecordingRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NoteMaterialSaveModule {
    @Provides
    @Singleton
    fun provideNoteMaterialSaveCoordinator(
        notes: NoteRepository,
        recordings: RecordingRepository,
        materials: NoteMaterialRepository,
    ): NoteMaterialSaveCoordinator = NoteMaterialSaveCoordinator(notes, recordings) { noteId ->
        materials.frozenRecordingSamples(noteId)
    }
}
