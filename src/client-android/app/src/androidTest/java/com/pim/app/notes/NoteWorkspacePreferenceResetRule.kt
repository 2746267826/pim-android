package com.pim.app.notes

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/** Keeps each NativeNotesActivity instrumentation case on its expected first-entry screen. */
internal class NoteWorkspacePreferenceResetRule : TestWatcher() {
    override fun starting(description: Description) {
        val preferences = InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences(NoteWorkspacePreferenceStore.PREFERENCES, Context.MODE_PRIVATE)
        check(preferences.edit().clear().commit()) {
            "Could not reset persisted note workspace preferences before " + description.methodName
        }
    }
}
