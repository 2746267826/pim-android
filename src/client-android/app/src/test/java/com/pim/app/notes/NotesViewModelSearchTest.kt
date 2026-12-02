package com.pim.app.notes

import android.content.Context
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.pim.app.TestPimApp
import com.pim.app.nativework.NativeWorkbenchSession
import com.pim.app.nativework.NativeWorkbenchTransport
import com.pim.app.recording.RecordingRepository
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.ApiService
import com.pim.core.network.AuthInterceptor
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotesViewModelSearchTest {
    private val server = MockWebServer()
    private val secondServer = MockWebServer()
    private lateinit var context: Context
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var provider: ApiClientProvider
    private lateinit var model: NotesViewModel
    private lateinit var search: NoteSearchRepository
    private lateinit var cloud: CloudNoteRepository
    private val ownerA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val ownerB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val localA = "11111111-1111-4111-8111-111111111111"
    private val cloudB = "33333333-3333-4333-8333-333333333333"
    private val searchPages = mutableMapOf<Int, String>()
    private val searchRequests = AtomicInteger()
    private val nativeNoteRequests = AtomicInteger()
    private val switchBeforeAuth = AtomicReference<(() -> Unit)?>(null)
    private var delayNativeNotes = false

    @Before
    fun setUp() {
        server.start()
        secondServer.start()
        context = ApplicationProvider.getApplicationContext()
        runCatching { WorkManagerTestInitHelper.initializeTestWorkManager(context) }
        tokens = TokenManager(object : SecurePreferencesFactory {
            override fun open() = context.getSharedPreferences(
                "view-model-search-${System.nanoTime()}",
                Context.MODE_PRIVATE,
            )
        }, nowMillis = { 1_000L })
        settings = ServerSettingsStore(context, tokens)
        settings.setBaseUrl(server.url("/api/v1/").toString())
        owner(server, ownerA, "access-a")
        val coordinator = AuthRefreshCoordinator(
            tokens,
            AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected },
            nowMillis = { 1_000L },
        )
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                switchBeforeAuth.getAndSet(null)?.invoke()
                chain.proceed(chain.request())
            }
            .addInterceptor(AuthInterceptor(tokens, coordinator, settings))
            .build()
        provider = ApiClientProvider(client, Json { ignoreUnknownKeys = true }, settings)
        server.dispatcher = dispatcher()
        secondServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(418)
        }

        val notes = NoteRepository(context)
        val recordings = RecordingRepository(context)
        val uploads = NoteUploadRepository(context, tokens, settings, provider)
        val materials = NoteMaterialRepository(context, uploads)
        val asr = NoteAsrRepository(context, provider, tokens, settings)
        val materialsStore = NoteMaterialStore.at(context.noBackupFilesDir)
        val artifacts = NoteArtifactRepository.at(
            noBackupDirectory = context.noBackupFilesDir,
            materials = materialsStore,
            targetProvider = { null },
            factory = { error("artifact transport is not used in this test") },
        )
        val processing = NoteProcessingRepository(provider, tokens, settings)
        val suggestions = NoteTaskSuggestionRepository(
            store = NoteTaskSuggestionStore.at(context.noBackupFilesDir),
            targetProvider = { null },
            factory = { error("suggestion transport is not used in this test") },
        )
        val legacy = LegacyQuickNoteMigrationRepository(
            transport = object : NativeWorkbenchTransport {
                override fun currentSession(): NativeWorkbenchSession? = null
                override fun isCurrent(session: NativeWorkbenchSession) = false
                override fun apiFor(session: NativeWorkbenchSession): ApiService =
                    error("legacy transport is not used in this test")
            },
            notes = notes,
            store = LegacyQuickNoteMigrationStore(context),
        )
        cloud = CloudNoteRepository(context, provider, tokens, settings)
        search = NoteSearchRepository(provider, tokens, settings)
        model = NotesViewModel(
            notes = notes,
            recordings = recordings,
            materials = materials,
            saved = SavedStateHandle(),
            uploads = uploads,
            asr = asr,
            artifacts = artifacts,
            processing = processing,
            taskSuggestions = suggestions,
            legacyQuickNoteMigration = legacy,
            cloudNotes = cloud,
            noteSearch = search,
        )
        awaitUntil { model.notes.state.value.loaded }
        awaitUntil { cloud.state.value.loaded }
    }

    @After
    fun tearDown() {
        search.afterResponseValidatedForTests = null
        model.notes.checkpointFailureForTests = null
        model.notes.checkpointBeforeSamplingForTests = null
        model.restoreFromSearchOverrideForTests = null
        server.shutdown()
        secondServer.shutdown()
    }

    @Test
    fun loadMoreNeverResolvesTheOldQueryAgainstTheNewIdentity() {
        searchPages[1] = page(page = 1, totalPages = 2, totalCount = 2, items = listOf(localA to "A 第一页"))
        searchPages[2] = page(page = 2, totalPages = 2, totalCount = 2, items = listOf(cloudB to "A 第二页"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.items.size == 1 && !model.noteSearchState.value.loading }
        assertEquals(ownerA, model.noteSearchState.value.target?.binding?.ownerId)
        assertEquals(1, searchRequests.get())

        switchBeforeAuth.set { owner(server, ownerB, "access-b") }
        model.loadMoreNoteSearch()
        awaitUntil { model.noteSearchState.value.target == null && model.noteSearchState.value.items.isEmpty() }

        assertNull("the switch hook must have run for the load-more request", switchBeforeAuth.get())
        assertEquals(1, searchRequests.get())
        assertNull(model.searchTarget.value)
        assertFalse(model.noteSearchState.value.loadingMore)
        assertTrue(model.noteSearchState.value.error?.message.orEmpty().contains("账号或服务器已切换"))
    }

    @Test
    fun responseValidatedOnIoButPublishedAfterSwitchIsDiscarded() {
        searchPages[1] = page(page = 1, totalPages = 1, totalCount = 1, items = listOf(localA to "A 命中"))
        val switched = AtomicBoolean(false)
        search.afterResponseValidatedForTests = {
            if (switched.compareAndSet(false, true)) {
                owner(server, ownerB, "access-b")
            }
        }

        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { switched.get() && model.noteSearchState.value.items.isEmpty() && !model.noteSearchState.value.loading }

        assertNull(model.noteSearchState.value.target)
        assertTrue(model.noteSearchState.value.items.isEmpty())
        assertTrue(model.noteSearchState.value.error?.message.orEmpty().contains("账号或服务器已切换"))
    }

    @Test
    fun resumeRevalidationClearsOldTitlesExcerptsOpenTargetAndPageCursor() {
        searchPages[1] = page(page = 1, totalPages = 2, totalCount = 2, items = listOf(localA to "A 旧标题"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.items.size == 1 && !model.noteSearchState.value.loading }
        model.openSearchTarget(NativeNoteSearchTarget(localA, "唯一词", "body", 1))
        assertNotNull(model.searchTarget.value)

        owner(server, ownerB, "access-b")
        model.revalidateNoteSearchSession()

        val state = model.noteSearchState.value
        assertTrue(state.items.isEmpty())
        assertEquals(0, state.page)
        assertEquals(0, state.totalPages)
        assertEquals(0, state.totalCount)
        assertNull(state.target)
        assertNull(model.searchTarget.value)
        assertTrue(state.error?.message.orEmpty().contains("账号或服务器已切换"))
    }

    @Test
    fun retryUsesTheCapturedIdentityInsteadOfTheNewAccount() {
        searchPages[1] = """
            {"code":50301,"message":"索引暂不可用","timestamp":"2026-12-03T00:00:00Z"}
        """.trimIndent()
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.retryPage == 1 && model.noteSearchState.value.error != null }
        assertEquals(1, searchRequests.get())
        assertEquals(ownerA, model.noteSearchState.value.target?.binding?.ownerId)

        switchBeforeAuth.set { owner(server, ownerB, "access-b") }
        model.retryNoteSearch()
        awaitUntil { model.noteSearchState.value.target == null }

        assertNull("the retry must attempt the captured A request exactly once", switchBeforeAuth.get())
        assertEquals("the A retry must not be sent after switching to B", 1, searchRequests.get())
        assertTrue(model.noteSearchState.value.items.isEmpty())
        assertTrue(model.noteSearchState.value.error?.message.orEmpty().contains("账号或服务器已切换"))
    }

    @Test
    fun cloudHitWaitsForRestoreLockAndThenRejectsTheOldIdentityWithoutPersistingOrNavigating() {
        searchPages[1] = page(page = 1, totalPages = 1, totalCount = 1, items = listOf(cloudB to "云端 B"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.items.size == 1 && !model.noteSearchState.value.loading }
        val hit = model.noteSearchState.value.items.single()

        val requestsBeforeLock = nativeNoteRequests.get()
        delayNativeNotes = true
        val refresh = CoroutineScope(Dispatchers.IO).async { cloud.refresh() }
        awaitUntil { nativeNoteRequests.get() > requestsBeforeLock }
        val opened = AtomicBoolean(false)
        model.openNoteSearchResult(hit) { opened.set(true) }
        awaitUntil { model.busy.value }

        settings.setBaseUrl(secondServer.url("/api/v1/").toString())
        owner(secondServer, ownerB, "access-b-second")
        runBlocking { refresh.await() }
        awaitUntil { !model.busy.value }

        assertFalse(opened.get())
        assertNull(model.searchTarget.value)
        assertNull(model.noteSearchState.value.target)
        assertEquals(0, secondServer.requestCount)
        assertFalse(File(context.noBackupFilesDir, "notes/$cloudB").exists())
    }

    @Test
    fun formalSearchRestoreKeepsDirtyDraftAndRetriesTheExactRevision() {
        val a = model.notes.create()
        val r1Blocks = listOf(markdownBlock("A r1"), inkBlock(240f))
        model.notes.update(a) { it.withBlocks(r1Blocks).nextRevision() }
        awaitSaved(a)
        val inkId = model.notes.state.value.documents.getValue(a).blocks[1].string("id")
        val historyBefore = model.notes.state.value.editHistory[a]?.undoDepth ?: 0

        model.notes.checkpointFailureForTests = { throw IOException("forced checkpoint failure") }
        val r2Blocks = listOf(markdownBlock("A r2 待保存"), model.notes.state.value.documents.getValue(a).blocks[1])
        model.notes.update(a) { it.withBlocks(r2Blocks).nextRevision() }
        val r2 = model.notes.state.value.documents.getValue(a)
        assertEquals(inkId, r2.blocks[1].string("id"))
        awaitUntil { a in model.notes.state.value.errors }
        assertEquals(r2.revision, model.notes.state.value.documents.getValue(a).revision)
        assertEquals(r2.revision - 1, model.notes.state.value.savedRevisions[a])

        val b = NoteDocument.create().withTitle("云端 B")
        model.restoreFromSearchOverrideForTests = { id, expected ->
            assertEquals(b.id, id)
            assertEquals(ownerA, expected.binding.ownerId)
            NoteFileStore(File(context.noBackupFilesDir, "notes")).installCloudDocument(b, emptyMap())
            b
        }
        searchPages[1] = page(page = 1, totalPages = 1, totalCount = 1, items = listOf(b.id to "云端 B"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.items.singleOrNull()?.noteId == b.id && !model.noteSearchState.value.loading }
        val hit = model.noteSearchState.value.items.single()
        val opened = AtomicReference<String?>(null)
        model.openNoteSearchResult(hit) { opened.set(it.noteId) }
        awaitUntil { opened.get() == b.id && !model.busy.value }

        assertEquals("search restore must not replace the unsaved A revision", r2.revision,
            model.notes.state.value.documents.getValue(a).revision)
        assertEquals("search restore must keep A's last saved revision", r2.revision - 1,
            model.notes.state.value.savedRevisions[a])
        assertEquals("search restore must keep A's blocks and material identity", r2.blocks,
            model.notes.state.value.documents.getValue(a).blocks)
        assertTrue("search restore must keep A's save problem", a in model.notes.state.value.errors)
        assertTrue("search restore must keep A's edit history",
            (model.notes.state.value.editHistory[a]?.undoDepth ?: 0) >= historyBefore)
        assertNotNull(model.notes.state.value.documents[b.id])

        model.notes.checkpointFailureForTests = null
        model.notes.retry(a)
        awaitSaved(a)
        assertEquals(r2.revision, model.notes.state.value.savedRevisions[a])
        assertFalse(a in model.notes.state.value.errors)

        runBlocking { model.notes.reload() }
        assertEquals("reload after retry must read the same r2", r2.revision,
            model.notes.state.value.documents.getValue(a).revision)
        assertEquals(r2.blocks, model.notes.state.value.documents.getValue(a).blocks)
        model.open(a)
        awaitUntil { model.selectedId.value == a }
        assertEquals(r2.revision, model.notes.state.value.documents.getValue(a).revision)
    }

    @Test
    fun reloadPreservesADraftBeforeTheSaveQueueSamplesIt() {
        val a = model.notes.create()
        model.notes.update(a) { it.withBlocks(listOf(markdownBlock("A r1"))).nextRevision() }
        awaitSaved(a)
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        model.notes.checkpointBeforeSamplingForTests = {
            entered.countDown()
            check(gate.await(20, TimeUnit.SECONDS)) { "checkpoint gate timed out" }
        }
        model.notes.update(a) { it.withBlocks(listOf(markdownBlock("A r2 尚未取样"))).nextRevision() }
        val r2 = model.notes.state.value.documents.getValue(a)
        assertTrue(entered.await(20, TimeUnit.SECONDS))

        val b = NoteDocument.create().withTitle("云端 B")
        model.restoreFromSearchOverrideForTests = { _, _ ->
            NoteFileStore(File(context.noBackupFilesDir, "notes")).installCloudDocument(b, emptyMap())
            b
        }
        searchPages[1] = page(page = 1, totalPages = 1, totalCount = 1, items = listOf(b.id to "云端 B"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.items.singleOrNull()?.noteId == b.id && !model.noteSearchState.value.loading }
        val opened = AtomicReference<String?>(null)
        model.openNoteSearchResult(model.noteSearchState.value.items.single()) { opened.set(it.noteId) }
        awaitUntil { opened.get() == b.id && !model.busy.value }
        assertEquals("reload during the unsampled save window must keep r2", r2.revision,
            model.notes.state.value.documents.getValue(a).revision)
        assertEquals(r2.blocks, model.notes.state.value.documents.getValue(a).blocks)

        gate.countDown()
        model.notes.checkpointBeforeSamplingForTests = null
        awaitSaved(a)
        assertEquals("the queued checkpoint must sample the latest r2", r2.revision,
            model.notes.state.value.savedRevisions[a])
    }

    private fun dispatcher() = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path.startsWith("/api/v1/search?") -> {
                    searchRequests.incrementAndGet()
                    val page = request.requestUrl?.queryParameter("page")?.toIntOrNull() ?: 1
                    MockResponse().setBody(searchPages[page] ?: errorPage(page))
                }
                path.startsWith("/api/v1/native-notes") -> {
                    nativeNoteRequests.incrementAndGet()
                    if (delayNativeNotes) MockResponse()
                        .setHeadersDelay(2, TimeUnit.SECONDS)
                        .setResponseCode(404)
                    else MockResponse().setResponseCode(404)
                }
                path.endsWith("/current") -> MockResponse().setResponseCode(404)
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun page(
        page: Int,
        totalPages: Int,
        totalCount: Int,
        items: List<Pair<String, String>>,
    ): String {
        val body = items.joinToString(",") { (id, title) ->
            """
            {"id":"$id","moduleName":"notes","type":"note","title":"$title",
             "snippet":"唯一词摘要","url":"/native-notes?note=$id","domain":"note",
             "fieldLocations":[{"field":"body","label":"正文","index":1}],
             "matchedFields":["正文"],"sourceState":"server",
             "updatedAt":"2026-12-03T00:00:00Z","createdAt":"2026-12-03T00:00:00Z"}
            """.trimIndent()
        }
        return """
            {"code":0,"message":"ok","timestamp":"2026-12-03T00:00:00Z","data":{
              "items":[$body],"page":$page,"pageSize":20,"totalCount":$totalCount,"totalPages":$totalPages,
              "query":"唯一词","scope":"note","match":"all","sort":"relevance",
              "groups":[{"domain":"note","label":"笔记","totalCount":$totalCount,"items":[$body]}],
              "generatedAt":"2026-12-03T00:00:00Z"}}
        """.trimIndent()
    }

    private fun errorPage(requestedPage: Int) = page(
        page = requestedPage,
        totalPages = 0,
        totalCount = 0,
        items = emptyList(),
    )

    private fun owner(server: MockWebServer, id: String, access: String) {
        assertTrue(tokens.saveOwned(
            access,
            "refresh-$access",
            Long.MAX_VALUE,
            PimServerEndpoints.from(server.url("/api/v1/").toString()).trustedOrigin,
            id,
            id.take(4),
        ))
    }

    private fun awaitSaved(id: String) = awaitUntil(20_000) {
        val state = model.notes.state.value
        state.savedRevisions[id] == state.documents[id]?.revision && id !in state.errors
    }

    private fun awaitUntil(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("condition was not met within $timeoutMs ms", condition())
    }
}
