package com.pim.app.notifications

import com.pim.core.contract.EndpointNotificationActionRequest
import com.pim.core.network.BoundUploadSession
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationActionExecutionTest {
    private val execution = NotificationActionExecution()
    private val key = NotificationActionKey(
        binding = BoundUploadSession("https://example.test", "11111111-1111-4111-8111-111111111111"),
        deviceId = "android-companion",
        request = EndpointNotificationActionRequest(action = "dismiss", riskLevel = "L1LowRiskAction")
    )

    @Test
    fun timeoutOfOneWaiterCannotEvictALongRunningSender() = runTest {
        val release = CompletableDeferred<Unit>()
        val attempts = mutableListOf<String>()
        val sender = launch {
            execution.executeOnce(key, onWaiting = { fail("Unexpected predecessor") }) {
                attempts += "first"
                release.await()
            }
        }
        runCurrent()
        val expired = launch {
            withTimeoutOrNull(10_000) {
                execution.executeOnce(key, onWaiting = {}) { attempts += "expired" }
            }
        }
        val waiting = launch {
            execution.executeOnce(key, onWaiting = {}) { attempts += "waiting" }
        }
        advanceTimeBy(12_000)
        runCurrent()
        assertTrue(expired.isCompleted)
        assertFalse(sender.isCompleted)
        assertFalse(waiting.isCompleted)
        val late = launch {
            execution.executeOnce(key, onWaiting = {}) { attempts += "late" }
        }
        runCurrent()
        assertFalse(late.isCompleted)
        assertEquals(listOf("first"), attempts)
        release.complete(Unit)
        sender.join()
        waiting.join()
        late.join()
        assertEquals(listOf("first"), attempts)
    }

    @Test
    fun failureAllowsOnlyOneOfSeveralWaitingDeliveriesToSendAtATime() = runTest {
        val firstResponse = CompletableDeferred<Unit>()
        val nextResponse = CompletableDeferred<Unit>()
        var attempts = 0
        val first = launch {
            try {
                execution.executeOnce(key, onWaiting = {}) {
                    attempts++
                    firstResponse.await()
                    throw IOException("Failed first delivery")
                }
                fail("Sender failure must propagate")
            } catch (failure: IOException) {
                assertEquals("Failed first delivery", failure.message)
            }
        }
        runCurrent()
        val duplicates = List(4) {
            launch {
                execution.executeOnce(key, onWaiting = {}) {
                    attempts++
                    nextResponse.await()
                }
            }
        }
        runCurrent()
        assertEquals(1, attempts)
        firstResponse.complete(Unit)
        runCurrent()
        assertTrue(first.isCompleted)
        assertEquals(2, attempts)
        nextResponse.complete(Unit)
        duplicates.forEach { it.join() }
        execution.executeOnce(key, onWaiting = {}) { attempts++ }
        assertEquals(2, attempts)
    }

    @Test
    fun cancellationReleasesOnlyAfterTheSenderFinishesCleanup() = runTest {
        val events = mutableListOf<String>()
        val sender = launch {
            execution.executeOnce(key, onWaiting = {}) {
                try {
                    awaitCancellation()
                } finally {
                    events += "sender finished"
                }
            }
        }
        runCurrent()
        val waiting = launch {
            execution.executeOnce(key, onWaiting = { events += "waiting" }) { events += "second" }
        }
        runCurrent()
        sender.cancelAndJoin()
        waiting.join()
        assertEquals(listOf("waiting", "sender finished", "second"), events)
    }
}
