package com.pim.app.notes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.HttpException

@RunWith(AndroidJUnit4::class)
class A05FolderCreateRetryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var organization: NoteOrganizationRepository
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var clients: ApiClientProvider
    private lateinit var server: MockWebServer
    private lateinit var previousSession: AuthSessionSnapshot
    private var previousBaseUrl: String? = null
    private val folderRequests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    private val folderPayloads = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
    private val folderDeleteRequests = Collections.synchronizedList(mutableListOf<String>())
    private val createdFolderIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val deletedFolderIds = Collections.synchronizedSet(mutableSetOf<String>())
    private var createdFolderId: String? = null

    @Before
    fun installSyntheticFolderServer() {
        val dependencies = EntryPointAccessors.fromApplication(context, NotesQaEntryPoint::class.java)
        organization = dependencies.organization()
        clients = dependencies.apiClientProvider()
        tokens = dependencies.tokens()
        settings = dependencies.settings()
        previousSession = tokens.snapshot()
        previousBaseUrl = settings.getBaseUrl()

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                if (request.method == "GET" && path.endsWith("/delete-preview")) {
                    val folderId = path.removeSuffix("/delete-preview").substringAfterLast('/')
                    return jsonResponse(folderPreviewResponse(folderId))
                }
                if (request.method == "GET" && path == "/api/v1/recycle-bin") {
                    return jsonResponse(
                        """{"code":0,"data":{"items":[],"page":1,"pageSize":100,"totalCount":0},"message":"ok","timestamp":"2026-12-26T00:00:00Z"}""",
                    )
                }
                if (request.method == "DELETE" && path.startsWith("/api/v1/native-notes/folders/")) {
                    val folderId = path.substringAfterLast('/')
                    val token = request.requestUrl?.queryParameter("expectedPreviewToken").orEmpty()
                    folderDeleteRequests += token
                    if (token != FOLDER_DELETE_PREVIEW_TOKEN) return apiFailure(409, "stale folder preview")
                    if (deletedFolderIds.add(folderId)) return apiFailure(503, "service unavailable after folder deletion")
                    return jsonResponse(folderRecycleResponse(folderId))
                }
                if (request.method != "POST" || path != "/api/v1/native-notes/folders") {
                    if (request.method == "GET" && path == "/api/v1/native-notes/folders") {
                        val id = createdFolderId?.takeIf { it !in deletedFolderIds }
                        val folders = if (id == null) "" else
                            """{"folderId":"$id","parentFolderId":null,"name":"A05 重试目录","createdAt":"2026-12-26T00:00:00Z","updatedAt":"2026-12-26T00:00:00Z"}"""
                        return jsonResponse(
                            """{"code":0,"data":[$folders],"message":"ok","timestamp":"2026-12-26T00:00:00Z"}""",
                        )
                    }
                    if (request.method == "GET" && path == "/api/v1/native-notes/directory") {
                        return jsonResponse(
                            """{"code":0,"data":{"folder":null,"folders":[],"items":[],"nextCursor":null,"offset":0,"path":[],"total":0},"message":"ok","timestamp":"2026-12-26T00:00:00Z"}""",
                        )
                    }
                    return apiFailure(404, "test only serves folder creation")
                }

                folderRequests += request
                val body = JSONObject(request.body.clone().readUtf8())
                val requestedFolderId = body.getString("folderId")
                val name = body.getString("name")
                folderPayloads += requestedFolderId to name

                val existingId = createdFolderId
                return if (existingId == null) {
                    createdFolderId = requestedFolderId
                    createdFolderIds += requestedFolderId
                    apiFailure(503, "service unavailable after folder creation")
                } else {
                    if (requestedFolderId != existingId) return apiFailure(409, "retry used a new folder identity")
                    folderResponse(
                        folderId = existingId,
                        name = "A05 重试目录",
                        parentFolderId = null,
                    )
                }
            }
        }
        server.start()

        val baseUrl = server.url("/api/v1/").toString()
        settings.setBaseUrl(baseUrl)
        check(
            tokens.saveTokens(
                accessToken = "a05-folder-create-test-token",
                refreshToken = "a05-folder-create-test-refresh",
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = baseUrl,
                ownerId = UUID.randomUUID().toString(),
                ownerName = "合成目录账号",
            ),
        ) { "合成目录账号未能写入隔离会话" }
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
    fun retryAfterServerCreationAndServiceFailureReusesFolderIdentity() {
        val firstAttempt = runCatching {
            runBlocking { organization.createFolder("  A05 重试目录  ", null) }
        }
        assertFalse("服务端写入目录后返回 503，应保留本机重试凭证", firstAttempt.isSuccess)
        assertEquals(503, (firstAttempt.exceptionOrNull() as? HttpException)?.code())

        organization = NoteOrganizationRepository(context, clients, tokens, settings)
        assertEquals(1, runBlocking { organization.reconcilePendingOperations() })
        val created = organization.state.value.folders.single()
        assertEquals(createdFolderId, created.folderId)
        assertEquals(2, folderRequests.size)
        assertEquals(1, createdFolderIds.size)

        val payloads = folderPayloads.toList()
        val requestIds = payloads.map { it.first }
        assertEquals(requestIds.first(), requestIds.last())
        assertEquals(created.folderId, requestIds.first())
        assertEquals(listOf("A05 重试目录", "A05 重试目录"), payloads.map { it.second })
        assertEquals("A05 重试目录", created.name)
    }

    @Test
    fun folderRecycleReplaysPersistedPreviewAfterServerCommitAndServiceFailure() {
        val folderId = UUID.randomUUID().toString()
        createdFolderId = folderId
        createdFolderIds += folderId
        val preview = runBlocking { organization.previewDeleteFolder(folderId) }

        val firstAttempt = runCatching {
            runBlocking { organization.deleteFolder(folderId, preview.previewToken) }
        }
        assertFalse("服务端写入回收记录后返回 503，应保留删除重试凭证", firstAttempt.isSuccess)
        assertEquals(503, (firstAttempt.exceptionOrNull() as? HttpException)?.code())

        organization = NoteOrganizationRepository(context, clients, tokens, settings)
        assertEquals(1, runBlocking { organization.reconcilePendingOperations() })
        assertEquals(1, deletedFolderIds.size)
        assertEquals(listOf(FOLDER_DELETE_PREVIEW_TOKEN, FOLDER_DELETE_PREVIEW_TOKEN), folderDeleteRequests.toList())
        assertFalse(organization.state.value.lastFolderRecycle?.changed ?: true)
    }

    private fun folderResponse(folderId: String, name: String, parentFolderId: String?): MockResponse {
        val parentJson = parentFolderId?.let { "\"" + it + "\"" } ?: "null"
        val body = """{"code":0,"data":{"folderId":"$folderId","parentFolderId":$parentJson,"name":"$name","createdAt":"2026-12-26T00:00:00Z","updatedAt":"2026-12-26T00:00:00Z"},"message":"ok","timestamp":"2026-12-26T00:00:00Z"}"""
        return MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
    }

    private fun folderPreviewResponse(folderId: String): String =
        """{"code":0,"data":{"folderId":"$folderId","name":"A05 回收重试目录","path":[],"folderCount":1,"noteCount":0,"previewToken":"$FOLDER_DELETE_PREVIEW_TOKEN"},"message":"ok","timestamp":"2026-12-26T00:00:00Z"}"""

    private fun folderRecycleResponse(folderId: String): String =
        """{"code":0,"data":{"folderId":"$folderId","name":"A05 回收重试目录","deletedAt":"2026-12-26T00:00:00Z","folderCount":1,"noteCount":0,"changed":false,"pending":false},"message":"ok","timestamp":"2026-12-26T00:00:00Z"}"""

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun apiFailure(statusCode: Int, message: String): MockResponse {
        val body = """{"code":1,"data":null,"message":"$message","timestamp":"2026-12-26T00:00:00Z"}"""
        return MockResponse()
            .setResponseCode(statusCode)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
    }

    private companion object {
        const val FOLDER_DELETE_PREVIEW_TOKEN = "a05-folder-delete-preview"
    }
}
