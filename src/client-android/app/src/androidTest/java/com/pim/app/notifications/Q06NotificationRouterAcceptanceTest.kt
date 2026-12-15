package com.pim.app.notifications

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.Intents.intending
import androidx.test.espresso.intent.matcher.IntentMatchers.anyIntent
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.MainActivity
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.app.ui.shell.PimShellActivity
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Q06 connected acceptance: formal notification entry -> routing -> action dispatch.
 *
 * Q06 connected 验收：正式通知入口到路由与动作分发。
 *
 * Entry under test is the manifest-declared [NotificationActionReceiver] reached by a
 * system-delivered explicit broadcast ([Context.sendBroadcast]), running the real Hilt
 * graph and the real Retrofit/OkHttp stack against an isolated loopback MockWebServer.
 * Only the server URL and a synthetic session are injected (same pattern as
 * GlobalSearchIsolatedTest); no product double stands in for the receiver, the router
 * or the endpoint client. The wire contract is the devices pin
 * `POST /api/v1/endpoints/{deviceId}/notification-actions`.
 *
 * Covered: arrival and wire readback for a low-risk online action; rejection of
 * high-risk actions to the confirmation detail (by confirmationId, then by related
 * object); offline retry routing; rejection of unknown actions to the confirmations
 * index; dispatcher failure propagation without retry; duplicate delivery, including
 * receiver-level deliveries that arrive while the first send is still in flight.
 *
 * Duplicate delivery asserts execute-once against the receiver's in-process dedupe:
 * only the ExecuteOnline path is deduplicated, keyed by the six raw elements deviceId
 * (existing extras with the default fallback), action, riskLevel, confirmationId,
 * relatedObjectType and relatedObjectId. A same-key delivery that arrives while the
 * first send is in flight waits for that send's outcome: it skips when the first send
 * succeeded, and issues its own single send serially when the first send failed. A
 * failed send never marks the key executed and never retries by itself, so a later
 * same-key delivery may still execute. The counterexamples below prove that changing
 * any single key element still executes, and that a different key is never blocked by
 * an in-flight first send. Keys compare raw values: an explicit empty string and an
 * absent (null) optional element are different keys, matching the router/dispatcher
 * raw-value semantics and the unchanged request body. Deduplication is in-process
 * only: it does not survive process restart and claims no cross-process guarantee.
 *
 * NOT-VERIFIED: real vendor push delivery and OEM differences (no real device), and
 * any server-side idempotency in pim-api. Location-action branches of the receiver
 * (pause/resume/sync/live-update cancel) are covered by Robolectric JVM tests and stay
 * out of this devices-contract scope.
 */
@RunWith(AndroidJUnit4::class)
class Q06NotificationRouterAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val context: Context get() = compose.activity.applicationContext

    private val recordedActions =
        Collections.synchronizedList(mutableListOf<RecordedNotificationAction>())

    // Receiver-level concurrency harness: when heldFirstResponseStatus is set, the
    // first notification-action request is recorded, signals firstHeldRequestEntered,
    // then waits on MockWebServer's thread until the test counts down
    // firstHeldRequestRelease and replies with that status. Later requests reply
    // success immediately. This proves what the second delivery does while the first
    // send is genuinely in flight, instead of racing an already-finished first send.
    private val firstHeldRequestEntered = CountDownLatch(1)
    private val firstHeldRequestRelease = CountDownLatch(1)
    private val notificationRequestAttempts = AtomicInteger(0)
    @Volatile private var heldFirstResponseStatus: Int? = null

    private lateinit var server: MockWebServer
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager
    private var oldBaseUrl: String? = null
    private var oldSession: AuthSessionSnapshot? = null

    @Before
    fun setUp() {
        val deps = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
        settings = deps.serverSettingsStore()
        tokens = deps.tokenManager()
        oldBaseUrl = settings.getBaseUrl()
        oldSession = tokens.snapshot()

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath
                if (request.method == "POST" && path != null && "/notification-actions" in path) {
                    recordedActions += RecordedNotificationAction(
                        method = request.method.orEmpty(),
                        path = path,
                        authorization = request.getHeader("Authorization"),
                        body = request.body.readUtf8(),
                    )
                    val attempt = notificationRequestAttempts.incrementAndGet()
                    val heldStatus = heldFirstResponseStatus
                    if (heldStatus != null && attempt == 1) {
                        firstHeldRequestEntered.countDown()
                        firstHeldRequestRelease.await(120, TimeUnit.SECONDS)
                        return jsonResponse(
                            heldStatus,
                            if (heldStatus == 200) SUCCESS_BODY else FAILURE_BODY,
                        )
                    }
                    return jsonResponse(200, SUCCESS_BODY)
                }
                return jsonResponse(
                    404,
                    """{"code":404,"message":"not found","timestamp":"2026-12-15T00:00:00Z"}""",
                )
            }
        }
        server.start()
        val baseUrl = server.url("/api/v1/").toString()
        settings.setBaseUrl(baseUrl)
        check(
            tokens.saveTokens(
                accessToken = "q06-access-token",
                refreshToken = "q06-refresh-token",
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = baseUrl,
                ownerId = "a0000000-0000-4000-8000-000000000906",
                ownerName = "Q06 通知账号",
            ),
        ) { "合成 Q06 通知账号未能写入隔离会话" }
        Intents.init()
        intending(anyIntent()).respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK, null))
    }

    @After
    fun tearDown() {
        firstHeldRequestRelease.countDown()
        runCatching { Intents.release() }
        runCatching { server.shutdown() }
        runCatching { tokens.clear() }
        oldSession?.tokens?.let { previous ->
            val identity = oldSession?.serverIdentity
            val ownerId = oldSession?.ownerId
            if (identity != null) {
                if (ownerId != null) {
                    runCatching {
                        tokens.saveOwned(
                            previous.accessToken,
                            previous.refreshToken,
                            previous.expiresAtUtcMillis,
                            identity,
                            ownerId,
                            oldSession?.ownerName,
                        )
                    }
                } else {
                    runCatching {
                        tokens.save(
                            previous.accessToken,
                            previous.refreshToken,
                            previous.expiresAtUtcMillis,
                            identity,
                        )
                    }
                }
            }
        }
        val previousBase = oldBaseUrl
        runCatching {
            if (previousBase.isNullOrBlank()) {
                context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
                    .edit().remove("server_base_url").commit()
            } else {
                settings.setBaseUrl(previousBase)
            }
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun manifestDeclaresNotificationReceiverAsNonExportedFormalEntry() {
        val info = context.packageManager.getReceiverInfo(
            ComponentName(context, NotificationActionReceiver::class.java),
            0,
        )

        assertEquals(NotificationActionReceiver::class.java.name, info.name)
        assertFalse(
            "NotificationActionReceiver must stay non-exported; only the app and system delivery reach it",
            info.exported,
        )
    }

    @Test
    fun lowRiskOnlineBroadcastArrivesAtReceiverAndPostsNotificationAction() {
        val shellBaseline = shellIntents().size

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-1",
            isOnline = true,
            deviceId = DEVICE_ID,
        )

        awaitCondition("notification action POST to arrive at isolated server") {
            requestCount() >= 1
        }
        val recorded = synchronized(recordedActions) { recordedActions.first() }

        assertEquals("POST", recorded.method)
        assertEquals("/api/v1/endpoints/$DEVICE_ID/notification-actions", recorded.path)
        assertTrue(
            "request must carry the isolated session bearer token",
            recorded.authorization.orEmpty().startsWith("Bearer "),
        )
        val body = JSONObject(recorded.body)
        assertEquals("dismiss", body.optString("action"))
        assertEquals("L1LowRiskAction", body.optString("riskLevel"))
        assertEquals("task", body.optString("relatedObjectType"))
        assertEquals("q06-task-1", body.optString("relatedObjectId"))
        assertTrue(
            "confirmationId must be absent or null, was: ${body.optString("confirmationId")}",
            !body.has("confirmationId") || body.isNull("confirmationId"),
        )
        assertEquals(
            "online low-risk execution must not open the shell",
            shellBaseline,
            shellIntents().size,
        )
    }

    @Test
    fun highRiskBroadcastOpensConfirmationDetailAndNeverPosts() {
        val shellBaseline = shellIntents().size

        deliverNotificationAction(
            action = "confirm",
            riskLevel = "L3ExternalSourceOrWriteback",
            confirmationId = "q06-conf-1",
            isOnline = true,
            deviceId = DEVICE_ID,
        )
        val byConfirmation = awaitShellRoute(shellBaseline)
        assertEquals("/confirmations/q06-conf-1", byConfirmation.route)
        assertTrue(
            "detail must open in a new task from the broadcast context",
            byConfirmation.intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0,
        )

        deliverNotificationAction(
            action = "confirm",
            riskLevel = "L4BatchOrDestructiveGovernance",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-9",
            isOnline = true,
            deviceId = DEVICE_ID,
        )
        val byRelated = awaitShellRoute(shellBaseline + 1)
        assertEquals("/audit/task/q06-task-9", byRelated.route)

        assertEquals(
            "high-risk actions are rejected from execution and must never reach the endpoint",
            0,
            requestCount(),
        )
    }

    @Test
    fun offlineLowRiskBroadcastRetriesViaShellEntryAndNeverPosts() {
        val shellBaseline = shellIntents().size

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-offline",
            isOnline = false,
            deviceId = DEVICE_ID,
        )

        val routed = awaitShellRoute(shellBaseline)
        assertEquals("/endpoint-shell", routed.route)
        assertEquals("offline actions must not reach the endpoint", 0, requestCount())
    }

    @Test
    fun unknownActionBroadcastOpensConfirmationsIndexAndNeverPosts() {
        val shellBaseline = shellIntents().size

        deliverNotificationAction(
            action = "explode",
            riskLevel = "L1LowRiskAction",
            isOnline = true,
            deviceId = DEVICE_ID,
        )

        val routed = awaitShellRoute(shellBaseline)
        assertEquals("/confirmations", routed.route)
        assertEquals("unknown actions must not reach the endpoint", 0, requestCount())
    }

    @Test
    fun distinctDedupeKeyElementsEachExecuteOnce() {
        val deviceId = "q06-distinct-device-1"

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-distinct",
            isOnline = true,
            deviceId = deviceId,
        )
        awaitCondition("first distinct-key POST to arrive") { requestCount() >= 1 }

        deliverNotificationAction(
            action = "snooze",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-distinct",
            isOnline = true,
            deviceId = deviceId,
        )
        val afterAction = awaitStableRequestCount(minimum = 2)
        assertEquals(
            "a different action must not be swallowed by deduplication",
            2,
            afterAction,
        )

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-distinct",
            confirmationId = "q06-conf-distinct",
            isOnline = true,
            deviceId = deviceId,
        )
        val afterConfirmation = awaitStableRequestCount(minimum = 3)
        assertEquals(
            "a different confirmationId must not be swallowed by deduplication",
            3,
            afterConfirmation,
        )

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "note",
            relatedObjectId = "q06-task-distinct",
            isOnline = true,
            deviceId = deviceId,
        )
        val afterRelatedType = awaitStableRequestCount(minimum = 4)
        assertEquals(
            "a different relatedObjectType must not be swallowed by deduplication",
            4,
            afterRelatedType,
        )

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-distinct-other",
            isOnline = true,
            deviceId = deviceId,
        )
        val afterRelatedId = awaitStableRequestCount(minimum = 5)
        assertEquals(
            "a different relatedObjectId must not be swallowed by deduplication",
            5,
            afterRelatedId,
        )

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L0NoRisk",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-distinct",
            isOnline = true,
            deviceId = deviceId,
        )
        val afterRiskLevel = awaitStableRequestCount(minimum = 6)
        assertEquals(
            "a different riskLevel must not be swallowed by deduplication",
            6,
            afterRiskLevel,
        )

        deliverNotificationAction(
            action = "open",
            riskLevel = "L1LowRiskAction",
            isOnline = true,
            deviceId = deviceId,
        )
        val afterEmptyShape = awaitStableRequestCount(minimum = 7)
        assertEquals(
            "empty confirmationId and empty related object must stay executable",
            7,
            afterEmptyShape,
        )

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-distinct",
            isOnline = true,
            deviceId = "q06-distinct-device-2",
        )
        val afterDeviceId = awaitStableRequestCount(minimum = 8)
        assertEquals(
            "a different deviceId must not be swallowed by deduplication",
            8,
            afterDeviceId,
        )
    }

    @Test
    fun duplicateDeliveryOfSameNotificationActionExecutesOnceRedRetained() {
        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-duplicate",
            isOnline = true,
            deviceId = null,
        )
        awaitCondition("first notification action POST to arrive") { requestCount() >= 1 }

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-duplicate",
            isOnline = true,
            deviceId = null,
        )
        val executions = awaitStableRequestCount(minimum = 1)

        assertEquals(
            "same notification action delivered twice must execute once; " +
                "actual endpoint executions=$executions (client-side deduplication absent, RED retained)",
            1,
            executions,
        )
    }


    @Test
    fun concurrentSecondDeliveryWaitsAndSkipsAfterFirstSuccess() {
        heldFirstResponseStatus = 200
        try {
            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-hold-success",
                isOnline = true,
                deviceId = "q06-hold-success-device",
            )
            awaitCondition("held first notification POST to reach isolated server") {
                firstHeldRequestEntered.count == 0L
            }

            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-hold-success",
                isOnline = true,
                deviceId = "q06-hold-success-device",
            )
            // Give the second delivery time to reach the receiver while the first
            // send stays in flight; it must wait, not post concurrently.
            Thread.sleep(2_000)
            assertEquals(
                "second delivery must wait for the in-flight first send, not post concurrently",
                1,
                requestCount(),
            )

            firstHeldRequestRelease.countDown()
            val afterSuccess = awaitStableRequestCount(minimum = 1)
            assertEquals(
                "first send succeeded, so the waiting second delivery must skip",
                1,
                afterSuccess,
            )

            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-hold-success",
                isOnline = true,
                deviceId = "q06-hold-success-device",
            )
            val afterLaterDuplicate = awaitStableRequestCount(minimum = 1)
            assertEquals(
                "a later same-key delivery after success must still be skipped",
                1,
                afterLaterDuplicate,
            )
        } finally {
            heldFirstResponseStatus = null
            firstHeldRequestRelease.countDown()
        }
    }

    @Test
    fun concurrentSecondDeliveryAfterFirstFailureSendsSeriallyRedRetained() {
        heldFirstResponseStatus = 500
        try {
            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-hold-failure",
                isOnline = true,
                deviceId = "q06-hold-failure-device",
            )
            awaitCondition("held first notification POST to reach isolated server") {
                firstHeldRequestEntered.count == 0L
            }

            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-hold-failure",
                isOnline = true,
                deviceId = "q06-hold-failure-device",
            )
            // The second delivery reaches the receiver while the first send is still
            // in flight; it must wait for the outcome instead of being dropped.
            Thread.sleep(2_000)
            assertEquals(
                "second delivery must wait for the in-flight first send, not post concurrently",
                1,
                requestCount(),
            )

            firstHeldRequestRelease.countDown()
            val executions = awaitStableRequestCount(minimum = 2, timeoutMillis = 15_000)
            assertEquals(
                "first send failed, so the waiting second delivery must send serially once; " +
                    "actual endpoint executions=$executions (waiting delivery dropped after first failure, RED retained)",
                2,
                executions,
            )

            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-hold-failure",
                isOnline = true,
                deviceId = "q06-hold-failure-device",
            )
            val afterLaterDuplicate = awaitStableRequestCount(minimum = 2)
            assertEquals(
                "after the waiting delivery succeeded, a later same-key delivery must be skipped",
                2,
                afterLaterDuplicate,
            )
        } finally {
            heldFirstResponseStatus = null
            firstHeldRequestRelease.countDown()
        }
    }

    @Test
    fun failedFirstDeliveryAllowsLaterSameKeyDelivery() {
        heldFirstResponseStatus = 500
        try {
            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-failure-then-new",
                isOnline = true,
                deviceId = "q06-failure-then-new-device",
            )
            awaitCondition("held first notification POST to reach isolated server") {
                firstHeldRequestEntered.count == 0L
            }
            firstHeldRequestRelease.countDown()

            val afterFailure = awaitStableRequestCount(minimum = 1)
            assertEquals(
                "a failed first send must not retry by itself",
                1,
                afterFailure,
            )
            // Let the receiver finish releasing the failed key before the new delivery.
            Thread.sleep(1_000)

            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-failure-then-new",
                isOnline = true,
                deviceId = "q06-failure-then-new-device",
            )
            val afterNewDelivery = awaitStableRequestCount(minimum = 2)
            assertEquals(
                "failure must not mark the key executed: a later same-key delivery still sends",
                2,
                afterNewDelivery,
            )
        } finally {
            heldFirstResponseStatus = null
            firstHeldRequestRelease.countDown()
        }
    }

    @Test
    fun distinctKeyDeliveryExecutesWhileFirstDeliveryInFlight() {
        heldFirstResponseStatus = 200
        try {
            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-held-a",
                isOnline = true,
                deviceId = "q06-held-distinct-device",
            )
            awaitCondition("held first notification POST to reach isolated server") {
                firstHeldRequestEntered.count == 0L
            }

            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-held-b",
                isOnline = true,
                deviceId = "q06-held-distinct-device",
            )
            awaitCondition("distinct-key POST to execute while first send is held") {
                requestCount() >= 2
            }

            firstHeldRequestRelease.countDown()
            val executions = awaitStableRequestCount(minimum = 2)
            assertEquals(
                "a different dedupe key must execute without waiting for the in-flight first send",
                2,
                executions,
            )
        } finally {
            heldFirstResponseStatus = null
            firstHeldRequestRelease.countDown()
        }
    }

    @Test
    fun emptyStringConfirmationIdIsDistinctKeyFromAbsent() {
        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            confirmationId = "",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-empty-conf",
            isOnline = true,
            deviceId = "q06-empty-conf-device",
        )
        awaitCondition("empty-string confirmationId POST to arrive") { requestCount() >= 1 }
        val emptyBody = JSONObject(synchronized(recordedActions) { recordedActions.first() }.body)
        assertEquals(
            "explicit empty confirmationId must reach the wire unchanged",
            "",
            emptyBody.optString("confirmationId"),
        )
        assertTrue(
            "explicit empty confirmationId must be present, not null",
            emptyBody.has("confirmationId") && !emptyBody.isNull("confirmationId"),
        )

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            confirmationId = null,
            relatedObjectType = "task",
            relatedObjectId = "q06-task-empty-conf",
            isOnline = true,
            deviceId = "q06-empty-conf-device",
        )
        val afterAbsent = awaitStableRequestCount(minimum = 2)
        assertEquals(
            "absent (null) confirmationId is a different raw-value key from empty string",
            2,
            afterAbsent,
        )
        val absentBody = JSONObject(synchronized(recordedActions) { recordedActions[1] }.body)
        assertTrue(
            "absent confirmationId must stay absent or null on the wire",
            !absentBody.has("confirmationId") || absentBody.isNull("confirmationId"),
        )

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            confirmationId = "",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-empty-conf",
            isOnline = true,
            deviceId = "q06-empty-conf-device",
        )
        val afterEmptyDuplicate = awaitStableRequestCount(minimum = 2)
        assertEquals(
            "repeating the exact empty-string key after success must be skipped",
            2,
            afterEmptyDuplicate,
        )
    }

    @Test
    fun dispatcherPropagatesSenderFailureWithoutRetrying() {
        val calls = AtomicInteger(0)
        val dispatcher = EndpointNotificationActionDispatcher { _, _ ->
            calls.incrementAndGet()
            throw IOException("q06 isolated sender failure")
        }

        val failure = try {
            runBlocking {
                dispatcher.execute(
                    deviceId = DEVICE_ID,
                    action = "dismiss",
                    riskLevel = "L1LowRiskAction",
                    confirmationId = null,
                    relatedObjectType = "task",
                    relatedObjectId = "q06-task-failure",
                )
            }
            null
        } catch (expected: IOException) {
            expected
        }

        assertTrue(
            "dispatcher must propagate sender failure instead of swallowing it",
            failure?.message == "q06 isolated sender failure",
        )
        assertEquals("dispatcher must not retry a failed send", 1, calls.get())
    }

    private fun deliverNotificationAction(
        action: String,
        riskLevel: String,
        confirmationId: String? = null,
        relatedObjectType: String? = null,
        relatedObjectId: String? = null,
        isOnline: Boolean,
        deviceId: String?,
    ) {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            putExtra(NotificationActionReceiver.EXTRA_ACTION, action)
            putExtra(NotificationActionReceiver.EXTRA_RISK_LEVEL, riskLevel)
            if (confirmationId != null) {
                putExtra(NotificationActionReceiver.EXTRA_CONFIRMATION_ID, confirmationId)
            }
            if (relatedObjectType != null) {
                putExtra(NotificationActionReceiver.EXTRA_RELATED_OBJECT_TYPE, relatedObjectType)
            }
            if (relatedObjectId != null) {
                putExtra(NotificationActionReceiver.EXTRA_RELATED_OBJECT_ID, relatedObjectId)
            }
            putExtra(NotificationActionReceiver.EXTRA_ONLINE, isOnline)
            if (deviceId != null) {
                putExtra(NotificationActionReceiver.EXTRA_DEVICE_ID, deviceId)
            }
        }
        context.sendBroadcast(intent)
    }

    private data class RoutedShellIntent(val intent: Intent, val route: String?)

    private fun shellIntents(): List<RoutedShellIntent> =
        Intents.getIntents()
            .filter { it.component?.className == PimShellActivity::class.java.name }
            .map { RoutedShellIntent(it, it.getStringExtra(PimShellActivity.EXTRA_ROUTE)) }

    private fun awaitShellRoute(baseline: Int): RoutedShellIntent {
        awaitCondition("shell route intent after baseline $baseline") {
            shellIntents().size > baseline
        }
        return shellIntents().last()
    }

    private fun requestCount(): Int = synchronized(recordedActions) { recordedActions.size }

    private fun awaitCondition(description: String, timeoutMillis: Long = 20_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        throw AssertionError("Timed out after ${timeoutMillis}ms waiting for $description")
    }

    private fun awaitStableRequestCount(minimum: Int, timeoutMillis: Long = 20_000): Int {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var last = -1
        var stableSince = System.nanoTime()
        while (System.nanoTime() < deadline) {
            val current = requestCount()
            val now = System.nanoTime()
            if (current != last) {
                last = current
                stableSince = now
            } else if (last >= minimum && now - stableSince >= TimeUnit.MILLISECONDS.toNanos(1_000)) {
                return last
            }
            Thread.sleep(50)
        }
        throw AssertionError("Timed out waiting for request count to stabilize at >= $minimum")
    }

    private fun jsonResponse(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private data class RecordedNotificationAction(
        val method: String,
        val path: String,
        val authorization: String?,
        val body: String,
    )

    private companion object {
        const val DEVICE_ID = "q06-device-1"
        const val SUCCESS_BODY =
            """{"code":0,"message":"OK","data":{"result":"Executed","detailUrl":null,"message":"recorded"},"timestamp":"2026-12-15T00:00:00Z"}"""
        const val FAILURE_BODY =
            """{"code":500,"message":"q06 held first send failure","timestamp":"2026-12-15T00:00:00Z"}"""
    }
}
