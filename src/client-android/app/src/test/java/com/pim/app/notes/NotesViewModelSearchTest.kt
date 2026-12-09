package com.pim.app.notes

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.pim.app.TestPimApp
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.nativework.NativeWorkbenchSession
import com.pim.app.nativework.NativeWorkbenchTransport
import com.pim.app.recording.RecordingRepository
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.status.NetworkStatusProvider
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.contract.NativeNotePageDto
import com.pim.core.contract.NativeNotePageDtoApiResponse
import com.pim.core.contract.NativeNoteProcessingSummaryDto
import com.pim.core.contract.NativeNoteRecordingSummaryDto
import com.pim.core.contract.NativeNoteSummaryDto
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.contract.NoteMaterialVersionDtoApiResponse
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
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
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

/**
 * QA counterexamples on the canonical #118 search state machine:
 *
 * - the identity captured for a page must survive the repository/HTTP boundary;
 * - a response validated on IO must be discarded if the main thread publishes
 *   after an owner/server switch;
 * - opening a cloud hit may not fall through to the new identity while it waits
 *   for the restore lock;
 * - a whole-library reload after restoring another note must keep a failed or
 *   not-yet-sampled local revision.
 */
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
    private val switchBeforeAuth = AtomicReference<(() -> Unit)?>(null)
    private val holdNextList = AtomicBoolean(false)
    private val listEntered = CountDownLatch(1)
    private val releaseList = CountDownLatch(1)
    private var searchStatusCode = 200
    private val completedSearch = CountDownLatch(1)
    private var cloudPage: String? = null
    private var cloudVersion: String? = null
    private var cloudFiles: Map<Int, ByteArray> = emptyMap()

    @Before
    fun setUp() {
        server.start()
        secondServer.start()
        context = ApplicationProvider.getApplicationContext()
        runCatching { WorkManagerTestInitHelper.initializeTestWorkManager(context) }
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowConnectivity = shadowOf(connectivity)
        val network = ShadowNetwork.newInstance(1)
        val info = ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI,
            0,
            true,
            true,
        )
        shadowConnectivity.addNetwork(network, info)
        shadowConnectivity.setActiveNetworkInfo(info)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowConnectivity.setNetworkCapabilities(network, capabilities)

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
            .eventListener(object : okhttp3.EventListener() {
                override fun callEnd(call: okhttp3.Call) {
                    if (call.request().url.encodedPath == "/api/v1/search") completedSearch.countDown()
                }
            })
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
        val bindings = NoteSearchBindingStore(context)
        cloud = CloudNoteRepository(context, provider, tokens, settings, bindings)
        search = NoteSearchRepository(
            provider,
            tokens,
            settings,
            StructuredLogRepository(
                context,
                TrackingSettingsStore(context.getSharedPreferences("view-model-search-logs", Context.MODE_PRIVATE)),
            ),
        )
        model = NotesViewModel(
            notes = notes,
            recordings = recordings,
            materials = materials,
            materialSaves = NoteMaterialSaveCoordinator(notes, recordings) { noteId ->
                materials.frozenRecordingIds(noteId)
            },
            saved = SavedStateHandle(),
            uploads = uploads,
            asr = asr,
            artifacts = artifacts,
            processing = processing,
            taskSuggestions = suggestions,
            legacyQuickNoteMigration = legacy,
            cloudNotes = cloud,
            noteSearch = search,
            networkStatus = NetworkStatusProvider(context),
            searchBindings = bindings,
            localSearch = NoteLocalSearchRepository(context, bindings),
        )
        awaitUntil { model.notes.state.value.loaded }
        awaitUntil { cloud.state.value.loaded }
        model.openNoteSearch()
    }

    @After
    fun tearDown() {
        model.notes.checkpointGateForTest = null
        releaseList.countDown()
        server.shutdown()
        secondServer.shutdown()
    }

    @Test
    fun loadMoreNeverResolvesTheOldQueryAgainstTheNewIdentity() {
        searchPages[1] = page(page = 1, totalPages = 2, totalCount = 21, items = listOf(localA to "A 第一页"))
        searchPages[2] = page(page = 2, totalPages = 2, totalCount = 21, items = listOf(cloudB to "A 第二页"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.items.size == 1 && !model.noteSearchState.value.loading }
        assertEquals(1, searchRequests.get())

        switchBeforeAuth.set { owner(server, ownerB, "access-b") }
        model.loadMoreNoteSearch()
        awaitUntil {
            model.noteSearchState.value.items.isEmpty() &&
                !model.noteSearchState.value.loading &&
                !model.noteSearchState.value.loadingMore
        }

        assertNull("the switch hook must have run for the load-more request", switchBeforeAuth.get())
        assertEquals("the old page must never be sent after switching owners", 1, searchRequests.get())
        assertNull(model.searchTarget.value)
        assertTrue(model.noteSearchState.value.query.isEmpty())
        assertEquals(0, model.noteSearchState.value.page)
        assertEquals(0, model.noteSearchState.value.totalPages)
    }

    @Test
    fun switchingOwnerBeforeTheMainLooperPublishesTheResponseClearsTheResult() {
        searchPages[1] = page(1, 1, 1, listOf(localA to "甲的私人命中"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        assertTrue("the first account must finish its HTTP call", completedSearch.await(10, TimeUnit.SECONDS))
        owner(server, ownerB, "access-b")
        awaitUntil { !model.noteSearchState.value.loading && model.noteSearchState.value.query.isEmpty() }
        assertTrue(model.noteSearchState.value.items.isEmpty())
        assertNull(model.searchTarget.value)
    }

    @Test
    fun identitySwitchClearsOldTitlesExcerptsOpenTargetAndPageCursor() {
        searchPages[1] = page(page = 1, totalPages = 1, totalCount = 1, items = listOf(localA to "A 旧标题"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.items.size == 1 && !model.noteSearchState.value.loading }
        model.openSearchTarget(NativeNoteSearchTarget(localA, "唯一词", "body", 1))
        assertNotNull(model.searchTarget.value)

        owner(server, ownerB, "access-b")
        awaitUntil { model.noteSearchState.value.items.isEmpty() && model.searchTarget.value == null }

        val state = model.noteSearchState.value
        assertTrue(state.query.isEmpty())
        assertEquals(0, state.page)
        assertEquals(0, state.totalPages)
        assertEquals(0, state.totalCount)
        assertNull(state.returnFocus)
    }

    @Test
    fun retryUsesTheCapturedIdentityInsteadOfTheNewAccount() {
        searchStatusCode = 503
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.retryPage == 1 && model.noteSearchState.value.error != null }
        assertEquals(1, searchRequests.get())

        switchBeforeAuth.set { owner(server, ownerB, "access-b") }
        model.retryNoteSearch()
        awaitUntil { model.noteSearchState.value.items.isEmpty() && !model.noteSearchState.value.loading }

        assertNull("the retry must attempt the captured A request exactly once", switchBeforeAuth.get())
        assertEquals("the A retry must not be sent after switching to B", 1, searchRequests.get())
        assertNull(model.searchTarget.value)
    }

    @Test
    fun cloudHitWaitsForRestoreLockAndThenRejectsTheOldIdentityWithoutPersistingOrNavigating() {
        searchPages[1] = page(page = 1, totalPages = 1, totalCount = 1, items = listOf(cloudB to "云端 B"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.items.size == 1 && !model.noteSearchState.value.loading }
        val hit = model.noteSearchState.value.items.single()

        holdNextList.set(true)
        val refresh = CoroutineScope(Dispatchers.IO).async { cloud.refresh() }
        assertTrue("the old identity must hold the cloud repository lock", listEntered.await(10, TimeUnit.SECONDS))
        val opened = AtomicBoolean(false)
        model.openNoteSearchResult(hit) { opened.set(true) }
        awaitUntil { model.busy.value }

        settings.setBaseUrl(secondServer.url("/api/v1/").toString())
        owner(secondServer, ownerA, "access-a-second")
        releaseList.countDown()
        runBlocking { refresh.await() }
        awaitUntil { !model.busy.value && model.noteSearchState.value.items.isEmpty() }

        assertFalse(opened.get())
        assertNull(model.searchTarget.value)
        assertEquals("the new server must receive no old-hit business request", 0, secondServer.requestCount)
        assertFalse(File(context.noBackupFilesDir, "notes/$cloudB").exists())
        assertFalse(NoteSearchBindingStore(context).hasMarker(cloudB))
        assertFalse(cloud.hasReadOnlyRecordingArchive(cloudB))
    }

    @Test
    fun searchRestoreOfAnotherNoteKeepsTheFailedDraftAndRetriesTheExactRevision() {
        val a = model.notes.create()
        val r1Blocks = listOf(markdownBlock("A r1"), inkBlock(240f))
        model.notes.update(a) { it.withBlocks(r1Blocks) }
        awaitSaved(a)
        val inkId = model.notes.state.value.documents.getValue(a).blocks[1].string("id")

        model.notes.checkpointGateForTest = { throw IOException("forced checkpoint failure") }
        val r2Blocks = listOf(markdownBlock("A r2 待保存"), model.notes.state.value.documents.getValue(a).blocks[1])
        model.notes.update(a) { it.withBlocks(r2Blocks) }
        val r2 = model.notes.state.value.documents.getValue(a)
        val history = checkNotNull(model.notes.state.value.editHistory[a])
        assertTrue(history.canUndo)
        assertEquals(inkId, r2.blocks[1].string("id"))
        awaitUntil { a in model.notes.state.value.errors }
        assertEquals(r2.revision, model.notes.state.value.documents.getValue(a).revision)
        assertEquals(r2.revision - 1, model.notes.state.value.savedRevisions[a])

        val b = NoteDocument.create().withTitle("云端 B")
        installCloudFixture(b)
        openCloudHitFromSearch(b.id)

        assertEquals("search restore must not replace the unsaved A revision", r2.revision,
            model.notes.state.value.documents.getValue(a).revision)
        assertEquals("search restore must keep A's last saved revision", r2.revision - 1,
            model.notes.state.value.savedRevisions[a])
        assertEquals("search restore must keep A's blocks and material identity", r2.blocks,
            model.notes.state.value.documents.getValue(a).blocks)
        assertTrue("search restore must keep A's save problem", a in model.notes.state.value.errors)
        assertEquals("search restore must keep the exact undo and redo depths", history, model.notes.state.value.editHistory[a])
        assertNotNull(model.notes.state.value.documents[b.id])

        model.notes.checkpointGateForTest = null
        model.notes.retry(a)
        awaitSaved(a)
        assertEquals(r2.revision, model.notes.state.value.savedRevisions[a])
        assertFalse(a in model.notes.state.value.errors)

        val reread = NoteFileStore(File(context.noBackupFilesDir, "notes")).read(a)
        assertEquals("retry must persist the exact r2", r2.revision, reread.revision)
        assertEquals(r2.blocks, reread.blocks)
        model.open(a)
        awaitUntil { model.selectedId.value == a }
        assertEquals(r2.revision, model.notes.state.value.documents.getValue(a).revision)
        val reopened = NoteRepository(context)
        runBlocking { reopened.initialize() }
        assertEquals(r2.source, reopened.state.value.documents.getValue(a).source)
        assertEquals(history, reopened.state.value.editHistory[a])
        assertEquals(r2.revision, reopened.state.value.savedRevisions[a])
    }

    @Test
    fun searchRestoreOfAnotherNoteKeepsADraftBeforeTheSaveQueueSamplesIt() {
        val a = model.notes.create()
        model.notes.update(a) { it.withBlocks(listOf(markdownBlock("A r1"))) }
        awaitSaved(a)
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        model.notes.checkpointGateForTest = {
            entered.countDown()
            check(gate.await(20, TimeUnit.SECONDS)) { "checkpoint gate timed out" }
        }
        model.notes.update(a) { it.withBlocks(listOf(markdownBlock("A r2 尚未取样"))) }
        val r2 = model.notes.state.value.documents.getValue(a)
        assertTrue(entered.await(20, TimeUnit.SECONDS))

        val b = NoteDocument.create().withTitle("云端 B")
        installCloudFixture(b)
        openCloudHitFromSearch(b.id)

        assertEquals("reload during the unsampled save window must keep r2", r2.revision,
            model.notes.state.value.documents.getValue(a).revision)
        assertEquals(r2.blocks, model.notes.state.value.documents.getValue(a).blocks)
        assertNotNull(model.notes.state.value.documents[b.id])

        model.notes.checkpointGateForTest = null
        gate.countDown()
        awaitSaved(a)
        assertEquals("the queued checkpoint must sample the latest r2", r2.revision,
            model.notes.state.value.savedRevisions[a])
        assertEquals(r2.revision, NoteFileStore(File(context.noBackupFilesDir, "notes")).read(a).revision)
    }

    @Test
    fun movingTheIndexedBlockBeforeOpenCannotHighlightADifferentBlockWithTheSameWord() {
        checkMovedBlockBeforeOpen("本机插入的不同段落也有唯一词")
    }

    @Test
    fun insertingAnUnmatchedBlockBeforeTheOriginalHitDoesNotClaimTheOldOrdinal() {
        checkMovedBlockBeforeOpen("新段没有服务端的检索内容")
    }

    private fun checkMovedBlockBeforeOpen(insertedText: String) {
        val indexed = markdownBlock("正式命中的唯一词段落")
        val note = NoteDocument.create().withBlocks(listOf(markdownBlock("开头"), indexed))
        installCloudFixture(note)
        openCloudHitFromSearch(note.id)
        val version = checkNotNull(cloudVersion).let {
            Json.decodeFromString<NoteMaterialVersionDtoApiResponse>(it).data!!.upload.versionId
        }
        searchPages[1] = page(1, 1, 1, listOf(note.id to "云端"))
            .replace(""""index":1""", """"index":2,"versionId":"$version","excerpt":"正式命中的唯一词段落"""")
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil { model.noteSearchState.value.items.singleOrNull()?.index == 2 && !model.noteSearchState.value.loading }
        val hit = model.noteSearchState.value.items.single()
        val inserted = markdownBlock(insertedText)
        model.notes.update(note.id) { it.withBlocks(listOf(it.blocks.first(), inserted, indexed)) }
        val local = model.notes.state.value.documents.getValue(note.id)
        var destination: NativeNoteSearchTarget? = null
        model.openNoteSearchResult(hit) { destination = it }
        val landing = resolveNoteSearchLanding(local, checkNotNull(destination))
        assertFalse("an ordinal collision must not highlight the inserted block", landing.status == NoteSearchLandingStatus.Found &&
            landing.blockId == inserted.string("id"))
        if (landing.status == NoteSearchLandingStatus.Found) {
            assertEquals("only the original matching block may be highlighted", indexed.string("id"), landing.blockId)
        }
        assertEquals(local.source, model.notes.state.value.documents.getValue(note.id).source)
    }

    private fun openCloudHitFromSearch(noteId: String) {
        searchPages[1] = page(page = 1, totalPages = 1, totalCount = 1, items = listOf(noteId to "云端 B"))
        model.searchNotes("唯一词", NoteSearchMatch.All, NoteSearchSort.Relevance)
        awaitUntil {
            model.noteSearchState.value.items.singleOrNull()?.noteId == noteId &&
                !model.noteSearchState.value.loading
        }
        val opened = AtomicReference<String?>(null)
        model.openNoteSearchResult(model.noteSearchState.value.items.single()) { opened.set(it.noteId) }
        awaitUntil { opened.get() == noteId && !model.busy.value }
        assertEquals("the restored document must be loaded", noteId, model.notes.state.value.documents[noteId]?.id)
    }

    private fun installCloudFixture(note: NoteDocument) {
        val versionId = newNoteId()
        val noteBytes = note.source.toString().toByteArray(Charsets.UTF_8)
        val documentBytes = note.blocks
            .filter { it.string("kind") == "markdown" }
            .joinToString("\n\n") { it.string("text") }
            .toByteArray(Charsets.UTF_8)
        val inputJson = buildJsonObject {
            put("note", note.source)
            put("recordings", JsonArray(emptyList()))
            put("createdAtMillis", JsonPrimitive(1_000L))
        }.toString()
        val files = listOf(
            NoteMaterialFile("note.json", NoteMaterialKind.Document, sha256(noteBytes), noteBytes.size.toLong()),
            NoteMaterialFile("document.md", NoteMaterialKind.Markdown, sha256(documentBytes), documentBytes.size.toLong()),
        )
        val manifest = NoteMaterialManifest(
            versionId = versionId,
            noteId = note.id,
            revision = note.revision,
            inputSha256 = sha256(inputJson.toByteArray(Charsets.UTF_8)),
            files = files,
        )
        val uploadFiles = files.mapIndexed { index, file ->
            NoteMaterialUploadFileDto(
                index = index,
                kind = file.kind.name,
                partCount = 1,
                path = file.path,
                sha256 = file.sha256,
                sizeBytes = file.sizeBytes,
                uploadedParts = listOf(0),
            )
        }
        val upload = NoteMaterialUploadDto(
            createdAt = "2026-12-03T00:00:00Z",
            currentVersionId = versionId,
            expiresAt = "2099-01-01T00:00:00Z",
            files = uploadFiles,
            hasConflict = false,
            isCurrent = true,
            limits = NoteMaterialUploadLimitsDto(
                2048,
                1_000_000,
                10,
                Long.MAX_VALUE,
                64L * 1024 * 1024,
                10,
                5 * 1024 * 1024,
                24,
            ),
            noteId = note.id,
            phase = "Uploaded",
            versionId = versionId,
        )
        val summary = NativeNoteSummaryDto(
            audio = NativeNoteRecordingSummaryDto(
                recordingCount = 0,
                sampleRate = 16_000,
                totalDurationMilliseconds = 0,
                totalSamples = 0,
            ),
            createdAt = "2026-12-03T00:00:00Z",
            currentVersionId = versionId,
            hasConflict = false,
            lastModifiedAt = "2026-12-03T00:00:00Z",
            noteId = note.id,
            processing = NativeNoteProcessingSummaryDto(
                organizationState = NoteProcessingChainState.NOTAPPLICABLE,
                state = NoteProcessingState.COMPLETED,
                transcriptionState = NoteProcessingChainState.SUCCEEDED,
                uploadCreatedAt = "2026-12-03T00:00:00Z",
                uploadPhase = "Completed",
            ),
            title = note.title,
        )
        cloudPage = Json.encodeToString(
            NativeNotePageDtoApiResponse(
                0,
                NativeNotePageDto(items = listOf(summary), offset = 0, total = 1),
                "ok",
                "2026-12-03T00:00:00Z",
            ),
        )
        cloudVersion = Json.encodeToString(
            NoteMaterialVersionDtoApiResponse(
                0,
                NoteMaterialVersionDto(inputJson, Json.encodeToString(manifest), upload),
                "ok",
                "2026-12-03T00:00:00Z",
            ),
        )
        cloudFiles = mapOf(0 to noteBytes, 1 to documentBytes)
    }

    private fun dispatcher() = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path.startsWith("/api/v1/search?") -> {
                    searchRequests.incrementAndGet()
                    if (searchStatusCode != 200) {
                        MockResponse().setResponseCode(searchStatusCode)
                    } else {
                        val page = request.requestUrl?.queryParameter("page")?.toIntOrNull() ?: 1
                        MockResponse().setBody(searchPages[page] ?: errorPage(page))
                    }
                }
                "/files/" in path -> {
                    val index = path.substringAfterLast('/').toIntOrNull()
                    val bytes = index?.let(cloudFiles::get)
                    if (bytes == null) MockResponse().setResponseCode(404)
                    else MockResponse().setBody(Buffer().write(bytes))
                }
                path.endsWith("/current") -> {
                    val version = cloudVersion
                    if (version == null) MockResponse().setResponseCode(404)
                    else MockResponse().setBody(version)
                        .setHeader("Content-Type", "application/json; charset=utf-8")
                }
                path.startsWith("/api/v1/native-notes?") -> {
                    if (holdNextList.compareAndSet(true, false)) {
                        listEntered.countDown()
                        check(releaseList.await(15, TimeUnit.SECONDS))
                    }
                    val page = cloudPage
                    if (page == null) {
                        MockResponse().setResponseCode(404)
                    } else {
                        MockResponse().setBody(page)
                            .setHeader("Content-Type", "application/json; charset=utf-8")
                    }
                }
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

    private fun sha256(bytes: ByteArray) =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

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
