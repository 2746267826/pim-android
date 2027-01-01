package com.pim.app.notes

import android.content.Context

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4

import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.contract.NativeNoteBulkPreviewStatus
import com.pim.core.contract.NativeNoteBulkReceiptStatus
import com.pim.core.contract.NativeNoteBulkResultStatus
import com.pim.core.contract.NativeNoteBulkScopeRequest
import com.pim.core.network.ApiClientProvider
import com.pim.core.settings.ServerSettingsStore

import dagger.hilt.android.EntryPointAccessors

import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

import kotlinx.coroutines.runBlocking

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteBulkRepositoryRetryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var clients: ApiClientProvider
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var server: MockWebServer
    private lateinit var previousSession: AuthSessionSnapshot
    private var previousBaseUrl: String? = null
    private lateinit var noteId: String
    private lateinit var otherNoteId: String
    private var previewStatus = "ready"
    @Volatile private var mixedRecordingPreview = false
    @Volatile private var completeMixedExecute = false
    private val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    private val receiptReads = AtomicInteger()

    @Before
    fun installSyntheticBulkServer() {
        val dependencies = EntryPointAccessors.fromApplication(context, NotesQaEntryPoint::class.java)
        clients = dependencies.apiClientProvider()
        tokens = dependencies.tokens()
        settings = dependencies.settings()
        previousSession = tokens.snapshot()
        previousBaseUrl = settings.getBaseUrl()
        noteId = UUID.randomUUID().toString()
        otherNoteId = UUID.randomUUID().toString()

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.requestUrl?.encodedPath.orEmpty()
                if (request.method == "POST" && path == "/api/v1/native-notes/bulk/scope") {
                    return jsonResponse(
                        """{"code":0,"data":{"folderIds":[],"noteIds":["$noteId"]},"message":"ok","timestamp":"2026-12-27T00:00:00Z"}""",
                    )
                }
                if (request.method == "POST" && path == "/api/v1/native-notes/bulk/preview") {
                    return jsonResponse(previewResponse(previewStatus))
                }
                if (request.method == "POST" && path == "/api/v1/native-notes/bulk/execute") {
                    if (completeMixedExecute) return jsonResponse(completedMixedReceiptResponse(request))
                    return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
                if (request.method == "POST" && path.matches(Regex("/api/v1/native-notes/bulk/[^/]+/[^/]+/close"))) {
                    val identity = path.removePrefix("/api/v1/native-notes/bulk/").split('/')
                    return jsonResponse(closedReceiptResponse(identity[0], identity[1]))
                }
                if (request.method == "GET" && path.startsWith("/api/v1/native-notes/bulk/")) {
                    return if (receiptReads.incrementAndGet() == 1) {
                        apiFailure(503, "receipt service unavailable")
                    } else {
                        apiFailure(404, "attempt not found")
                    }
                }
                return apiFailure(404, "unexpected bulk request")
            }
        }
        server.start()

        val baseUrl = server.url("/api/v1/").toString()
        settings.setBaseUrl(baseUrl)
        check(
            tokens.saveTokens(
                accessToken = "bulk-test-access-token",
                refreshToken = "bulk-test-refresh-token",
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = baseUrl,
                ownerId = UUID.randomUUID().toString(),
                ownerName = "合成批量账号",
            ),
        ) { "合成批量账号未能写入隔离会话" }
    }

    @After
    fun restoreSession() {
        runCatching {
            tokens.clear()
            val previousTokens = previousSession.tokens
            val previousServer = previousSession.serverIdentity
            if (previousTokens != null && previousServer != null) {
                val previousOwner = previousSession.ownerId
                if (previousOwner != null) {
                    tokens.saveOwned(
                        previousTokens.accessToken,
                        previousTokens.refreshToken,
                        previousTokens.expiresAtUtcMillis,
                        previousServer,
                        previousOwner,
                        previousSession.ownerName,
                    )
                } else {
                    tokens.save(
                        previousTokens.accessToken,
                        previousTokens.refreshToken,
                        previousTokens.expiresAtUtcMillis,
                        previousServer,
                    )
                }
            }
            if (previousBaseUrl.isNullOrBlank()) {
                context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
                    .edit().remove("server_base_url").commit()
            } else {
                settings.setBaseUrl(previousBaseUrl!!)
            }
        }
        runCatching { server.shutdown() }
    }

    @Test
    fun lostExecuteResponsePersistsAttemptAndReconcilesItAfterRepositoryRecreation() = runBlocking {
        val first = NoteBulkRepository(context, clients, tokens, settings)
        first.addScope(
            NativeNoteBulkScopeRequest(
                scope = "search",
                q = "会议",
                match = "all",
            ),
        )
        val scopeBody = JSONObject(requests.first().body.clone().readUtf8())
        assertEquals("search", scopeBody.getString("scope"))
        assertEquals("会议", scopeBody.getString("q"))
        assertEquals("all", scopeBody.getString("match"))
        assertEquals(true, scopeBody.isNull("noteFields"))
        assertEquals(listOf(noteId), first.state.value.selection.map { it.id })

        first.preview("move", targetFolderId = UUID.randomUUID().toString())
        val beforeAttemptRestart = NoteBulkRepository(context, clients, tokens, settings)
        beforeAttemptRestart.loadForCurrentAccount()
        assertNull(beforeAttemptRestart.state.value.preview)
        first.executePreview()

        val executeRequests = requests.filter { it.requestUrl?.encodedPath == "/api/v1/native-notes/bulk/execute" }
        assertTrue(executeRequests.isNotEmpty())
        val executePayloads = executeRequests.map { JSONObject(it.body.clone().readUtf8()) }
        val savedOperationId = executePayloads.first().getString("operationId")
        val savedAttemptId = executePayloads.first().getString("attemptId")
        // Transport retries must reuse the same operation and attempt identities.
        assertEquals(setOf(savedOperationId), executePayloads.map { it.getString("operationId") }.toSet())
        assertEquals(setOf(savedAttemptId), executePayloads.map { it.getString("attemptId") }.toSet())
        assertNotNull(UUID.fromString(savedOperationId))
        assertNotNull(UUID.fromString(savedAttemptId))
        assertNull(first.state.value.receipt)
        assertEquals(savedOperationId, first.state.value.operationId)
        assertEquals(savedAttemptId, first.state.value.attemptId)

        val recreated = NoteBulkRepository(context, clients, tokens, settings)
        recreated.reconcilePendingAttempt()

        assertEquals(savedOperationId, recreated.state.value.operationId)
        assertEquals(savedAttemptId, recreated.state.value.attemptId)
        assertEquals(NativeNoteBulkReceiptStatus.CLOSED, recreated.state.value.receipt?.status)
        assertEquals(executeRequests.size, requests.count { it.requestUrl?.encodedPath == "/api/v1/native-notes/bulk/execute" })
        assertEquals(1, requests.count { it.requestUrl?.encodedPath?.endsWith("/close") == true })
        assertEquals(2, receiptReads.get())
    }

    @Test
    fun recordingPreviewCannotStartABulkOperation() = runBlocking {
        previewStatus = "recording"
        val repository = NoteBulkRepository(context, clients, tokens, settings)
        repository.addScope(NativeNoteBulkScopeRequest(scope = "favorites"))
        repository.preview("recycle")

        val failure = runCatching { repository.executePreview() }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(false, repository.state.value.preview?.canSubmit)
        assertEquals(0, requests.count { it.requestUrl?.encodedPath == "/api/v1/native-notes/bulk/execute" })
    }

    @Test
    fun recordingRootDoesNotBlockIndependentRootAndKeepsItsFailedReceipt() = runBlocking {
        mixedRecordingPreview = true
        completeMixedExecute = true
        val repository = NoteBulkRepository(context, clients, tokens, settings)
        repository.toggle("note", noteId)
        repository.toggle("note", otherNoteId)
        repository.preview("recycle")

        assertEquals(true, repository.state.value.preview?.canSubmit)
        assertEquals(
            listOf(NativeNoteBulkPreviewStatus.RECORDING, NativeNoteBulkPreviewStatus.READY),
            repository.state.value.preview?.items?.map { it.status },
        )

        repository.executePreview()

        assertEquals(1, requests.count { it.requestUrl?.encodedPath == "/api/v1/native-notes/bulk/execute" })
        assertEquals(NativeNoteBulkReceiptStatus.COMPLETED, repository.state.value.receipt?.status)
        assertEquals(
            listOf(NativeNoteBulkResultStatus.FAILED, NativeNoteBulkResultStatus.SUCCEEDED),
            repository.state.value.receipt?.items?.map { it.status },
        )
        assertEquals(listOf(noteId), repository.state.value.selection.map { it.id })
    }

    private fun previewResponse(status: String): String {
        val items = if (mixedRecordingPreview) {
            listOf(noteId to "recording", otherNoteId to "ready")
        } else {
            listOf(noteId to status)
        }
        val itemJson = items.joinToString(",") { (id, itemStatus) ->
            """{"folderCount":0,"id":"$id","kind":"note","members":[],"name":"批量测试笔记","noteCount":1,"path":[],"status":"$itemStatus"}"""
        }
        val canSubmit = items.any { (_, itemStatus) -> itemStatus == "ready" }
        return """{"code":0,"data":{"canSubmit":$canSubmit,"folderCount":0,"items":[$itemJson],"noteCount":${items.size},"previewToken":"bulk-preview-token","targetPath":[]},"message":"ok","timestamp":"2026-12-27T00:00:00Z"}"""
    }

    private fun completedMixedReceiptResponse(request: RecordedRequest): String {
        val executeRequest = JSONObject(request.body.clone().readUtf8())
        val resultItems = JSONArray()
        val requestItems = executeRequest.getJSONArray("items")
        for (index in 0 until requestItems.length()) {
            val item = requestItems.getJSONObject(index)
            val isRecordingRoot = item.getString("id") == noteId
            resultItems.put(
                JSONObject()
                    .put("id", item.getString("id"))
                    .put("kind", item.getString("kind"))
                    .put("message", if (isRecordingRoot) "录音期间不可回收" else JSONObject.NULL)
                    .put("status", if (isRecordingRoot) "failed" else "succeeded"),
            )
        }
        val receipt = JSONObject()
            .put("attemptId", executeRequest.getString("attemptId"))
            .put("items", resultItems)
            .put("operationId", executeRequest.getString("operationId"))
            .put("recordedAt", "2026-12-27T00:00:00Z")
            .put("status", "completed")
        return JSONObject()
            .put("code", 0)
            .put("data", receipt)
            .put("message", "ok")
            .put("timestamp", "2026-12-27T00:00:00Z")
            .toString()
    }

    private fun closedReceiptResponse(operationId: String, attemptId: String): String =
        """{"code":0,"data":{"attemptId":"$attemptId","items":[],"operationId":"$operationId","recordedAt":"2026-12-27T00:00:00Z","status":"closed"},"message":"ok","timestamp":"2026-12-27T00:00:00Z"}"""

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun apiFailure(statusCode: Int, message: String): MockResponse {
        val body = """{"code":1,"data":null,"message":"$message","timestamp":"2026-12-27T00:00:00Z"}"""
        return MockResponse()
            .setResponseCode(statusCode)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
    }
}
