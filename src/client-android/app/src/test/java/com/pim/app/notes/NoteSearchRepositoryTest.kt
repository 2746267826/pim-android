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

/**
 * QA counterexamples that the #118 canonical search pipeline still needs to prove.
 * The transport/identity tests that #118 already owns live in
 * [NoteSearchLateResponseTest]; this file keeps the legal zero-index boundary and
 * the captured-target cross-server guard on the same formal repository.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteSearchRepositoryTest {
    private val server = MockWebServer()
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var repository: NoteSearchRepository
    private val bodyNoteId = "11111111-1111-4111-8111-111111111111"
    private val transcriptNoteId = "22222222-2222-4222-8222-222222222222"
    private val ownerA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val ownerB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

    @Before
    fun setUp() {
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        tokens = TokenManager(object : SecurePreferencesFactory {
            override fun open() = context.getSharedPreferences(
                "note-search-repository-${System.nanoTime()}",
                Context.MODE_PRIVATE,
            )
        }, nowMillis = { 1_000L })
        settings = ServerSettingsStore(context, tokens)
        settings.setBaseUrl(server.url("/api/v1/").toString())
        owner(ownerA, "access-a")
        repository = NoteSearchRepository(
            ApiClientProvider(OkHttpClient(), Json { ignoreUnknownKeys = true }, settings),
            tokens,
            settings,
            StructuredLogRepository(
                context,
                TrackingSettingsStore(
                    context.getSharedPreferences("note-search-repository-logs", Context.MODE_PRIVATE),
                ),
            ),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun transcriptZeroIndexIsValidWhileABodyHitOnTheSamePageStillMaps() = runBlocking {
        server.enqueue(MockResponse().setBody(success(bodyItem(), transcriptItem())))

        val page = repository.search(
            "梯度",
            NoteSearchMatch.All,
            NoteSearchSort.RecentEdited,
            2,
            checkNotNull(repository.target()),
        )

        assertEquals(2, page.items.size)
        val body = page.items.single { it.noteId == bodyNoteId }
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
        server.enqueue(MockResponse().setBody(success(
            bodyItem().replace(
                "{\"field\":\"body\",\"label\":\"正文\",\"index\":2}",
                "{\"field\":\"body\",\"label\":\"正文\",\"index\":0}",
            ),
        )))

        try {
            repository.search(
                "梯度",
                NoteSearchMatch.All,
                NoteSearchSort.RecentEdited,
                2,
                checkNotNull(repository.target()),
            )
            fail("body index 0 must keep the page-level failure")
        } catch (error: NoteSearchRequestException) {
            assertEquals("搜索响应包含无效命中位置", error.failure.message)
        }
    }

    @Test
    fun summaryAndOverviewZeroIndexesKeepTheirOneBasedBoundary() = runBlocking {
        for (field in listOf("summary", "overview")) {
            server.enqueue(MockResponse().setBody(success(
                bodyItem().replace(
                    "{\"field\":\"body\",\"label\":\"正文\",\"index\":2}",
                    "{\"field\":\"$field\",\"label\":\"摘要\",\"index\":0}",
                ),
            )))
            try {
                repository.search(
                    "梯度",
                    NoteSearchMatch.All,
                    NoteSearchSort.RecentEdited,
                    2,
                    checkNotNull(repository.target()),
                )
                fail("$field index 0 must keep the page-level failure")
            } catch (error: NoteSearchRequestException) {
                assertEquals("搜索响应包含无效命中位置", error.failure.message)
            }
        }
    }

    @Test
    fun capturedTargetIsNotSentToAnotherServerRoot() = runBlocking {
        val captured = checkNotNull(repository.target())
        val second = MockWebServer().apply { start() }
        try {
            settings.setBaseUrl(second.url("/api/v1/").toString())
            owner(ownerB, "access-b")

            try {
                repository.search("梯度", NoteSearchMatch.All, NoteSearchSort.Relevance, 1, captured)
                fail("a target captured on server A must never be sent to server B")
            } catch (_: NoteSearchSessionChangedException) {
            }
            assertEquals(0, second.requestCount)
        } finally {
            second.shutdown()
        }
    }

    @Test
    fun lateResponseAfterAccountSwitchIsDiscarded() {
        runBlocking {
            supervisorScope {
                server.enqueue(
                    MockResponse()
                        .setHeadersDelay(2, TimeUnit.SECONDS)
                        .setBody(success(bodyItem())),
                )
                val captured = checkNotNull(repository.target())
                val request = async(Dispatchers.IO) {
                    repository.search("梯度", NoteSearchMatch.All, NoteSearchSort.Relevance, 2, captured)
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

    private fun bodyItem() = """
        {"id":"$bodyNoteId","moduleName":"notes","type":"note","title":"梯度与学习率",
         "snippet":"梯度下降的课堂记录","url":"/native-notes?note=$bodyNoteId","domain":"note",
         "fieldLocations":[{"field":"body","label":"正文","index":2}],
         "matchedFields":["正文"],"sourceState":"server",
         "updatedAt":"2026-12-03T00:00:00Z","createdAt":"2026-12-03T00:00:00Z"}
    """.trimIndent()

    private fun transcriptItem() = """
        {"id":"$transcriptNoteId","moduleName":"notes","type":"note","title":"转写命中的课堂记录",
         "snippet":"转写片段","url":"/native-notes?note=$transcriptNoteId","domain":"note",
         "fieldLocations":[{"field":"transcript","label":"转写","index":0}],
         "matchedFields":["转写"],"sourceState":"server",
         "updatedAt":"2026-12-03T00:00:00Z","createdAt":"2026-12-03T00:00:00Z"}
    """.trimIndent()

    private fun success(vararg items: String): String {
        val joined = items.joinToString(",")
        return """
            {"code":0,"message":"ok","timestamp":"2026-12-03T00:00:00Z","data":{
              "items":[$joined],"page":2,"pageSize":20,"totalCount":45,"totalPages":3,
              "query":"梯度","scope":"note","match":"all","sort":"recent_edited",
              "groups":[{"domain":"note","label":"笔记","totalCount":45,"items":[$joined]}],
              "generatedAt":"2026-12-03T00:00:00Z"}}
        """.trimIndent()
    }
}
