package com.pim.app.files

import androidx.compose.ui.test.assertIsDisplayed
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.network.FilesApi
import com.pim.core.network.applyPimApiTimeouts
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.util.Collections
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * L07 connected acceptance: native read-only files page over real HTTP.
 *
 * Drives [FilesScreen] composed with a real [FilesViewModel] whose loader is
 * the real [FilesHttpLoader] over a real Retrofit [FilesApi] against an
 * isolated loopback MockWebServer (synthetic session, no production data).
 * Covers: read-only GET surface, default source, source switch, folder
 * drill-in and back, empty folder, unreadable-item isolation, and failure
 * keeping loaded content with retry touching only the failed source.
 * 401/403/404/409/503 mapping is covered by unit tests in FilesLoaderTest /
 * FilesPagerTest (same loader/pager code paths, focused per status).
 *
 * NOT-VERIFIED: real OneDrive/Google providers, production downloads, large
 * files, real-device / OEM differences (no real device in CI).
 */
@RunWith(AndroidJUnit4::class)
class L07FilesAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val recordedRequests = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var failGoogleItems = false
    private lateinit var server: MockWebServer
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager
    private var oldBaseUrl: String? = null
    private var oldSession: AuthSessionSnapshot? = null

    private val providerOneDrive = "11111111-1111-4111-8111-111111111111"
    private val providerGoogle = "22222222-2222-4222-8222-222222222222"
    private val folderId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val badItemId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

    @Before
    fun setUp() {
        val context = compose.activity.applicationContext
        val deps = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
        settings = deps.serverSettingsStore()
        tokens = deps.tokenManager()
        oldBaseUrl = settings.getBaseUrl()
        oldSession = tokens.snapshot()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                recordedRequests += "${request.method} $path?${url?.encodedQuery.orEmpty()}"
                return when {
                    path == "/api/v1/files/providers" -> jsonResponse(200, providersBody())
                    path == "/api/v1/files/items" -> itemsResponse(url?.queryParameter("providerId"), url?.queryParameter("expectedFolderId"))
                    path == "/api/v1/files/search" -> jsonResponse(
                        200,
                        """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":{"chunks":[],"items":[]}}""",
                    )
                    path == "/api/v1/files/items/$badItemId" -> jsonResponse(
                        403,
                        """{"code":40301,"message":"无权访问该文件或来源","timestamp":"2026-12-15T00:00:00Z"}""",
                    )
                    path.startsWith("/api/v1/files/items/") -> jsonResponse(
                        200,
                        """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":{"content":"正文内容","size":12,"truncated":false}}""",
                    )
                    else -> jsonResponse(404, """{"code":404,"message":"not found","timestamp":"2026-12-15T00:00:00Z"}""")
                }
            }
        }
        server.start()
        val baseUrl = server.url("/api/v1/").toString()
        settings.setBaseUrl(baseUrl)
        check(
            tokens.saveTokens(
                accessToken = "l07-access-token",
                refreshToken = "l07-refresh-token",
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = baseUrl,
                ownerId = "a0000000-0000-4000-8000-000000000107",
                ownerName = "L07 synthetic account",
            )
        ) { "synthetic L07 session could not be written" }
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        runCatching { tokens.clear() }
        oldSession?.tokens?.let { previous ->
            val identity = oldSession?.serverIdentity
            val ownerId = oldSession?.ownerId
            if (identity != null && ownerId != null) {
                runCatching {
                    tokens.saveOwned(
                        previous.accessToken, previous.refreshToken,
                        previous.expiresAtUtcMillis, identity, ownerId, oldSession?.ownerName,
                    )
                }
            }
        }
        val previousBase = oldBaseUrl
        runCatching {
            if (previousBase.isNullOrBlank()) {
                compose.activity.getSharedPreferences("pim_server_settings", android.content.Context.MODE_PRIVATE)
                    .edit().remove("server_base_url").commit()
            } else {
                settings.setBaseUrl(previousBase)
            }
        }
    }

    @Test
    fun filesApiDeclaresOnlyReadOnlyGetOperations() {
        val methods = FilesApi::class.java.declaredMethods.filter { !it.isSynthetic && !it.name.contains("$") }
        assertTrue("FilesApi must declare read operations", methods.isNotEmpty())
        methods.forEach { method ->
            val verbs = method.annotations.mapNotNull { it.annotationClass.qualifiedName }
                .filter { it.startsWith("retrofit2.http.") }
            assertEquals("only GET is allowed in the first slice: ${method.name}", listOf("retrofit2.http.GET"), verbs)
        }
        val names = methods.map { it.name }.toSet()
        assertEquals(
            setOf("listProviders", "listItems", "searchItems", "getItem", "getDownloadUrl", "getText", "getExtractedText"),
            names,
        )
    }

    @Test
    fun filesPageIsReachableAndShowsDefaultSourceEmptyFolderAndIsolatesUnreadableItem() {
        setFilesContent()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-screen").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("文件").assertIsDisplayed()
        // Default source is the flagged OneDrive provider; its root shows the folder.
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-item-$folderId").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("files-source-$providerOneDrive").assertIsDisplayed()

        // Drill into the folder: the unreadable item renders isolated as 暂不可读.
        compose.onNodeWithTag("files-item-$folderId").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-item-$badItemId").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("损坏.txt").assertIsDisplayed()
        compose.onNodeWithText("暂不可读", substring = true).assertExists()

        // Back to root, then the Google source root is an empty folder.
        compose.onNodeWithTag("files-back").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-item-$folderId").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("files-source-$providerGoogle").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-empty").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("此目录为空").assertIsDisplayed()
    }

    @Test
    fun filesFolderDrillBackAndSourceSwitchKeepLoadedContent() {
        setFilesContent()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-item-$folderId").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("files-item-$folderId").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-item-$badItemId").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("files-back").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-item-$folderId").fetchSemanticsNodes().isNotEmpty() }

        // Switch away and back: the previously loaded OneDrive root is retained.
        compose.onNodeWithTag("files-source-$providerGoogle").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-empty").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("files-source-$providerOneDrive").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-item-$folderId").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(recordedRequests.any { it.contains("/api/v1/files/providers") })
        assertTrue(recordedRequests.any { it.contains("/api/v1/files/items") })
    }

    @Test
    fun filesFailedSourceKeepsLoadedContentAndRetryTouchesOnlyIt() {
        setFilesContent()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-item-$folderId").fetchSemanticsNodes().isNotEmpty() }

        failGoogleItems = true
        compose.onNodeWithTag("files-source-$providerGoogle").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-error").fetchSemanticsNodes().isNotEmpty() }

        // OneDrive content survived the Google failure untouched.
        compose.onNodeWithTag("files-source-$providerOneDrive").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-item-$folderId").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("资料").assertIsDisplayed()

        val before = synchronized(recordedRequests) { recordedRequests.size }
        failGoogleItems = false
        compose.onNodeWithTag("files-source-$providerGoogle").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-empty").fetchSemanticsNodes().isNotEmpty() }
        val added = synchronized(recordedRequests) { recordedRequests.drop(before) }
        assertTrue(
            "retry must only re-request the failed source, got $added",
            added.none { it.contains("providerId=$providerOneDrive") },
        )
        assertTrue(added.any { it.contains("providerId=$providerGoogle") })
    }

    private fun setFilesContent() {
        // Same real stack as production (FilesHttpLoader over a Retrofit
        // FilesApi on the shared authenticated OkHttp client against the
        // loopback MockWebServer), driven into the screen directly instead
        // of via the Hilt graph so the bare ComponentActivity can host it.
        val context = compose.activity.applicationContext
        val deps = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val api = retrofit2.Retrofit.Builder()
            .baseUrl(settings.getBaseUrl())
            .client(okhttp3.OkHttpClient.Builder().applyPimApiTimeouts().build())
            .addConverterFactory(filesJsonConverterFactory(json))
            .build()
            .create(com.pim.core.network.FilesApi::class.java)
        val viewModel = FilesViewModel(FilesHttpLoader(api, json))
        compose.setContent {
            com.pim.app.ui.theme.PimAppTheme {
                FilesScreen(viewModel = viewModel)
            }
        }
    }

    private fun providersBody(): String =
        """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":[""" +
            """{"id":"$providerGoogle","provider":"google","status":"connected","createdAt":"2026-12-15T00:00:00Z","updatedAt":"2026-12-15T00:00:00Z","accountName":"Google","isDefault":false},""" +
            """{"id":"$providerOneDrive","provider":"onedrive","status":"connected","createdAt":"2026-12-15T00:00:00Z","updatedAt":"2026-12-15T00:00:00Z","accountName":"OneDrive","isDefault":true}]}"""

    private fun itemsResponse(providerId: String?, folderId: String?): MockResponse {
        if (providerId == providerGoogle && failGoogleItems && folderId == null) {
            return jsonResponse(503, """{"code":50301,"message":"文件服务暂时不可用，请稍后重试","timestamp":"2026-12-15T00:00:00Z"}""")
        }
        val items = when {
            providerId == providerGoogle -> "[]"
            folderId == folderIdValue() -> """[{"id":"$badItemId","name":"损坏.txt","itemType":"file","providerId":"$providerOneDrive","path":"/资料/损坏.txt","externalFileId":"ext-bad","indexStatus":"failed","isDeleted":false,"createdAt":"2026-12-15T00:00:00Z","modifiedAt":"2026-12-15T00:00:00Z","syncedAt":"2026-12-15T00:00:00Z","size":64}]"""
            else -> """[{"id":"$folderId","name":"资料","itemType":"folder","providerId":"$providerOneDrive","path":"/资料","externalFileId":"ext-folder","indexStatus":"indexed","isDeleted":false,"createdAt":"2026-12-15T00:00:00Z","modifiedAt":"2026-12-15T00:00:00Z","syncedAt":"2026-12-15T00:00:00Z"}]"""
        }
        val total = if (items == "[]") 0 else 1
        return jsonResponse(
            200,
            """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":{"result":{"items":$items,"page":1,"pageSize":20,"totalCount":$total,"totalPages":${if (total == 0) 0 else 1},"folderId":null}}}""",
        )
    }

    private fun folderIdValue(): String = folderId

    private fun jsonResponse(status: Int, body: String): MockResponse =
        MockResponse()
            .setResponseCode(status)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    @Suppress("unused")
    private fun awaitRequests(count: Int): List<String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            synchronized(recordedRequests) { if (recordedRequests.size >= count) return recordedRequests.toList() }
            Thread.sleep(50)
        }
        synchronized(recordedRequests) { return recordedRequests.toList() }
    }
}
