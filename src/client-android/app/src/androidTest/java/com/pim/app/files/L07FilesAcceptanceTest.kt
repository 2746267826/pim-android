package com.pim.app.files

import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.MainActivity
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.network.FilesApi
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
    val compose = createAndroidComposeRule<MainActivity>()

    private val recordedRequests = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var failGoogleItems = false
    @Volatile private var failOneDriveContinuationOnce = false
    private lateinit var server: MockWebServer
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager
    private var oldBaseUrl: String? = null
    private var oldSession: AuthSessionSnapshot? = null

    private val providerOneDrive = "11111111-1111-4111-8111-111111111111"
    private val providerGoogle = "22222222-2222-4222-8222-222222222222"
    private val folderId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val badItemId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val firstChildId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
    private val secondChildId = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"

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
                    path == "/api/v1/files/items" -> itemsResponse(
                        url?.queryParameter("providerId"),
                        url?.queryParameter("path"),
                        url?.queryParameter("expectedFolderId"),
                        url?.queryParameter("page")?.toIntOrNull() ?: 1,
                    )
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
            setOf(
                "listProviders",
                "listItems",
                "searchItems",
                "getItem",
                "getDownloadUrl",
                "getText",
                "getExtractedText",
                "getStorageSnapshot",
            ),
            names,
        )
    }

    @Test
    fun filesPageIsReachableAndShowsDefaultSourceEmptyFolderAndIsolatesUnreadableItem() {
        setFilesContent()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-screen").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("文件").assertIsDisplayed()
        // Default source is the flagged OneDrive provider; its root shows the folder.
        waitForFilesItem(folderId)
        compose.onNodeWithTag("files-source-$providerOneDrive").assertIsDisplayed()

        // Drill into the folder: the unreadable item renders isolated as 暂不可读.
        compose.onNodeWithTag("files-item-$folderId").performClick()
        waitForFilesItem(badItemId)
        compose.onNodeWithText("损坏.txt").assertIsDisplayed()
        compose.onNodeWithText("暂不可读", substring = true).assertExists()

        // Back to root, then the Google source root is an empty folder.
        compose.onNodeWithTag("files-back").performClick()
        waitForFilesItem(folderId)
        compose.onNodeWithTag("files-source-$providerGoogle").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-empty").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("此目录为空").assertIsDisplayed()
    }

    @Test
    fun filesFolderDrillBackAndSourceSwitchKeepLoadedContent() {
        setFilesContent()
        waitForFilesItem(folderId)
        compose.onNodeWithTag("files-item-$folderId").performClick()
        waitForFilesItem(badItemId)
        compose.onNodeWithTag("files-back").performClick()
        waitForFilesItem(folderId)

        // Switch away and back: the previously loaded OneDrive root is retained.
        compose.onNodeWithTag("files-source-$providerGoogle").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-empty").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("files-source-$providerOneDrive").performClick()
        waitForFilesItem(folderId)
        assertTrue(recordedRequests.any { it.contains("/api/v1/files/providers") })
        assertTrue(recordedRequests.any { it.contains("/api/v1/files/items") })
    }

    @Test
    fun filesFolderRequestsUsePathIdentityForDrillBackAndContinuationRetry() {
        setFilesContent()
        waitForFilesItem(folderId)
        compose.onNodeWithTag("files-item-$folderId").performClick()
        waitForFilesItem(badItemId)

        failOneDriveContinuationOnce = true
        compose.onNodeWithTag("files-load-more").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("files-retry").performClick()
        waitForFilesItem(secondChildId)
        compose.onNodeWithTag("files-item-$badItemId").assertExists()
        compose.onNodeWithTag("files-item-$firstChildId").assertExists()
        compose.onNodeWithTag("files-item-$secondChildId").assertExists()
        assertEquals(1, compose.onAllNodesWithTag("files-item-$badItemId").fetchSemanticsNodes().size)

        compose.onNodeWithTag("files-back").performClick()
        waitForFilesItem(folderId)

        val requests = synchronized(recordedRequests) { recordedRequests.toList() }
        val folderRequests = requests.mapNotNull(::parseItemsRequest)
            .filter { it.providerId == providerOneDrive && it.path == "/资料" }
        assertEquals(listOf(1, 2, 2), folderRequests.map { it.page })
        assertTrue(folderRequests.all { it.expectedFolderId == folderId })
        val rootRequests = requests.mapNotNull(::parseItemsRequest)
            .filter { it.providerId == providerOneDrive && it.path == "/" && it.expectedFolderId == null }
        assertTrue("root load and folder back must carry the root identity", rootRequests.size >= 2)
    }

    @Test
    fun failedHomepageRefreshKeepsLoadedItems() {
        setFilesContent()
        waitForFilesItem(folderId)
        failOneDriveRootRequests = 1

        compose.onNodeWithTag("files-refresh").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-error").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithTag("files-item-$folderId").assertIsDisplayed()
        assertTrue(synchronized(recordedRequests) { recordedRequests.any { request ->
            parseItemsRequest(request)?.let {
                it.providerId == providerOneDrive && it.path == "/" && it.expectedFolderId == null
            } == true
        } })
    }

    @Test
    fun filesFailedSourceKeepsLoadedContentAndRetryTouchesOnlyIt() {
        setFilesContent()
        waitForFilesItem(folderId)

        failGoogleItems = true
        compose.onNodeWithTag("files-source-$providerGoogle").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("files-error").fetchSemanticsNodes().isNotEmpty() }

        // OneDrive content survived the Google failure untouched.
        compose.onNodeWithTag("files-source-$providerOneDrive").performClick()
        waitForFilesItem(folderId)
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
        compose.runOnUiThread {
            compose.activity.setContent {
                com.pim.app.ui.theme.PimAppTheme {
                    FilesScreen()
                }
            }
        }
    }

    private fun waitForFilesItem(id: String) {
        val tag = "files-item-$id"
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithTag("files-error").fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithTag("files-providers-error").fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithTag("files-empty").fetchSemanticsNodes().isNotEmpty()
        }
        val found = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        val requestLog = synchronized(recordedRequests) { recordedRequests.joinToString(" | ") }
        assertTrue("Expected $tag; observed requests: $requestLog", found)
    }

    private fun providersBody(): String =
        """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":[""" +
            """{"id":"$providerGoogle","provider":"google","status":"connected","createdAt":"2026-12-15T00:00:00Z","updatedAt":"2026-12-15T00:00:00Z","accountName":"Google","isDefault":false},""" +
            """{"id":"$providerOneDrive","provider":"onedrive","status":"connected","createdAt":"2026-12-15T00:00:00Z","updatedAt":"2026-12-15T00:00:00Z","accountName":"OneDrive","isDefault":true}]}"""

    @Volatile private var failOneDriveRootRequests = 0

    private fun itemsResponse(
        providerId: String?,
        requestedPath: String?,
        requestedFolderId: String?,
        page: Int,
    ): MockResponse {
        val normalizedPath = requestedPath ?: "/"
        if (providerId == providerGoogle && failGoogleItems && requestedFolderId == null) {
            return jsonResponse(503, """{"code":50301,"message":"文件服务暂时不可用，请稍后重试","timestamp":"2026-12-15T00:00:00Z"}""")
        }
        if (providerId == providerOneDrive && normalizedPath == "/" && requestedFolderId == null && failOneDriveRootRequests > 0) {
            failOneDriveRootRequests--
            return jsonResponse(503, """{"code":50301,"message":"文件服务暂时不可用，请稍后重试","timestamp":"2026-12-15T00:00:00Z"}""")
        }
        if (providerId == providerOneDrive && normalizedPath == "/资料" && requestedFolderId == folderId && page == 2 && failOneDriveContinuationOnce) {
            failOneDriveContinuationOnce = false
            return jsonResponse(503, """{"code":50301,"message":"文件服务暂时不可用，请稍后重试","timestamp":"2026-12-15T00:00:00Z"}""")
        }
        if (providerId == providerOneDrive && requestedFolderId == folderId && normalizedPath != "/资料") {
            return jsonResponse(409, """{"code":40901,"message":"此路径已对应其他目录，请重新选择","timestamp":"2026-12-15T00:00:00Z"}""")
        }
        if (providerId == providerOneDrive && requestedFolderId != null && requestedFolderId != folderId) {
            return jsonResponse(404, """{"code":5304,"message":"目标目录不存在","timestamp":"2026-12-15T00:00:00Z"}""")
        }
        val items = when {
            providerId == providerGoogle -> "[]"
            providerId == providerOneDrive && normalizedPath == "/" && requestedFolderId == null ->
                """[{"id":"$folderId","name":"资料","itemType":"folder","providerId":"$providerOneDrive","path":"/资料","externalFileId":"ext-folder","indexStatus":"indexed","isDeleted":false,"createdAt":"2026-12-15T00:00:00Z","modifiedAt":"2026-12-15T00:00:00Z","syncedAt":"2026-12-15T00:00:00Z"}]"""
            providerId == providerOneDrive && normalizedPath == "/资料" && requestedFolderId == folderId && page == 1 ->
                """[{"id":"$badItemId","name":"损坏.txt","itemType":"file","providerId":"$providerOneDrive","path":"/资料/损坏.txt","externalFileId":"ext-bad","indexStatus":"failed","isDeleted":false,"createdAt":"2026-12-15T00:00:00Z","modifiedAt":"2026-12-15T00:00:00Z","syncedAt":"2026-12-15T00:00:00Z","size":64},{"id":"$firstChildId","name":"第一.txt","itemType":"file","providerId":"$providerOneDrive","path":"/资料/第一.txt","externalFileId":"ext-first","indexStatus":"indexed","isDeleted":false,"createdAt":"2026-12-15T00:00:00Z","modifiedAt":"2026-12-15T00:00:00Z","syncedAt":"2026-12-15T00:00:00Z","size":16}]"""
            providerId == providerOneDrive && normalizedPath == "/资料" && requestedFolderId == folderId && page == 2 ->
                """[{"id":"$badItemId","name":"损坏.txt","itemType":"file","providerId":"$providerOneDrive","path":"/资料/损坏.txt","externalFileId":"ext-bad","indexStatus":"failed","isDeleted":false,"createdAt":"2026-12-15T00:00:00Z","modifiedAt":"2026-12-15T00:00:00Z","syncedAt":"2026-12-15T00:00:00Z","size":64},{"id":"$secondChildId","name":"第二.txt","itemType":"file","providerId":"$providerOneDrive","path":"/资料/第二.txt","externalFileId":"ext-second","indexStatus":"indexed","isDeleted":false,"createdAt":"2026-12-15T00:00:00Z","modifiedAt":"2026-12-15T00:00:00Z","syncedAt":"2026-12-15T00:00:00Z","size":16}]"""
            else -> "[]"
        }
        val pageItems = if (providerId == providerOneDrive && normalizedPath == "/资料") 2 else if (items == "[]") 0 else 1
        val total = if (providerId == providerOneDrive && normalizedPath == "/资料") 3 else pageItems
        return jsonResponse(
            200,
            """{"code":0,"message":"ok","timestamp":"2026-12-15T00:00:00Z","data":{"result":{"items":$items,"page":$page,"pageSize":2,"totalCount":$total,"totalPages":${if (total == 0) 0 else if (total == 3) 2 else 1},"folderId":${if (providerId == providerOneDrive && normalizedPath == "/资料") "\"$folderId\"" else "null"}}}}""",
        )
    }

    private data class ItemsRequest(val providerId: String?, val path: String?, val expectedFolderId: String?, val page: Int)

    private fun parseItemsRequest(request: String): ItemsRequest? {
        if (!request.startsWith("GET /api/v1/files/items?")) return null
        val query = request.substringAfter('?').substringBefore(' ')
            .split('&').mapNotNull { part ->
                val pieces = part.split('=', limit = 2)
                if (pieces.size == 2) pieces[0] to java.net.URLDecoder.decode(pieces[1], Charsets.UTF_8.name()) else null
            }.toMap()
        return ItemsRequest(
            providerId = query["providerId"],
            path = query["path"],
            expectedFolderId = query["expectedFolderId"],
            page = query["page"]?.toIntOrNull() ?: 1,
        )
    }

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
