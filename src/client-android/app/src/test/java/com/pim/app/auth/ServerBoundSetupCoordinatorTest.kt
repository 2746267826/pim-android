package com.pim.app.auth

import com.pim.core.auth.ServerBoundSetupCoordinator
import com.pim.core.auth.ServerBoundSetupResult
import com.pim.core.auth.ServerBoundSetupTransport
import com.pim.core.auth.SetupServerBinding
import com.pim.core.auth.SetupServerIdentitySource
import com.pim.core.contract.SetupInitializeRequest
import com.pim.core.contract.SetupStatusResponse
import com.pim.core.contract.StringApiResponse
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerBoundSetupCoordinatorTest {
    @Test
    fun statusUsesTheCapturedTrustedOrigin() = runBlocking {
        val source = MutableIdentitySource(SERVER_A)
        val transport = RecordingSetupTransport(status = SetupStatusResponse(needsSetup = true))
        val coordinator = ServerBoundSetupCoordinator(source, transport)

        val result = coordinator.getStatus()

        assertEquals(ServerBoundSetupResult.Success(SetupStatusResponse(needsSetup = true)), result)
        assertEquals(SERVER_A, transport.capturedIdentity.get())
        assertEquals(1, transport.statusCalls.get())
    }

    @Test
    fun initializeIsSentOnlyToTheCapturedTrustedOrigin() = runBlocking {
        val source = MutableIdentitySource(SERVER_A)
        val transport = RecordingSetupTransport()
        val coordinator = ServerBoundSetupCoordinator(source, transport)
        val request = validRequest()

        val result = coordinator.initialize(request)

        assertTrue(result is ServerBoundSetupResult.Success)
        assertEquals(SERVER_A, transport.capturedIdentity.get())
        assertEquals(request, transport.capturedRequest.get())
        assertEquals(1, transport.initializeCalls.get())
    }

    @Test
    fun missingOrAmbiguousServerIdentityFailsClosedBeforeCallingTransport() = runBlocking {
        val invalidIdentities = listOf(
            null,
            "",
            "not-a-url",
            "https://server-a.example/api/v1/",
            "https://user:pass@server-a.example",
            "https://server-a.example?redirect=https://server-b.example",
        )

        invalidIdentities.forEach { identity ->
            val source = MutableIdentitySource(identity)
            val transport = RecordingSetupTransport()
            val coordinator = ServerBoundSetupCoordinator(source, transport)

            assertEquals(ServerBoundSetupResult.InvalidServer, coordinator.getStatus())
            assertEquals(ServerBoundSetupResult.InvalidServer, coordinator.initialize(validRequest()))
            assertEquals(0, transport.statusCalls.get())
            assertEquals(0, transport.initializeCalls.get())
        }
    }

    @Test
    fun serverChangeDuringStatusIsDiscardedAsStale() = runBlocking {
        val source = MutableIdentitySource(SERVER_A)
        val transport = RecordingSetupTransport(
            status = SetupStatusResponse(needsSetup = false),
            onStatus = { source.switchTo(SERVER_B) },
        )
        val coordinator = ServerBoundSetupCoordinator(source, transport)

        assertEquals(ServerBoundSetupResult.StaleServer, coordinator.getStatus())
        assertEquals(SERVER_A, transport.capturedIdentity.get())
    }

    @Test
    fun serverChangeDuringInitializeIsDiscardedAsStale() = runBlocking {
        val source = MutableIdentitySource(SERVER_A)
        val transport = RecordingSetupTransport(
            onInitialize = { source.switchTo(SERVER_B) },
        )
        val coordinator = ServerBoundSetupCoordinator(source, transport)

        assertEquals(ServerBoundSetupResult.StaleServer, coordinator.initialize(validRequest()))
        assertEquals(1, transport.initializeCalls.get())
    }

    @Test
    fun serverSwitchAwayAndBackDuringStatusIsDiscardedAsStale() = runBlocking {
        val source = MutableIdentitySource(SERVER_A)
        val transport = RecordingSetupTransport(
            status = SetupStatusResponse(needsSetup = false),
            onStatus = {
                source.switchTo(SERVER_B)
                source.switchTo(SERVER_A)
            },
        )
        val coordinator = ServerBoundSetupCoordinator(source, transport)

        assertEquals(ServerBoundSetupResult.StaleServer, coordinator.getStatus())
        assertEquals(SERVER_A, transport.capturedIdentity.get())
        assertEquals(1, transport.statusCalls.get())
    }

    @Test
    fun serverSwitchAwayAndBackDuringInitializeIsDiscardedAsStale() = runBlocking {
        val source = MutableIdentitySource(SERVER_A)
        val transport = RecordingSetupTransport(
            onInitialize = {
                source.switchTo(SERVER_B)
                source.switchTo(SERVER_A)
            },
        )
        val coordinator = ServerBoundSetupCoordinator(source, transport)
        val request = validRequest()

        assertEquals(ServerBoundSetupResult.StaleServer, coordinator.initialize(request))
        assertEquals(SERVER_A, transport.capturedIdentity.get())
        assertEquals(request, transport.capturedRequest.get())
        assertEquals(1, transport.initializeCalls.get())
    }

    @Test
    fun invalidInitializePayloadFailsClosedBeforeCallingTransport() = runBlocking {
        val invalidRequests = listOf(
            validRequest(token = ""),
            validRequest(token = "t".repeat(129)),
            validRequest(username = ""),
            validRequest(username = "u".repeat(51)),
            validRequest(password = "p".repeat(7)),
            validRequest(password = "p".repeat(101)),
        )

        invalidRequests.forEach { request ->
            val source = MutableIdentitySource(SERVER_A)
            val transport = RecordingSetupTransport()
            val coordinator = ServerBoundSetupCoordinator(source, transport)

            val result = coordinator.initialize(request)

            assertTrue(result is ServerBoundSetupResult.InvalidRequest)
            assertEquals(0, transport.initializeCalls.get())
        }
    }

    @Test
    fun transportFailureIsReportedWithoutAStaleSuccess() = runBlocking {
        val source = MutableIdentitySource(SERVER_A)
        val failure = IllegalStateException("network down")
        val transport = RecordingSetupTransport(failure = failure)
        val coordinator = ServerBoundSetupCoordinator(source, transport)

        val result = coordinator.initialize(validRequest())

        assertEquals(ServerBoundSetupResult.Failure(failure), result)
    }

    @Test
    fun cancellationIsPropagated() {
        val source = MutableIdentitySource(SERVER_A)
        val transport = RecordingSetupTransport(failure = CancellationException("cancelled"))
        val coordinator = ServerBoundSetupCoordinator(source, transport)

        assertThrows(CancellationException::class.java) {
            runBlocking { coordinator.getStatus() }
        }
    }

    private fun validRequest(
        token: String = "bootstrap-token",
        username: String = "root",
        password: String = "correct-horse",
    ): SetupInitializeRequest {
        return SetupInitializeRequest(
            token = token,
            username = username,
            password = password,
        )
    }

    private companion object {
        const val SERVER_A = "https://server-a.example"
        const val SERVER_B = "https://server-b.example"
    }
}

private class MutableIdentitySource(
    private var value: String?,
    private var generation: Long = 0L,
) : SetupServerIdentitySource {
    override fun currentServerBinding(): SetupServerBinding? =
        value?.let { SetupServerBinding(it, generation) }

    fun switchTo(next: String) {
        value = next
        generation += 1
    }
}

private class RecordingSetupTransport(
    private val status: SetupStatusResponse = SetupStatusResponse(needsSetup = false),
    private val initializeResponse: StringApiResponse = StringApiResponse(
        code = 0,
        data = "管理员已创建",
        message = "ok",
        timestamp = "2026-12-04T00:00:00Z",
    ),
    private val onStatus: (() -> Unit)? = null,
    private val onInitialize: (() -> Unit)? = null,
    private val failure: Exception? = null,
) : ServerBoundSetupTransport {
    val statusCalls = AtomicInteger()
    val initializeCalls = AtomicInteger()
    val capturedIdentity = AtomicReference<String>()
    val capturedRequest = AtomicReference<SetupInitializeRequest>()

    override suspend fun getStatus(serverIdentity: String): SetupStatusResponse {
        capturedIdentity.set(serverIdentity)
        statusCalls.incrementAndGet()
        onStatus?.invoke()
        failure?.let { throw it }
        return status
    }

    override suspend fun initialize(
        serverIdentity: String,
        request: SetupInitializeRequest
    ): StringApiResponse {
        capturedIdentity.set(serverIdentity)
        capturedRequest.set(request)
        initializeCalls.incrementAndGet()
        onInitialize?.invoke()
        failure?.let { throw it }
        return initializeResponse
    }
}
