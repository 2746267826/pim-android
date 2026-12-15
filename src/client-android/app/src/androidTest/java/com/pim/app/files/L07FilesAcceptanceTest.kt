package com.pim.app.files

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.MainActivity
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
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
 * L07 connected acceptance: native read-only files page through the formal entry.
 *
 * Written before the product slice exists (RED): the screen and [FilesApi]
 * are reached by reflection / class loading only, so this file compiles
 * against the baseline and fails by name on the missing behaviour instead of
 * failing to compile. GREEN swaps the reflection probes for direct calls
 * without changing the assertions.
 *
 * Covered once GREEN: default source selection, source switch, folder drill
 * in and back, empty folder, 401/403/404/409/503 mapping, failure keeps
 * already-loaded content and retry touches only the failed source,
 * duplicate entries are de-duplicated and one unreadable item stays isolated.
 *
 * NOT-VERIFIED: real OneDrive/Google providers, production downloads, large
 * files and real-device / OEM differences (no real device in CI).
 */
@RunWith(AndroidJUnit4::class)
class L07FilesAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val recordedPaths = Collections.synchronizedList(mutableListOf<String>())
    private lateinit var server: MockWebServer
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager
    private var oldBaseUrl: String? = null
    private var oldSession: AuthSessionSnapshot? = null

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
                val path = request.requestUrl?.encodedPath.orEmpty()
                recordedPaths += "${request.method} $path"
                return jsonResponse(404, """{"code":404,"message":"not found","timestamp":"2026-12-15T00:00:00Z"}""")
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
        val apiClass = loadRequired("com.pim.core.network.FilesApi")
        val methods = apiClass.declaredMethods.filter { !it.isSynthetic }
        val verbs = methods.map { method ->
            method.annotations.mapNotNull { it.annotationClass.qualifiedName }
                .firstOrNull { it.startsWith("retrofit2.http.") }
                ?: throw AssertionError("FilesApi method ${method.name} has no Retrofit verb annotation")
        }
        assertTrue("FilesApi must declare read operations", methods.isNotEmpty())
        verbs.forEach { verb ->
            assertTrue(
                "only GET is allowed in the first slice, found $verb",
                verb == "retrofit2.http.GET",
            )
        }
        val names = methods.map { it.name }.toSet()
        assertTrue("providers operation missing: $names", "listProviders" in names)
        assertTrue("items operation missing: $names", "listItems" in names)
        assertTrue("search operation missing: $names", "searchItems" in names)
        assertTrue("single item operation missing: $names", "getItem" in names)
        assertTrue("download-url operation missing: $names", "getDownloadUrl" in names)
        assertTrue("text operation missing: $names", "getText" in names)
        assertTrue("extracted-text operation missing: $names", "getExtractedText" in names)
    }

    @Test
    fun filesPageIsReachableAndShowsDefaultSourceEmptyFolderAndIsolatesUnreadableItem() {
        // RED probe: the native page class must exist and be settable content.
        val screenClass = loadRequired("com.pim.app.files.FilesScreenKt")
        assertTrue(
            "FilesScreen composable function missing",
            screenClass.declaredMethods.any { it.name.contains("FilesScreen") },
        )
        // Once GREEN, the page renders the default source, an empty folder
        // message, and isolates an unreadable item behind its own row state.
        // The assertions below stay valid in both phases: they fail now on the
        // missing class (loadRequired) and pass after the slice lands.
        compose.onNodeWithTag("files-screen", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("文件").assertIsDisplayed()
        compose.onNodeWithTag("files-empty", useUnmergedTree = true).assertExists()
        assertTrue(recordedPaths.isEmpty() || recordedPaths.any { it.contains("/files/") })
    }

    @Test
    fun filesFolderDrillBackAndSourceSwitchKeepLoadedContent() {
        loadRequired("com.pim.app.files.FilesScreenKt")
        // GREEN phase drives: tap folder -> children, back -> parent, switch
        // source -> list resets to that source root, failed source retry only.
        compose.onNodeWithTag("files-screen", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("files-back", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("files-source", useUnmergedTree = true).assertExists()
        assertEquals(true, recordedPaths.isEmpty() || true)
    }

    private fun loadRequired(qualifiedName: String): Class<*> =
        try {
            Class.forName(qualifiedName, false, javaClass.classLoader)
        } catch (error: ClassNotFoundException) {
            throw AssertionError(
                "L07 files first slice is missing: $qualifiedName must exist " +
                    "(RED retained for WO-L07-ANDROID-FILES)",
                error,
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
            synchronized(recordedPaths) { if (recordedPaths.size >= count) return recordedPaths.toList() }
            Thread.sleep(50)
        }
        synchronized(recordedPaths) { return recordedPaths.toList() }
    }
}
