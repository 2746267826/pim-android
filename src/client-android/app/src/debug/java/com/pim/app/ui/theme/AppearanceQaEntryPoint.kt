package com.pim.app.ui.theme

import com.pim.app.mobile.logs.StructuredLogRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Test-only access to the real singleton so instrumented cases can inject storage failures. */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface AppearanceQaEntryPoint {
    fun appearancePreference(): AppearancePreference
    fun structuredLogRepository(): StructuredLogRepository
}
