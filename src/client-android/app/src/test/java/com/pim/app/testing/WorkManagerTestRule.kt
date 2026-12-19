package com.pim.app.testing

import android.content.Context
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.rules.ExternalResource

/** Own the synchronous test delegate only in cases that exercise WorkManager. */
class WorkManagerTestRule : ExternalResource() {
    private var initialized = false

    fun initialize(context: Context) {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        initialized = true
    }

    override fun after() {
        if (!initialized) return
        // JUnit runs this after the fixture's @After. WorkManager 2.9 closes
        // the database but leaves its static delegate installed in Robolectric.
        try {
            WorkManagerTestInitHelper.closeWorkDatabase()
        } finally {
            WorkManagerImpl.setDelegate(null)
        }
    }
}
