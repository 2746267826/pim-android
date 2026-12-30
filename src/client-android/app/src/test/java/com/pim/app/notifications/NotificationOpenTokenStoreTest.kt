package com.pim.app.notifications

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NotificationOpenTokenStoreTest {
    @Test
    fun notificationOpenTokenIsPrivateOneTimeAndBoundToItsNotification() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = NotificationOpenTokenStore(context)
        store.clear()

        val notificationId = "00000000-0000-0000-0000-000000000001"
        val token = store.issue(notificationId)

        assertEquals(notificationId, NotificationOpenTokenStore(context).consume(token))
        assertNull(store.consume(token))
        assertNull(store.consume("00000000-0000-0000-0000-000000000002"))

        store.clear()
    }

    @Test
    fun replacementTokenInvalidatesAnOlderNotificationPendingIntent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = NotificationOpenTokenStore(context)
        store.clear()

        val notificationId = "00000000-0000-0000-0000-000000000003"
        val oldToken = store.issue(notificationId)
        val currentToken = store.issue(notificationId)

        assertNull(store.consume(oldToken))
        assertEquals(notificationId, store.consume(currentToken))

        store.clear()
    }

    @Test
    fun legacyUnencryptedOpenTokensAreDeletedWhenSecureStoreIsCreated() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacyPreferences = context.getSharedPreferences(
            "q06-notification-open-authority",
            Context.MODE_PRIVATE
        )
        legacyPreferences.edit()
            .putString("00000000-0000-0000-0000-000000000005", "plaintext-open-token")
            .commit()

        NotificationOpenTokenStore(context)

        assertTrue(
            context.getSharedPreferences("q06-notification-open-authority", Context.MODE_PRIVATE)
                .all.isEmpty()
        )
    }

    @Test
    fun openTokenStaysAvailableWhenDetailReadFailsAndIsConsumedAfterReceiptEnqueue() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = NotificationOpenTokenStore(context)
        store.clear()

        val notificationId = "00000000-0000-0000-0000-000000000004"
        val token = store.issue(notificationId)
        try {
            consumeNotificationOpenTokenAfterSuccessfulOpen(
                openTokens = store,
                token = token,
                notificationId = notificationId,
                readDetail = { throw IllegalStateException("detail read failed") },
                enqueueReceipt = { throw AssertionError("receipt must wait for the detail") }
            )
            throw AssertionError("detail failure should be propagated")
        } catch (failure: IllegalStateException) {
            assertEquals("detail read failed", failure.message)
        }
        assertEquals(notificationId, store.resolve(token))
        assertNull(
            consumeNotificationOpenTokenAfterSuccessfulOpen(
                openTokens = store,
                token = token,
                notificationId = notificationId,
                readDetail = { null },
                enqueueReceipt = { throw AssertionError("receipt must wait for a detail") }
            )
        )
        assertEquals(notificationId, store.resolve(token))

        try {
            consumeNotificationOpenTokenAfterSuccessfulOpen(
                openTokens = store,
                token = token,
                notificationId = notificationId,
                readDetail = { "notification detail" },
                enqueueReceipt = { throw IllegalStateException("receipt enqueue failed") }
            )
            throw AssertionError("receipt enqueue failure should be propagated")
        } catch (failure: IllegalStateException) {
            assertEquals("receipt enqueue failed", failure.message)
        }
        assertEquals(notificationId, store.resolve(token))

        val detail = consumeNotificationOpenTokenAfterSuccessfulOpen(
            openTokens = store,
            token = token,
            notificationId = notificationId,
            readDetail = { "notification detail" },
            enqueueReceipt = {}
        )

        assertEquals("notification detail", detail)
        assertNull(store.resolve(token))
        store.clear()
    }
}
