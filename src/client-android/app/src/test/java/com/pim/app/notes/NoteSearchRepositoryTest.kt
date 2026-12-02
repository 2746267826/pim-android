package com.pim.app.notes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.AuthInterceptor
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.network.BoundUploadSession
import com.pim.core.network.UploadSessionChangedException
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteSearchRepositoryTest {
    private val server = MockWebServer()
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var repository: NoteSearchRepository
    private val noteId = "11111111-1111-4111-8111-111111111111"
    private val ownerA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val ownerB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

    @Before
    fun setUp() {
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        tokens = TokenManager(object : SecurePreferencesFactory {
            override fun open() = context.getSharedPreferences(
                "note-search-${System.nanoTime()}",
                Context.MODE_PRIVATE,
            )
        }, nowMillis = { 1_000L })
        settings = ServerSettingsStore(context, tokens)
        settings.setBaseUrl(server.url("/api/v1/").toString())
        owner(ownerA, "access-a")
        repository = NoteSearchRepository(provider(), tokens, settings)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun searchUsesTheFormalContractAndMapsServerOwnedFieldLocations() = runBlocking {
        server.enqueue(MockResponse().setBody(success(ITEM)))

        val page = repository.search(repository.target()!!, " 梯度 ", NoteSearchMatch.All, NoteSearchSort.RecentEdited, 2)

        val request = server.takeRequest()
        assertEquals(
            "/api/v1/search?q=%E6%A2%AF%E5%BA%A6&scope=note&match=all&sort=recent_edited&page=2&pageSize=20",
            request.path,
        )
        assertEquals("GET", request.method)
        assertEquals("Bearer access-a", request.getHeader("Authorization"))
        assertEquals(noteId, page.items.single().noteId)
        assertEquals("梯度与学习率", page.items.single().title)
        assertEquals("梯度下降的课堂记录", page.items.single().snippet)
        assertEquals("body", page.items.single().field)
        assertEquals(2, page.items.single().index)
        assertEquals("正文", page.items.single().fields.single().label)
        assertEquals(45, page.totalCount)
        assertEquals(3, page.totalPages)
        assertEquals(
            BoundUploadSession(
                PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin,
                ownerA,
            ),
            page.target.binding,
        )
    }

    @Test
    fun emptyResultIsSuccessfulAndDoesNotFabricateAHit() = runBlocking {
        server.enqueue(MockResponse().setBody("""
            {"code":0,"message":"ok","timestamp":"2026-11-29T00:00:00Z","data":{
              "items":[],"page":1,"pageSize":20,"totalCount":0,"totalPages":0,
              "query":"不存在","scope":"note","match":"all","sort":"relevance",
              "groups":[{"domain":"note","label":"笔记","totalCount":0,"items":[]}],
              "generatedAt":"2026-11-29T00:00:00Z"}}
        """.trimIndent()))

        val page = repository.search(repository.target()!!, "不存在", NoteSearchMatch.All, NoteSearchSort.Relevance, 1)

        assertTrue(page.items.isEmpty())
        assertEquals(0, page.totalCount)
        assertEquals(0, page.totalPages)
    }

    @Test
    fun malformedPaginationIsRejectedInsteadOfBeingMergedIntoTheCurrentList() = runBlocking {
        server.enqueue(MockResponse().setBody(success(ITEM).replace(
            "\"page\":2",
            "\"page\":1",
        )))

        try {
            repository.search(repository.target()!!, "梯度", NoteSearchMatch.All, NoteSearchSort.RecentEdited, 2)
            fail("mismatched page echo must be rejected")
        } catch (error: NoteSearchRequestException) {
            assertEquals("搜索响应与请求条件不一致", error.failure.message)
        }
    }

    @Test
    fun invalidHitIdentityIsRejectedInsteadOfBeingSilentlyDropped() = runBlocking {
        server.enqueue(MockResponse().setBody(success(ITEM.replace(
            "11111111-1111-4111-8111-111111111111",
            "not-a-note-id",
        ))))

        try {
            repository.search(repository.target()!!, "梯度", NoteSearchMatch.All, NoteSearchSort.RecentEdited, 2)
            fail("invalid note identity must be rejected")
        } catch (error: NoteSearchRequestException) {
            assertEquals("搜索响应包含无效笔记身份", error.failure.message)
        }
    }

    @Test
    fun domainFailureKeepsServerCodeAndCorrelationId() = runBlocking {
        server.enqueue(MockResponse().setBody("""
            {"code":0,"message":"ok","timestamp":"2026-11-29T00:00:00Z","data":{
              "items":[],"page":1,"pageSize":20,"totalCount":0,"totalPages":0,
              "query":"梯度","scope":"note","match":"all","sort":"relevance",
              "groups":[{"domain":"note","label":"笔记","totalCount":0,"items":[],
                "failure":{"code":"50001","message":"笔记索引暂时不可用",
                  "correlationId":"corr-search-domain","retryable":true}}],
              "generatedAt":"2026-11-29T00:00:00Z"}}
        """.trimIndent()))

        try {
            repository.search(repository.target()!!, "梯度", NoteSearchMatch.All, NoteSearchSort.Relevance, 1)
            fail("domain failure must be surfaced")
        } catch (error: NoteSearchRequestException) {
            assertEquals("50001", error.failure.code)
            assertEquals("笔记索引暂时不可用", error.failure.message)
            assertEquals("corr-search-domain", error.failure.correlationId)
            assertTrue(error.failure.retryable)
        }
    }

    @Test
    fun httpServiceFailureKeepsTheReceivableCorrelationId() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503)
            .addHeader("X-Correlation-Id", "corr-search-503"))

        try {
            repository.search(repository.target()!!, "梯度", NoteSearchMatch.All, NoteSearchSort.Relevance, 1)
            fail("503 must be surfaced")
        } catch (error: NoteSearchRequestException) {
            assertEquals("服务暂不可用（503）", error.failure.message)
            assertEquals("corr-search-503", error.failure.correlationId)
            assertTrue(error.failure.retryable)
        }
    }

    @Test
    fun accountSwitchBeforeHeaderAttachmentStopsTheOldQueryWithoutSending() = runBlocking {
        var switched = false
        val isolated = NoteSearchRepository(provider(beforeAuth = {
            if (!switched) {
                switched = true
                owner(ownerB, "access-b")
            }
        }), tokens, settings)

        try {
            isolated.search(isolated.target()!!, "梯度", NoteSearchMatch.All, NoteSearchSort.Relevance, 1)
            fail("session switch must stop the query")
        } catch (_: NoteSearchSessionChangedException) {
        } catch (_: UploadSessionChangedException) {
            fail("bound transport change must be mapped without exposing the upload path")
        }

        assertEquals(0, server.requestCount)
        assertEquals(ownerB, tokens.snapshot().ownerId)
    }

    @Test
    fun lateResponseAfterAccountSwitchIsDiscardedInsteadOfInstalledForTheNewOwner() {
        runBlocking {
            supervisorScope {
                server.enqueue(MockResponse()
                    .setHeadersDelay(2, TimeUnit.SECONDS)
                    .setBody(success(ITEM)))
                val captured = repository.target()!!
                val request = async(Dispatchers.IO) {
                    repository.search(captured, "梯度", NoteSearchMatch.All, NoteSearchSort.Relevance, 1)
                }

                assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)
                owner(ownerB, "access-b")
                try {
                    request.await()
                    fail("late response from the previous owner must be discarded")
                } catch (_: NoteSearchSessionChangedException) {
                }
            }
        }
    }

    @Test
    fun currentTargetChangesWithTheOwnerSoCachedResultsCanBeInvalidated() {
        val first = repository.currentTarget()
        owner(ownerB, "access-b")
        val second = repository.currentTarget()

        assertEquals(ownerA, first?.ownerId)
        assertEquals(ownerB, second?.ownerId)
        assertTrue(first != second)
    }

    @Test
    fun transcriptZeroIndexIsValidWhileABodyHitOnTheSamePageStillMaps() = runBlocking {
        server.enqueue(MockResponse().setBody(successItems(ITEM, TRANSCRIPT_ITEM)))

        val page = repository.search(
            repository.target()!!,
            "梯度",
            NoteSearchMatch.All,
            NoteSearchSort.RecentEdited,
            2,
        )

        assertEquals(2, page.items.size)
        val body = page.items.single { it.noteId == noteId }
        assertEquals("body", body.field)
        assertEquals(2, body.index)
        val transcript = page.items.single { it.noteId == transcriptNoteId }
        assertEquals("transcript", transcript.field)
        assertEquals(0, transcript.index)
        assertEquals("转写", transcript.fields.single().label)
        assertEquals(0, transcript.fields.single().index)
    }

    @Test
    fun bodyZeroIndexStillFailsTheWholePage() = runBlocking {
        server.enqueue(MockResponse().setBody(success(ITEM.replace(
            "{\"field\":\"body\",\"label\":\"正文\",\"index\":2}",
            "{\"field\":\"body\",\"label\":\"正文\",\"index\":0}",
        ))))

        try {
            repository.search(
                repository.target()!!,
                "梯度",
                NoteSearchMatch.All,
                NoteSearchSort.RecentEdited,
                2,
            )
            fail("body index 0 must keep the page-level failure")
        } catch (error: NoteSearchRequestException) {
            assertEquals("搜索响应包含无效命中位置", error.failure.message)
        }
    }

    @Test
    fun summaryAndOverviewZeroIndexesKeepTheirOneBasedBoundary() = runBlocking {
        for (field in listOf("summary", "overview")) {
            server.enqueue(MockResponse().setBody(success(ITEM.replace(
                "{\"field\":\"body\",\"label\":\"正文\",\"index\":2}",
                "{\"field\":\"$field\",\"label\":\"摘要\",\"index\":0}",
            ))))
            try {
                repository.search(
                    repository.target()!!,
                    "梯度",
                    NoteSearchMatch.All,
                    NoteSearchSort.RecentEdited,
                    2,
                )
                fail("$field index 0 must keep the page-level failure")
            } catch (error: NoteSearchRequestException) {
                assertEquals("搜索响应包含无效命中位置", error.failure.message)
            }
        }
    }

    @Test
    fun capturedTargetIsNotSentToAnotherServerRoot() = runBlocking {
        val captured = repository.target()!!
        val second = MockWebServer().apply { start() }
        try {
            settings.setBaseUrl(second.url("/api/v1/").toString())
            owner(ownerB, "access-b")

            try {
                repository.search(captured, "梯度", NoteSearchMatch.All, NoteSearchSort.Relevance, 1)
                fail("a target captured on server A must never be sent to server B")
            } catch (_: NoteSearchSessionChangedException) {
            }
            assertEquals(0, second.requestCount)
        } finally {
            second.shutdown()
        }
    }

    private fun provider(beforeAuth: (() -> Unit)? = null): ApiClientProvider {
        val coordinator = AuthRefreshCoordinator(
            tokens,
            AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected },
            nowMillis = { 1_000L },
        )
        val client = OkHttpClient.Builder().apply {
            if (beforeAuth != null) addInterceptor { chain -> beforeAuth(); chain.proceed(chain.request()) }
        }.addInterceptor(AuthInterceptor(tokens, coordinator, settings)).build()
        return ApiClientProvider(client, Json { ignoreUnknownKeys = true }, settings)
    }

    private fun owner(id: String, access: String) {
        assertTrue(tokens.saveOwned(
            access,
            "refresh-$access",
            Long.MAX_VALUE,
            PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin,
            id,
            id.take(4),
        ))
    }

    private fun success(item: String) = """
        {"code":0,"message":"ok","timestamp":"2026-11-29T00:00:00Z","data":{
          "items":[$item],"page":2,"pageSize":20,"totalCount":45,"totalPages":3,
          "query":"梯度","scope":"note","match":"all","sort":"recent_edited",
          "groups":[{"domain":"note","label":"笔记","totalCount":45,"items":[$item]}],
          "generatedAt":"2026-11-29T00:00:00Z"}}
    """.trimIndent()

    private fun successItems(vararg items: String): String {
        val joined = items.joinToString(",")
        return """
            {"code":0,"message":"ok","timestamp":"2026-11-29T00:00:00Z","data":{
              "items":[$joined],"page":2,"pageSize":20,"totalCount":45,"totalPages":3,
              "query":"梯度","scope":"note","match":"all","sort":"recent_edited",
              "groups":[{"domain":"note","label":"笔记","totalCount":45,"items":[$joined]}],
              "generatedAt":"2026-11-29T00:00:00Z"}}
        """.trimIndent()
    }

    companion object {
        private const val transcriptNoteId = "22222222-2222-4222-8222-222222222222"
        private const val ITEM = """
            {"id":"11111111-1111-4111-8111-111111111111","moduleName":"notes","type":"note",
             "title":"梯度与学习率","snippet":"梯度下降的课堂记录",
             "url":"/native-notes?note=11111111-1111-4111-8111-111111111111",
             "domain":"note","fieldLocations":[{"field":"body","label":"正文","index":2}],
             "matchedFields":["正文"],"sourceState":"server",
             "updatedAt":"2026-11-29T00:00:00Z","createdAt":"2026-11-28T00:00:00Z",
             "score":58.0,"sortKey":"note|11111111-1111-4111-8111-111111111111"}
        """
        private const val TRANSCRIPT_ITEM = """
            {"id":"22222222-2222-4222-8222-222222222222","moduleName":"notes","type":"note",
             "title":"课堂转写","snippet":"梯度出现在成功转写里",
             "url":"/native-notes?note=22222222-2222-4222-8222-222222222222",
             "domain":"note","fieldLocations":[{"field":"transcript","label":"转写","index":0}],
             "matchedFields":["转写"],"sourceState":"server",
             "updatedAt":"2026-11-29T00:00:00Z","createdAt":"2026-11-28T00:00:00Z",
             "score":41.0,"sortKey":"note|22222222-2222-4222-8222-222222222222"}
        """
    }
}
