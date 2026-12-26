package com.pim.app.notes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.settings.TrackingSettingsStore
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A04-06 identity isolation at the transport boundary: a response from the previous
 * owner must never be returned after a session switch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteSearchLateResponseTest {
    private val server = MockWebServer()
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var repository: NoteSearchRepository
    private val ownerA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val ownerB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

    @Before
    fun setUp() {
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        tokens = TokenManager(
            object : SecurePreferencesFactory {
                override fun open() = context.getSharedPreferences(
                    "note-search-late-${System.nanoTime()}",
                    Context.MODE_PRIVATE,
                )
            },
            nowMillis = { 1_000L },
        )
        settings = ServerSettingsStore(context, tokens)
        settings.setBaseUrl(server.url("/api/v1/").toString())
        owner(ownerA, "access-a")
        repository = NoteSearchRepository(
            ApiClientProvider(OkHttpClient(), Json { ignoreUnknownKeys = true }, settings),
            tokens,
            settings,
            StructuredLogRepository(
                context,
                TrackingSettingsStore(context.getSharedPreferences("note-search-late-logs", Context.MODE_PRIVATE)),
            ),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun lateResponseAfterOwnerSwitchIsDiscardedInsteadOfReturnedForTheNewOwner() = runBlocking {
        val expected = checkNotNull(repository.target())
        server.enqueue(
            MockResponse()
                .setHeadersDelay(2, TimeUnit.SECONDS)
                .setBody(searchResponse()),
        )
        val request = async(SupervisorJob() + Dispatchers.IO) {
            repository.search("梯度", NoteSearchMatch.All, NoteSearchSort.Relevance, 1, expected)
        }

        assertTrue("搜索请求应已发出", server.takeRequest(5, TimeUnit.SECONDS) != null)
        owner(ownerB, "access-b")
        try {
            request.await()
            fail("账号切换后不得返回上一账号的迟到响应")
        } catch (_: NoteSearchSessionChangedException) {
        }
        assertEquals(ownerB, tokens.snapshot().ownerId)
    }

    @Test
    fun currentTargetChangesWithTheOwnerSoCachedResultsCanBeInvalidated() {
        val first = checkNotNull(repository.target())
        owner(ownerB, "access-b")
        val second = checkNotNull(repository.target())

        assertEquals(ownerA, first.binding.ownerId)
        assertEquals(ownerB, second.binding.ownerId)
        assertTrue(first != second)
    }

    private fun owner(ownerId: String, accessToken: String) {
        assertTrue(
            tokens.saveOwned(
                accessToken = accessToken,
                refreshToken = "refresh-$ownerId",
                expiresAtUtcMillis = Long.MAX_VALUE,
                serverIdentity = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin,
                ownerId = ownerId,
                ownerName = ownerId.take(4),
            ),
        )
    }

    private fun searchResponse(): String = """
        {
          "code": 0,
          "message": "ok",
          "timestamp": "2026-12-01T00:00:00Z",
          "data": {
            "query": "梯度",
            "scope": "note",
            "match": "all",
            "noteFields": "title,body,transcript,summary,overview,tags",
            "sort": "relevance",
            "page": 1,
            "pageSize": 20,
            "totalCount": 1,
            "totalPages": 1,
            "resultSetRevision": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            "generatedAt": "2026-12-01T00:00:00Z",
            "items": [${ITEM}],
            "groups": [
              {"domain": "note", "label": "笔记", "totalCount": 1, "items": [${ITEM}]}
            ]
          }
        }
    """.trimIndent()

    private companion object {
        val ITEM = """
            {
              "id": "11111111-1111-4111-8111-111111111111",
              "domain": "note",
              "moduleName": "笔记",
              "type": "note",
              "title": "梯度实验",
              "snippet": "服务器返回的正文命中片段。",
              "url": "/notes/11111111-1111-4111-8111-111111111111",
              "sourceState": "server",
              "matchedFields": ["body"],
              "fieldLocations": [{"field": "body", "label": "正文", "index": 1}]
            }
        """.trimIndent()
    }
}
