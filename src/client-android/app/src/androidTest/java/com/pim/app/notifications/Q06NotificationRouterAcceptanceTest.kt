package com.pim.app.notifications

import android.app.Activity
import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.Intents.intending
import androidx.test.espresso.intent.matcher.IntentMatchers.anyIntent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.app.ui.shell.PimShellActivity
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.contract.EndpointNotificationActionRequest
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.io.IOException
import java.net.InetAddress
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

/**
 * Q06 connected acceptance: formal notification entry -> routing -> action dispatch.
 *
 * Q06 connected 验收：正式通知入口到路由与动作分发。
 *
 * Entry under test is the manifest-declared [NotificationActionReceiver] reached by a
 * system-delivered explicit broadcast ([Context.sendOrderedBroadcast]), running the real Hilt
 * graph, WorkManager and Retrofit/OkHttp stack against an isolated loopback MockWebServer.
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
 * only ExecuteOnline is deduplicated, scoped to the server and owner and keyed by deviceId
 * (existing extras with the default fallback), action, riskLevel, confirmationId,
 * relatedObjectType and relatedObjectId. A same-key delivery that arrives while the
 * first send is in flight waits for that send's outcome: it skips when the first send
 * succeeded, and issues its own single send serially when the first send failed. A
 * failed send never marks the key executed and never retries by itself, so a later
 * same-key delivery may still execute. The counterexamples below prove that changing
 * any single key element still executes, and that a different key is never blocked by
 * an in-flight first send. Keys compare raw values: an explicit empty string and an
 * absent (null) optional element are different keys, matching the router/dispatcher
 * raw-value semantics and the unchanged request body. Deduplication is in-process only.
 * The separate persisted session identity is checked again when each worker attaches
 * authorization, so old queued actions cannot follow a re-login.
 *
 * NOT-VERIFIED: real vendor push delivery and OEM differences (no real device), and
 * any server-side idempotency in pim-api. Location-action branches of the receiver
 * (pause/resume/sync/live-update cancel) are covered by Robolectric JVM tests and stay
 * out of this devices-contract scope.
 */
@RunWith(AndroidJUnit4::class)
class Q06NotificationRouterAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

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
    private val secondRequestEntered = CountDownLatch(1)
    private val notificationRequestAttempts = AtomicInteger(0)
    private val refreshAttempts = AtomicInteger(0)
    @Volatile private var heldFirstResponseStatus: Int? = null
    @Volatile private var firstResponseOverride: MockResponse? = null

    private lateinit var server: MockWebServer
    private val servers = mutableListOf<MockWebServer>()
    private lateinit var workManager: WorkManager
    private lateinit var logs: StructuredLogRepository
    private var initialWorkIds = emptySet<UUID>()
    private val expectedFailures = linkedMapOf<UUID, String?>()
    private val broadcastCompletions = mutableListOf<CountDownLatch>()
    private var intentsInitialized = false
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager
    private var oldBaseUrl: String? = null
    private var oldSession: AuthSessionSnapshot? = null

    @Before
    fun setUp() {
        val deps = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
        settings = deps.serverSettingsStore()
        tokens = deps.tokenManager()
        logs = deps.structuredLogRepository()
        workManager = WorkManager.getInstance(context)
        initialWorkIds = notificationWork().map { it.id }.toSet()
        oldBaseUrl = settings.getBaseUrl()
        oldSession = tokens.snapshot()

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath
                if (path == "/api/v1/auth/refresh") refreshAttempts.incrementAndGet()
                if (request.method == "POST" && path != null && "/notification-actions" in path) {
                    recordedActions += RecordedNotificationAction(
                        method = request.method.orEmpty(),
                        path = path,
                        port = request.requestUrl!!.port,
                        authorization = request.getHeader("Authorization"),
                        body = request.body.readUtf8(),
                    )
                    val attempt = notificationRequestAttempts.incrementAndGet()
                    if (attempt == 2) secondRequestEntered.countDown()
                    if (attempt == 1) firstResponseOverride?.let { return it }
                    val heldStatus = heldFirstResponseStatus
                    if (heldStatus != null && attempt == 1) {
                        firstHeldRequestEntered.countDown()
                        if (!firstHeldRequestRelease.await(50, TimeUnit.SECONDS)) {
                            return jsonResponse(504, FAILURE_BODY)
                        }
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
        startServer(server)
        signIn(server, OWNER_A, ACCESS_A)
        Intents.init()
        intentsInitialized = true
        intending(anyIntent()).respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK, null))
    }

    private fun startServer(target: MockWebServer) {
        target.start(InetAddress.getByName("127.0.0.1"), 0)
        servers += target
    }

    private fun signIn(target: MockWebServer, ownerId: String?, access: String) {
        val baseUrl = "http://127.0.0.1:${target.port}/api/v1/"
        if (settings.getBaseUrl() != baseUrl) settings.setBaseUrl(baseUrl)
        check(tokens.saveTokens(
            accessToken = access,
            refreshToken = "q06-test-refresh",
            expiresAt = "2099-01-01T00:00:00Z",
            serverUrl = baseUrl,
            ownerId = ownerId,
            ownerName = "Q06 通知账号",
        )) { "合成 Q06 通知账号未能写入隔离会话" }
    }

    private fun anotherServer(): MockWebServer = MockWebServer().also {
        it.dispatcher = server.dispatcher
        startServer(it)
    }

    @After
    fun tearDown() {
        firstHeldRequestRelease.countDown()
        val failures = mutableListOf<Throwable>()
        fun cleanup(block: () -> Unit) {
            runCatching(block).exceptionOrNull()?.let { failures += it }
        }
        // Drain even when an assertion failed before the test could release its response or
        // register the work ID. A recorded request alone says nothing about response consumption.
        cleanup {
            for (completion in broadcastCompletions) {
                assertTrue("Unfinished notification broadcast", completion.await(10, TimeUnit.SECONDS))
            }
        }
        if (::workManager.isInitialized) cleanup { awaitFinishedWork(100_000) }
        if (intentsInitialized) cleanup { Intents.release() }
        if (oldSession != null) cleanup { restoreSession() }
        servers.forEach { target -> cleanup { target.shutdown() } }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun restoreSession() {
        check(tokens.clear())
        val previousBase = oldBaseUrl
        if (previousBase.isNullOrBlank()) settings.clearBaseUrl() else settings.setBaseUrl(previousBase)
        assertEquals(previousBase, settings.getBaseUrl())
        val session = requireNotNull(oldSession)
        val previous = session.tokens ?: return
        val identity = requireNotNull(session.serverIdentity)
        val ownerId = session.ownerId
        val restored = if (ownerId == null) {
            tokens.save(previous.accessToken, previous.refreshToken, previous.expiresAtUtcMillis, identity)
        } else {
            tokens.saveOwned(
                previous.accessToken, previous.refreshToken, previous.expiresAtUtcMillis,
                identity, ownerId, session.ownerName,
            )
        }
        check(restored) { "未能恢复测试前的登录会话" }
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

        assertEquals("One acknowledged notification action", 1, completedRequestCount())
        val recorded = synchronized(recordedActions) { recordedActions.first() }

        assertEquals("POST", recorded.method)
        assertEquals("/api/v1/endpoints/$DEVICE_ID/notification-actions", recorded.path)
        assertTrue(
            "request must carry the isolated session bearer token",
            recorded.authorization == "Bearer $ACCESS_A",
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
            expectWork = false,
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
            expectWork = false,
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
            expectWork = false,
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
            expectWork = false,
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
        assertEquals(1, completedRequestCount())

        deliverNotificationAction(
            action = "snooze",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-distinct",
            isOnline = true,
            deviceId = deviceId,
        )
        val afterAction = completedRequestCount()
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
        val afterConfirmation = completedRequestCount()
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
        val afterRelatedType = completedRequestCount()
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
        val afterRelatedId = completedRequestCount()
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
        val afterRiskLevel = completedRequestCount()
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
        val afterEmptyShape = completedRequestCount()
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
        val afterDeviceId = completedRequestCount()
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
        assertEquals(1, completedRequestCount())
        assertEquals("/api/v1/endpoints/android-companion/notification-actions", recordedActions.single().path)

        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-task-duplicate",
            isOnline = true,
            deviceId = null,
        )
        val executions = completedRequestCount()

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
            awaitWaitingDelivery()
            assertFalse(
                "Exceeding the former 10-second wait must not start a second POST",
                secondRequestEntered.await(11, TimeUnit.SECONDS),
            )
            awaitWaitingDelivery()
            assertEquals(
                "second delivery must wait for the in-flight first send, not post concurrently",
                1,
                requestCount(),
            )

            firstHeldRequestRelease.countDown()
            val afterSuccess = completedRequestCount()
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
            val afterLaterDuplicate = completedRequestCount()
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
                expectedFailure = "HTTP 500",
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
            awaitWaitingDelivery()
            assertEquals(
                "second delivery must wait for the in-flight first send, not post concurrently",
                1,
                requestCount(),
            )

            firstHeldRequestRelease.countDown()
            val executions = completedRequestCount()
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
            val afterLaterDuplicate = completedRequestCount()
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
                expectedFailure = "HTTP 500",
            )
            awaitCondition("held first notification POST to reach isolated server") {
                firstHeldRequestEntered.count == 0L
            }
            firstHeldRequestRelease.countDown()

            val afterFailure = completedRequestCount()
            assertEquals(
                "a failed first send must not retry by itself",
                1,
                afterFailure,
            )

            deliverNotificationAction(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-task-failure-then-new",
                isOnline = true,
                deviceId = "q06-failure-then-new-device",
            )
            val afterNewDelivery = completedRequestCount()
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
            assertTrue("Distinct-key POST must run while the first send is held",
                secondRequestEntered.await(20, TimeUnit.SECONDS))
            val second = recordedActions[1]
            assertEquals("q06-task-held-b", JSONObject(second.body).getString("relatedObjectId"))

            firstHeldRequestRelease.countDown()
            val executions = completedRequestCount()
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
    fun connectionRefusedEndsDeliveryWithRedactedDiagnosticAndReceiverRemainsUsable() {
        val closed = MockWebServer()
        closed.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            signIn(closed, OWNER_A, ACCESS_A)
        } finally {
            closed.shutdown()
        }
        val started = System.currentTimeMillis()
        deliverTask("q06-refused", expectedFailure = "ConnectException")
        assertEquals(0, completedRequestCount())
        val events = runBlocking { logs.recent(50) }
        assertTrue("A connection failure must leave a safe, actionable diagnostic", events.any {
            it.occurredAtUtc >= started && it.level == "warn" && it.tag == NotificationActionWorker.TAG &&
                it.message == "Notification action failed (ConnectException)" && it.throwable == null
        })
        signIn(server, OWNER_A, ACCESS_A)
        deliverTask("q06-refused")
        assertEquals(1, completedRequestCount())
    }

    @Test
    fun disconnectAfterPostDoesNotReplayAndNextDeliveryMaySend() {
        firstResponseOverride = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        deliverTask("q06-disconnected", expectedFailure = "IOException")
        assertEquals("A lost response must not cause an automatic POST", 1, completedRequestCount())
        deliverTask("q06-disconnected")
        assertEquals(2, completedRequestCount())
    }

    @Test
    fun retryAfterZeroDoesNotAuthorizeAnotherPost() {
        firstResponseOverride = jsonResponse(503, FAILURE_BODY).setHeader("Retry-After", "0")
        deliverTask("q06-retry-after", expectedFailure = "HTTP 503")
        assertEquals(1, completedRequestCount())
    }

    @Test
    fun notificationActionCannotFollowRedirectToAnotherOrigin() {
        val other = anotherServer()
        val target = other.url("/api/v1/endpoints/$DEVICE_ID/notification-actions")
        firstResponseOverride = jsonResponse(307, FAILURE_BODY).setHeader("Location", target.toString())
        deliverTask("q06-redirect", expectedFailure = "HTTP 307")
        assertEquals(1, completedRequestCount())
        assertEquals("The redirect target must receive no request", 0, other.requestCount)
    }

    @Test
    fun unauthorizedActionDoesNotRefreshAndReplay() {
        firstResponseOverride = jsonResponse(401, FAILURE_BODY)
        deliverTask("q06-unauthorized", expectedFailure = "HTTP 401")
        assertEquals(1, completedRequestCount())
        assertEquals(0, refreshAttempts.get())
    }

    @Test
    fun failedPreflightRefreshIsReportedWithoutSendingTheAction() {
        val origin = requireNotNull(tokens.snapshot().serverIdentity)
        check(tokens.saveOwned(
            ACCESS_A, "i12-pkbrswu", System.currentTimeMillis() + 2_000, origin, OWNER_A, null,
        ))
        awaitCondition("temporary session to expire before sending") { tokens.isExpired() }
        // The isolated server rejects the refresh with HTTP 404, before any action can be sent.
        deliverTask("q06-refresh-failure", expectedFailure = "IOException")
        assertEquals(0, completedRequestCount())
        assertEquals(1, refreshAttempts.get())
        signIn(server, OWNER_A, ACCESS_A)
        deliverTask("q06-refresh-failure")
        assertEquals(1, completedRequestCount())
    }

    @Test
    fun rejectedEnvelopeDoesNotRecordSuccess() {
        firstResponseOverride = jsonResponse(200, FAILURE_BODY)
        deliverTask("q06-rejected", expectedFailure = "IOException")
        assertEquals(1, completedRequestCount())
        deliverTask("q06-rejected")
        assertEquals(2, completedRequestCount())
    }

    @Test
    fun sameActionIsScopedToServerAndOwnerButNotTokenRotation() {
        val id = "q06-scoped"
        deliverTask(id)
        assertEquals(1, completedRequestCount())
        signIn(server, OWNER_A, "q06-rotated")
        deliverTask(id)
        assertEquals("Token rotation keeps the same owner", 1, completedRequestCount())

        signIn(server, OWNER_B, ACCESS_B)
        deliverTask(id)
        assertEquals(2, completedRequestCount())
        val other = anotherServer()
        signIn(other, OWNER_B, ACCESS_B)
        deliverTask(id)
        assertEquals(3, completedRequestCount())
        assertEquals(listOf(server.port, server.port, other.port), recordedActions.map { it.port })
        assertTrue(recordedActions[0].authorization == "Bearer $ACCESS_A")
        assertTrue(recordedActions.drop(1).all { it.authorization == "Bearer $ACCESS_B" })

        signIn(server, OWNER_A, ACCESS_A)
        deliverTask(id)
        assertEquals("An earlier success for the original owner still counts", 3, completedRequestCount())
    }

    @Test
    fun waitingActionCannotUseAnotherOwnerOnTheSameServer() {
        assertWaitingActionStaysBound("q06-owner-switch") { signIn(server, OWNER_B, ACCESS_B) }
    }

    @Test
    fun waitingActionCannotFollowNewServerForTheSameOwner() {
        val other = anotherServer()
        assertWaitingActionStaysBound("q06-server-switch") { signIn(other, OWNER_A, ACCESS_B) }
        assertEquals(other.port, recordedActions.last().port)
    }

    @Test
    fun logoutAndLoginAsSameOwnerInvalidatesTheWaitingAction() {
        assertWaitingActionStaysBound("q06-login-switch") {
            check(tokens.clear())
            signIn(server, OWNER_A, ACCESS_B)
        }
    }

    @Test
    fun persistentSessionIdentitySurvivesReconstructionAndRejectsOldAndLegacyWork() {
        val previousSession = tokens.snapshot()
        val previousIdentity = requireNotNull(previousSession.sessionIdentity)
        assertEquals(previousIdentity, TokenManager(context).snapshot().sessionIdentity)

        val previousBinding = BoundUploadSession(
            requireNotNull(previousSession.serverIdentity),
            requireNotNull(previousSession.ownerId),
        )
        val oldQueuedWork = NotificationActionWorker.request(
            previousBinding,
            previousIdentity,
            DEVICE_ID,
            EndpointNotificationActionRequest(
                action = "dismiss",
                riskLevel = "L1LowRiskAction",
                relatedObjectType = "task",
                relatedObjectId = "q06-old-session-task",
            ),
        )

        check(tokens.clear())
        signIn(server, OWNER_A, ACCESS_B)
        val currentIdentity = requireNotNull(tokens.snapshot().sessionIdentity)
        assertFalse("Same-owner relogin must rotate the persisted identity", previousIdentity == currentIdentity)
        assertEquals(currentIdentity, TokenManager(context).snapshot().sessionIdentity)

        enqueueWork(oldQueuedWork, "UploadSessionChangedException")
        enqueueLegacyWorkWithoutSessionIdentity()

        assertEquals("Old and pre-migration work must send no action", 0, completedRequestCount())
    }

    private fun assertWaitingActionStaysBound(id: String, changeSession: () -> Unit) {
        heldFirstResponseStatus = 500
        try {
            deliverTask(id, expectedFailure = "HTTP 500")
            assertTrue("First POST did not arrive", firstHeldRequestEntered.await(20, TimeUnit.SECONDS))
            deliverTask(id, expectedFailure = "UploadSessionChangedException")
            awaitWaitingDelivery()
            changeSession()
            firstHeldRequestRelease.countDown()
            assertEquals("The old duplicate must not be sent under a later login", 1, completedRequestCount())
            assertTrue(recordedActions.single().authorization == "Bearer $ACCESS_A")

            deliverTask(id)
            assertEquals("A new action belongs to the new session", 2, completedRequestCount())
            assertTrue(recordedActions.last().authorization == "Bearer $ACCESS_B")
        } finally {
            firstHeldRequestRelease.countDown()
        }
    }

    @Test
    fun missingOwnerOrSessionCannotEnqueueOrSuppressALaterSignedInAction() {
        signIn(server, null, ACCESS_B)
        deliverTask("q06-unbound", expectWork = false)
        check(tokens.clear())
        deliverTask("q06-unbound", expectWork = false)
        assertEquals(0, completedRequestCount())
        signIn(server, OWNER_A, ACCESS_A)
        deliverTask("q06-unbound")
        assertEquals(1, completedRequestCount())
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
        assertEquals(1, completedRequestCount())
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
        val afterAbsent = completedRequestCount()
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
        val afterEmptyDuplicate = completedRequestCount()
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

    private fun deliverTask(id: String, expectedFailure: String? = null, expectWork: Boolean = true) {
        deliverNotificationAction(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = id,
            isOnline = true,
            deviceId = DEVICE_ID,
            expectWork = expectWork,
            expectedFailure = expectedFailure,
        )
    }

    private fun enqueueLegacyWorkWithoutSessionIdentity() {
        val session = tokens.snapshot()
        val binding = BoundUploadSession(
            requireNotNull(session.serverIdentity),
            requireNotNull(session.ownerId),
        )
        val request = EndpointNotificationActionRequest(
            action = "dismiss",
            riskLevel = "L1LowRiskAction",
            relatedObjectType = "task",
            relatedObjectId = "q06-legacy-queued-task",
        )
        val work = OneTimeWorkRequestBuilder<NotificationActionWorker>()
            .addTag(NotificationActionWorker.TAG)
            .setInputData(workDataOf(
                NotificationActionWorker.SERVER to binding.serverIdentity,
                NotificationActionWorker.OWNER to binding.ownerId,
                NotificationActionWorker.GENERATION to tokens.sessionIdentityGeneration(),
                NotificationActionWorker.DEVICE to DEVICE_ID,
                NotificationActionWorker.REQUEST to Json.encodeToString(request),
            ))
            .build()

        enqueueWork(work, "SessionIdentityMissing")
    }

    private fun enqueueWork(work: OneTimeWorkRequest, expectedFailure: String?) {
        workManager.enqueue(work).result.get(10, TimeUnit.SECONDS)
        expectedFailures[work.id] = expectedFailure
    }

    private fun deliverNotificationAction(
        action: String,
        riskLevel: String,
        confirmationId: String? = null,
        relatedObjectType: String? = null,
        relatedObjectId: String? = null,
        isOnline: Boolean,
        deviceId: String?,
        expectWork: Boolean = true,
        expectedFailure: String? = null,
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
        // The final receiver runs after the manifest receiver finishes its goAsync handoff.
        val completion = CountDownLatch(1)
        broadcastCompletions += completion
        context.sendOrderedBroadcast(
            intent, null,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    completion.countDown()
                }
            },
            null, Activity.RESULT_CANCELED, null, null,
        )
        assertTrue("Notification broadcast did not finish", completion.await(15, TimeUnit.SECONDS))
        val submitted = notificationWork().filter { it.id !in initialWorkIds && it.id !in expectedFailures }
        if (!expectWork) {
            assertTrue("Rejected action must not enqueue work", submitted.isEmpty())
            return
        }
        assertEquals("Each online delivery must enqueue one action", 1, submitted.size)
        expectedFailures[submitted.single().id] = expectedFailure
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

    private fun notificationWork(): List<WorkInfo> =
        workManager.getWorkInfosByTag(NotificationActionWorker.TAG).get(10, TimeUnit.SECONDS)

    private fun awaitWaitingDelivery() {
        val waiting = runBlocking {
            withTimeout(20_000) {
                workManager.getWorkInfoByIdFlow(expectedFailures.keys.last()).filterNotNull().first {
                    it.state.isFinished || it.progress.getBoolean(NotificationActionWorker.WAITING, false)
                }
            }
        }
        assertEquals("The duplicate must be waiting for its sender", WorkInfo.State.RUNNING, waiting.state)
    }

    private fun awaitFinishedWork(timeoutMillis: Long): List<WorkInfo> = runBlocking {
        withTimeout(timeoutMillis) {
            workManager.getWorkInfosByTagFlow(NotificationActionWorker.TAG)
                .map { all -> all.filterNot { it.id in initialWorkIds } }
                .first { current ->
                    current.size >= expectedFailures.size && current.all { it.state.isFinished }
                }
        }
    }

    private fun completedRequestCount(): Int {
        val completed = awaitFinishedWork(20_000)
        assertEquals("Unexpected action work", expectedFailures.keys, completed.map { it.id }.toSet())
        for (work in completed) {
            val failure = expectedFailures[work.id]
            val expected = if (failure == null) WorkInfo.State.SUCCEEDED else WorkInfo.State.FAILED
            val reason = work.outputData.getString(NotificationActionWorker.FAILURE)
            assertEquals("Unexpected action result ($reason)", expected, work.state)
            assertEquals(failure, reason)
        }
        return requestCount()
    }

    private fun jsonResponse(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private data class RecordedNotificationAction(
        val method: String,
        val path: String,
        val port: Int,
        val authorization: String?,
        val body: String,
    )

    private companion object {
        const val OWNER_A = "a0000000-0000-4000-8000-000000000906"
        const val OWNER_B = "b0000000-0000-4000-8000-000000000906"
        const val ACCESS_A = "q06-isolated-a"
        const val ACCESS_B = "q06-isolated-b"
        const val DEVICE_ID = "q06-device-1"
        const val SUCCESS_BODY =
            """{"code":0,"message":"OK","data":{"result":"Executed","detailUrl":null,"message":"recorded"},"timestamp":"2026-12-15T00:00:00Z"}"""
        const val FAILURE_BODY =
            """{"code":500,"message":"q06 held first send failure","timestamp":"2026-12-15T00:00:00Z"}"""
    }
}
