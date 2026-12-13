package com.pim.app.search

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import androidx.test.espresso.intent.Intents
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.app.ui.shell.PimShellActivity
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Q08 Important 3: a task/event search result must open the exact target in
 * the app-owned WebView (not the system browser), read real target content
 * back from the document, and return to the preserved search window.
 */
class GlobalSearchHostSessionConnectedTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = compose.activity.applicationContext
    private val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())

    private lateinit var server: MockWebServer
    private lateinit var settings: ServerSettingsStore
    private lateinit var tokens: TokenManager
    private var oldBaseUrl: String? = null
    private var oldSession: AuthSessionSnapshot? = null
    private var shellActivity: PimShellActivity? = null
    private var resumedShell: PimShellActivity? = null

    @Before
    fun setUp() {
        runCatching { Intents.release() }
        val deps = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
        settings = deps.serverSettingsStore()
        tokens = deps.tokenManager()
        oldBaseUrl = settings.getBaseUrl()
        oldSession = tokens.snapshot()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val url = request.requestUrl
                    ?: return jsonResponse(404, """{"code":404,"message":"missing url"}""")
                return when (val path = url.encodedPath) {
                    "/api/v1/search" -> jsonResponse(200, searchBody(url))
                    "/tasks", "/calendar", "/embed/android/today" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody(if (path == "/embed/android/today") legacyTodayPage() else hostPage(path))
                    "/api/v1/auth/me" -> jsonResponse(
                        200,
                        """{"code":0,"data":{"id":"q08-user","username":"q08"}}""",
                    )
                    "/api/v1/calendar/tasks/t1" -> jsonResponse(
                        200,
                        """{"code":0,"data":{"id":"t1","title":"标题 t1"}}""",
                    )
                    "/api/v1/calendar/events/e1" -> jsonResponse(
                        200,
                        """{"code":0,"data":{"id":"e1","title":"标题 e1"}}""",
                    )
                    else -> jsonResponse(404, """{"code":404,"message":"not found: $path"}""")
                }
            }
        }
        server.start()
        val baseUrl = server.url("/api/v1/").toString()
        settings.setBaseUrl(baseUrl)
        check(
            tokens.saveTokens(
                accessToken = ACCESS,
                refreshToken = REFRESH,
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = baseUrl,
                ownerId = "a0000000-0000-4000-8000-000000000902",
                ownerName = "Q08 Host Session",
            ),
        ) { "合成 host-session 账号未能写入隔离会话" }
    }

    @After
    fun tearDown() {
        shellActivity?.let { activity ->
            instrumentation.runOnMainSync {
                runCatching { activity.finish() }
            }
        }
        shellActivity = null
        runCatching { server.shutdown() }
        runCatching { tokens.clear() }
        oldSession?.tokens?.let { previous ->
            val identity = oldSession?.serverIdentity
            val ownerId = oldSession?.ownerId
            if (identity != null) {
                if (ownerId != null) {
                    runCatching {
                        tokens.saveOwned(
                            previous.accessToken,
                            previous.refreshToken,
                            previous.expiresAtUtcMillis,
                            identity,
                            ownerId,
                            oldSession?.ownerName,
                        )
                    }
                } else {
                    runCatching {
                        tokens.save(
                            previous.accessToken,
                            previous.refreshToken,
                            previous.expiresAtUtcMillis,
                            identity,
                        )
                    }
                }
            }
        }
        val previousBase = oldBaseUrl
        runCatching {
            if (previousBase.isNullOrBlank()) {
                context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
                    .edit().remove("server_base_url").commit()
            } else {
                settings.setBaseUrl(previousBase)
            }
        }
    }

    @Test
    fun taskResultOpensExactTargetInTrustedHostSessionAndReturnsToSearch() {
        openSearchAndSubmit()
        awaitTag("global-search-result-task-t1")
        clickTag("global-search-result-task-t1")

        assertHostTarget(
            path = "/tasks",
            targetId = "t1",
            targetApiPath = "/api/v1/calendar/tasks/t1",
        )
        assertSearchWindowPreserved("task-t1")
    }

    @Test
    fun eventResultOpensExactTargetInTrustedHostSessionAndReturnsToSearch() {
        openSearchAndSubmit()
        awaitTag("global-search-result-event-e1")
        clickTag("global-search-result-event-e1")

        assertHostTarget(
            path = "/calendar",
            targetId = "e1",
            targetApiPath = "/api/v1/calendar/events/e1",
        )
        assertSearchWindowPreserved("event-e1")
    }

    @Test
    fun legacyTodayDocumentCannotUseHostTaskOperation() {
        openSearchAndSubmit()
        awaitTag("global-search-result-task-t1")
        clickTag("global-search-result-task-t1")
        assertHostTarget(
            path = "/tasks",
            targetId = "t1",
            targetApiPath = "/api/v1/calendar/tasks/t1",
        )
        assertSearchWindowPreserved("task-t1")
        val shell = resumedShell
            ?: throw AssertionError("positive control must keep the resumed shell reference")
        shellActivity = shell
        clickTextInActivity(shell, "今日")
        val webView = awaitWebView(shell)
        val marker = awaitBodyAttribute(webView, "data-legacy-marker") {
            it == "blocked" || it.startsWith("allowed:")
        }
        assertEquals(
            "legacy document must be blocked before any bearer proxy, got $marker",
            "blocked",
            marker,
        )
        synchronized(requests) {
            val legacyAttempts = requests.filter {
                it.requestUrl?.encodedPath == "/api/v1/calendar/tasks/t1"
            }
            assertEquals(
                "legacy document must not cause any bearer-proxied task request",
                1,
                legacyAttempts.size,
            )
        }
    }

    private fun assertHostTarget(path: String, targetId: String, targetApiPath: String) {
        val shell = awaitResumed(PimShellActivity::class.java)
        shellActivity = shell
        resumedShell = shell
        val webView = awaitWebView(shell)

        val state = awaitBodyAttribute(webView, "data-state") { it.isNotBlank() }
        assertEquals("ready:pim-host-windows:true", state)

        val target = awaitBodyAttribute(webView, "data-target") { it.startsWith("$path:") }
        assertEquals("$path:$targetId:$targetId:标题 $targetId", target)

        val leaked = evaluate(
            webView,
            "String(document.documentElement.innerHTML.indexOf('$ACCESS') >= 0 || " +
                "(localStorage.getItem('access_token') || '').indexOf('$ACCESS') >= 0)",
        )
        assertEquals("访问令牌不得进入 WebView DOM 或 localStorage", "false", leaked)

        val targetRequest = awaitRequest(targetApiPath)
        assertEquals("GET", targetRequest.method)
        assertEquals("Bearer $ACCESS", targetRequest.getHeader("Authorization"))
        val documentRequest = awaitRequest(path)
        assertNull(
            "主文档不得携带原生访问令牌",
            documentRequest.getHeader("Authorization"),
        )

        instrumentation.runOnMainSync { shell.onBackPressedDispatcher.onBackPressed() }
        awaitResumed(MainActivity::class.java)
        compose.waitForIdle()
    }

    private fun assertSearchWindowPreserved(resultTagSuffix: String) {
        compose.onNodeWithTag("global-search-query").assertTextContains("季度 计划")
        compose.onNodeWithTag("global-search-result-$resultTagSuffix").assertIsDisplayed()
        compose.onNodeWithTag("global-search-screen").assertIsDisplayed()
    }

    private fun openSearchAndSubmit() {
        compose.onNodeWithTag("pim-nav-more").performClick()
        awaitTag("pim-more-search")
        compose.onNodeWithTag("pim-more-search").performClick()
        awaitTag("global-search-screen")
        compose.onNode(hasTestTag("global-search-query") and hasSetTextAction())
            .performScrollTo()
            .performTextReplacement("季度 计划")
        Espresso.closeSoftKeyboard()
        clickTag("global-search-submit")
        awaitTag("global-search-result-note-n1")
        awaitTag("global-search-result-task-t1")
        awaitTag("global-search-result-event-e1")
    }

    private fun clickTag(tag: String) {
        compose.onNode(hasTestTag(tag) and hasClickAction())
            .performScrollTo()
            .performClick()
    }

    private fun awaitTag(tag: String, timeoutMillis: Long = 20_000) {
        compose.waitUntil(timeoutMillis) {
            compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun <T : Activity> awaitResumed(activityClass: Class<T>): T {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            val found = arrayOfNulls<Activity>(1)
            instrumentation.runOnMainSync {
                found[0] = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .firstOrNull { activityClass.isInstance(it) }
            }
            found[0]?.let { return activityClass.cast(it) }
            Thread.sleep(100)
        }
        throw AssertionError("没有等到 ${activityClass.simpleName} RESUMED")
    }

    private fun awaitWebView(activity: Activity): WebView {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            val found = arrayOfNulls<WebView>(1)
            instrumentation.runOnMainSync {
                found[0] = findWebView(activity.window.decorView)
            }
            found[0]?.let { return it }
            Thread.sleep(100)
        }
        throw AssertionError("PimShellActivity 中没有找到真实 WebView")
    }

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findWebView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun clickTextInActivity(activity: Activity, text: String) {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            val clicked = booleanArrayOf(false)
            instrumentation.runOnMainSync {
                clicked[0] = clickTextRecursive(activity.window.decorView, text)
            }
            if (clicked[0]) return
            Thread.sleep(200)
        }
        throw AssertionError("没有在 PimShellActivity 中点到 $text")
    }

    private fun clickTextRecursive(view: View, text: String): Boolean {
        val label = (view as? android.widget.TextView)?.text?.toString()
        if (label == text) {
            var current: View? = view
            while (current != null) {
                if (current.isClickable) {
                    return current.performClick()
                }
                current = current.parent as? View
            }
            return view.performClick()
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                if (clickTextRecursive(view.getChildAt(index), text)) return true
            }
        }
        return false
    }

    private fun awaitBodyAttribute(
        webView: WebView,
        attribute: String,
        predicate: (String) -> Boolean,
    ): String {
        val deadline = System.currentTimeMillis() + 30_000
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            last = evaluate(
                webView,
                "document.body ? document.body.getAttribute('$attribute') : null",
            )
            if (last != null && predicate(last)) return last
            Thread.sleep(200)
        }
        throw AssertionError("WebView 未读回 $attribute，最后值=$last")
    }

    private fun evaluate(webView: WebView, expression: String): String? {
        val latch = CountDownLatch(1)
        var result: String? = null
        instrumentation.runOnMainSync {
            runCatching {
                webView.evaluateJavascript(expression) { value ->
                    result = value
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
        }
        latch.await(10, TimeUnit.SECONDS)
        val raw = result ?: return null
        if (raw == "null") return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    private fun awaitRequest(path: String, timeoutMillis: Long = 20_000): RecordedRequest {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            synchronized(requests) {
                requests.firstOrNull { it.requestUrl?.encodedPath == path }?.let { return it }
            }
            Thread.sleep(100)
        }
        val seen = synchronized(requests) { requests.map { it.requestUrl?.encodedPath } }
        throw AssertionError("没有收到 $path，已收到 $seen")
    }

    private fun jsonResponse(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun searchBody(url: HttpUrl): String {
        val items = listOf(
            item("n1", "note"),
            item("t1", "task"),
            item("e1", "event"),
        )
        val groups = JSONArray()
        listOf("note", "task", "event").forEach { domain ->
            groups.put(
                JSONObject()
                    .put("domain", domain)
                    .put("label", when (domain) {
                        "note" -> "笔记"
                        "task" -> "任务"
                        else -> "日程"
                    })
                    .put("totalCount", 1)
                    .put("items", JSONArray().put(items.first { it.first == domain }.second)),
            )
        }
        val data = JSONObject()
            .put("generatedAt", "2026-12-13T00:00:00Z")
            .put("match", url.queryParameter("match") ?: "all")
            .put("noteFields", "all")
            .put("page", 1)
            .put("pageSize", 20)
            .put("query", url.queryParameter("q") ?: "")
            .put("scope", url.queryParameter("scope") ?: "all")
            .put("sort", url.queryParameter("sort") ?: "relevance")
            .put("totalCount", 3)
            .put("totalPages", 1)
            .put("resultSetRevision", REVISION)
            .put("groups", groups)
            .put("items", JSONArray(items.map { it.second }))
        return JSONObject()
            .put("code", 0)
            .put("data", data)
            .put("message", "ok")
            .put("timestamp", "2026-12-13T00:00:00Z")
            .toString()
    }

    private fun item(id: String, domain: String): Pair<String, JSONObject> = domain to JSONObject()
        .put("id", id)
        .put("moduleName", if (domain == "note") "notes" else "calendar")
        .put("snippet", "命中摘要 $id")
        .put("title", "标题 $id")
        .put("type", domain)
        .put(
            "url",
            when (domain) {
                "note" -> "/native-notes?note=$id"
                "task" -> "/tasks?task=$id"
                else -> "/calendar?event=$id"
            },
        )
        .put("domain", domain)
        .put("matchedFields", JSONArray().put("title"))

    private fun hostPage(path: String): String {
        val parameter = if (path == "/tasks") "task" else "event"
        val targetBase = if (path == "/tasks") {
            "/api/v1/calendar/tasks/"
        } else {
            "/api/v1/calendar/events/"
        }
        return """
<!doctype html><html><head><meta charset="utf-8"><title>Q08 host</title></head>
<body data-state="" data-target="">
<script>
(function () {
  function start() {
    if (!window.chrome || !window.chrome.webview) {
      setTimeout(start, 10);
      return;
    }
    function send(frame) {
      window.chrome.webview.postMessage(JSON.stringify(frame));
    }
    function requestTarget() {
      var id = new URLSearchParams(location.search).get('$parameter');
      var target = '$targetBase' + encodeURIComponent(id);
      fetch(target, { referrer: location.href, referrerPolicy: 'same-origin' })
        .then(function (response) { return response.json(); })
        .then(function (body) {
          var value = body && body.data ? body.data.id + ':' + body.data.title : '';
          document.body.setAttribute('data-target', '$path:' + id + ':' + value);
        })
        .catch(function (error) {
          document.body.setAttribute('data-target', 'error:' + error);
        });
    }
    window.chrome.webview.addEventListener('message', function (event) {
      var frame = JSON.parse(event.data);
      if (frame.type !== 'host.state') return;
      document.body.setAttribute(
        'data-state',
        'ready:' + frame.product + ':' + frame.authenticated
      );
      fetch('/api/v1/auth/me', { referrer: location.href, referrerPolicy: 'same-origin' })
        .then(function (response) { return response.json(); })
        .then(function () { requestTarget(); })
        .catch(function (error) {
          document.body.setAttribute('data-target', 'auth-error:' + error);
        });
    });
    send({
      v: 1,
      type: 'page.ready',
      requestId: 'req-q08-ready',
      clientNonce: 'nonce-q08-connected'
    });
  }
  start();
})();
</script>
</body></html>
        """.trimIndent()
    }

    private fun legacyTodayPage(): String {
        return """
<!doctype html><html><head><meta charset="utf-8"><title>Q08 legacy</title></head>
<body data-legacy-marker="">
<script>
(function () {
  fetch('/api/v1/calendar/tasks/t1', { referrer: location.href, referrerPolicy: 'same-origin' })
    .then(function (response) {
      if (!response.ok) {
        document.body.setAttribute('data-legacy-marker', 'blocked');
      } else {
        document.body.setAttribute('data-legacy-marker', 'allowed:' + response.status);
      }
    })
    .catch(function () {
      document.body.setAttribute('data-legacy-marker', 'blocked');
    });
})();
</script>
</body></html>
        """.trimIndent()
    }

    private companion object {
        const val ACCESS = "q08-host-access-token"
        const val REFRESH = "q08-host-refresh-token"
        const val REVISION = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
    }
}
