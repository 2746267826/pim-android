package com.pim.app.recording

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private val recordingServiceScopeField = RecordingService::class.java
    .getDeclaredField("scope")
    .apply { isAccessible = true }

/** Cancel the service and wait for capture cleanup before Robolectric tears down its application. */
internal fun RecordingService.destroyAndJoinForTest() {
    onDestroy()
    val serviceScope = recordingServiceScopeField.get(this) as CoroutineScope
    val serviceJob = checkNotNull(serviceScope.coroutineContext[Job])

    runBlocking {
        withTimeout(10_000L) { serviceJob.join() }
    }
}
