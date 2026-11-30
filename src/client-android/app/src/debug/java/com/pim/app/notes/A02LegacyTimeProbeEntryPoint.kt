package com.pim.app.notes

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Debug-only entry point for the A02 legacy-release write-path probe.
 * It hands the instrumented test the production singletons the Notes
 * destination itself uses, so the probe writes through the shipped path.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface A02LegacyTimeProbeEntryPoint {
    fun notes(): NoteRepository
    fun materials(): NoteMaterialRepository
}
