package com.pim.app.ui.shell

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.util.Log
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.pim.app.ui.components.PimButton
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.core.auth.AuthSessionStore
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import okhttp3.OkHttpClient
import java.net.URI

sealed class PimWebViewState {
    object Loading : PimWebViewState()
    data class Content(val url: String) : PimWebViewState()
    data class Error(val reason: String, val isLoginExpired: Boolean = false) : PimWebViewState()

    val isLoading: Boolean get() = this is Loading
    val isContent: Boolean get() = this is Content
    val isError: Boolean get() = this is Error
}

enum class PimWebNavigationAction {
    LoadInWebView,
    OpenInSystemBrowser,
    Block
}

data class ErrorMappingResult(val reason: String, val isLoginExpired: Boolean)

fun extractPath(url: String): String {
    return runCatching { URI(url).path ?: url }.getOrDefault(url)
}

fun extractOrigin(url: String): String? {
    return runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" }
            ?: return null
        val host = uri.host?.lowercase() ?: return null
        val displayHost = when {
            host.startsWith('[') && host.endsWith(']') -> host
            ':' in host -> "[$host]"
            else -> host
        }
        val defaultPort = if (scheme == "https") 443 else 80
        buildString {
            append(scheme)
            append("://")
            append(displayHost)
            if (uri.port > 0 && uri.port != defaultPort) {
                append(':')
                append(uri.port)
            }
        }
    }.getOrNull()
}

internal fun webViewDocumentKey(url: String): String {
    val origin = extractOrigin(url) ?: return url
    return origin + extractPath(url)
}

fun isTrustedEmbedPath(path: String): Boolean {
    return path == "/embed/android/today" || path == "/embed/android/tracks"
}

internal fun isHostSessionDocument(url: String, trustedOrigin: String): Boolean {
    val urlOrigin = extractOrigin(url) ?: return false
    val expectedOrigin = extractOrigin(trustedOrigin) ?: return false
    if (urlOrigin != expectedOrigin) return false
    return when (extractPath(url)) {
        "/tasks", "/calendar" -> true
        else -> false
    }
}

fun shouldOpenInSystemBrowser(navigationUrl: String, trustedOrigin: String): Boolean {
    val navigationOrigin = extractOrigin(navigationUrl) ?: return true
    val expectedOrigin = extractOrigin(trustedOrigin) ?: return true
    return navigationOrigin != expectedOrigin || !isTrustedEmbedPath(extractPath(navigationUrl))
}

fun decidePimWebNavigation(
    navigationUrl: String,
    trustedOrigin: String?
): PimWebNavigationAction {
    if (trustedOrigin == null) return PimWebNavigationAction.Block
    if (isBlockedCleartextUrl(navigationUrl)) return PimWebNavigationAction.Block
    return if (shouldOpenInSystemBrowser(navigationUrl, trustedOrigin)) {
        PimWebNavigationAction.OpenInSystemBrowser
    } else {
        PimWebNavigationAction.LoadInWebView
    }
}

fun isHttpScheme(url: String): Boolean {
    return runCatching { URI(url).scheme.equals("http", ignoreCase = true) }.getOrDefault(false)
}

fun isLoopbackHttpUrl(url: String): Boolean {
    if (!isHttpScheme(url)) return false
    val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
    return host == "127.0.0.1" || host == "localhost" || host == "10.0.2.2" || host == "::1" || host == "[::1]"
}

fun isBlockedCleartextUrl(url: String): Boolean {
    return isHttpScheme(url) && !isLoopbackHttpUrl(url)
}

fun errorCodeToErrorMessage(errorCode: Int, description: String): ErrorMappingResult {
    return when (errorCode) {
        401, 403 -> ErrorMappingResult("登录已过期", true)
        else -> ErrorMappingResult("加载失败 (HTTP $errorCode: $description)", false)
    }
}

fun webViewInternalErrorToReason(description: String): String {
    return "页面加载失败：$description"
}

internal fun shouldReloadWebView(previousKey: Long, currentKey: Long): Boolean {
    return currentKey != previousKey
}

fun shouldSurfaceSslError(mainFrameUrl: String?, failedUrl: String?): Boolean {
    if (mainFrameUrl.isNullOrBlank() || failedUrl.isNullOrBlank()) return true
    return mainFrameUrl == failedUrl
}

fun safeUrlForLogging(url: String?): String {
    if (url == null) return "<unknown>"
    val origin = extractOrigin(url)
    if (origin != null) {
        return origin + extractPath(url)
    }
    val scheme = runCatching { URI(url).scheme }.getOrNull()
    return if (scheme != null) "$scheme:" else "<unknown>"
}

internal fun matchesTrustedRoute(url: String, serverUrl: String, route: String): Boolean {
    val endpoints = runCatching { PimServerEndpoints.from(serverUrl) }.getOrNull() ?: return false
    val urlOrigin = extractOrigin(url) ?: return false
    if (urlOrigin != endpoints.trustedOrigin) return false
    val expectedPath = extractPath(buildPimWebUrl(serverUrl, route))
    return extractPath(url) == expectedPath
}

fun resolveTracksEmbedUrl(candidate: String?, serverUrl: String): String {
    if (candidate != null && matchesTrustedRoute(candidate, serverUrl, "/embed/android/tracks")) {
        return candidate
    }
    return buildPimWebUrl(serverUrl, "/embed/android/tracks")
}

fun buildPimWebUrl(serverUrl: String, route: String): String {
    val normalizedRoute = route.trim().ifBlank { "/today" }.let { value ->
        if (value.startsWith('/')) value else "/$value"
    }
    val endpoints = runCatching { PimServerEndpoints.from(serverUrl) }.getOrNull()
    if (endpoints != null) {
        val resolved = endpoints.webOrigin.resolve(normalizedRoute)
        if (resolved != null) {
            val base = when (resolved.encodedPath) {
                "/today", "/embed/android/today" -> endpoints.todayEmbedUrl
                "/tracks", "/embed/android/tracks" -> endpoints.tracksEmbedUrl
                else -> resolved
            }
            return base.newBuilder()
                .encodedQuery(resolved.encodedQuery)
                .fragment(resolved.fragment)
                .build()
                .toString()
        }
    }
    return serverUrl.trim().trimEnd('/') + normalizedRoute
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun PimWebViewScreen(
    route: String,
    modifier: Modifier = Modifier,
    serverUrl: String = ServerSettingsStore.DEFAULT_BASE_URL,
    bridge: AndroidWebMessageBridge? = null,
    reloadKey: Long = 0L,
    initialUrl: String? = null,
    onUrlChanged: ((String) -> Unit)? = null,
    okHttpClient: OkHttpClient? = null,
    authSessionStore: AuthSessionStore? = null,
    settingsStore: ServerSettingsStore? = null
) {
    val context = LocalContext.current
    val currentOnUrlChanged by rememberUpdatedState(onUrlChanged)
    val currentServerUrl by rememberUpdatedState(serverUrl)
    val currentRoute by rememberUpdatedState(route)
    /*
     * PW-07a §4：每个 WebView 一份代发器，用已有的 Hilt `@Singleton OkHttpClient`（已带
     * AuthInterceptor）、AuthSessionStore、ServerSettingsStore 派生。缺任一依赖时该 WebView
     * 不代发（shouldInterceptRequest 返回 null）——不得另装一个不带拦截器的新客户端。
     */
    val embedProxy = remember(okHttpClient, authSessionStore, settingsStore) {
        if (okHttpClient != null && authSessionStore != null && settingsStore != null) {
            NativeEmbedRequestProxy(okHttpClient, authSessionStore, settingsStore)
        } else {
            null
        }
    }
    val targetUrl = remember(serverUrl, route, initialUrl) {
        if (initialUrl != null && matchesTrustedRoute(initialUrl, serverUrl, route)) {
            initialUrl
        } else {
            buildPimWebUrl(serverUrl, route)
        }
    }
    val trustedOrigin = remember(serverUrl) {
        runCatching { PimServerEndpoints.from(serverUrl).trustedOrigin }.getOrNull()
    }
    val hostSessionEnabled = remember(targetUrl, trustedOrigin) {
        trustedOrigin != null && isHostSessionDocument(targetUrl, trustedOrigin)
    }
    val navigationAction = remember(targetUrl, trustedOrigin, hostSessionEnabled) {
        if (hostSessionEnabled) {
            PimWebNavigationAction.LoadInWebView
        } else {
            decidePimWebNavigation(targetUrl, trustedOrigin)
        }
    }
    val documentKey = remember(targetUrl) { webViewDocumentKey(targetUrl) }
    val webViewRef = remember { mutableStateOf<WebView?>(null) }
    var externalOpenError by remember(targetUrl) { mutableStateOf<String?>(null) }

    DisposableEffect(bridge, navigationAction, trustedOrigin, documentKey) {
        onDispose {
            webViewRef.value?.let { webView ->
                val lastUrl = webView.url?.takeIf { it.isNotEmpty() } ?: ""
                if (lastUrl.isNotEmpty() && matchesTrustedRoute(lastUrl, currentServerUrl, currentRoute)) {
                    currentOnUrlChanged?.invoke(lastUrl)
                }
                // PW-07a §10 销毁顺序：取消本 WebView 的 call 并关闭已交付流 → bridge.remove →
                // stopLoading → about:blank → destroy。
                embedProxy?.cancel()
                bridge?.remove(webView)
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            }
            webViewRef.value = null
        }
    }

    LaunchedEffect(targetUrl, navigationAction) {
        if (navigationAction == PimWebNavigationAction.OpenInSystemBrowser) {
            externalOpenError = openSystemBrowser(context, targetUrl)
        }
    }

    when (navigationAction) {
        PimWebNavigationAction.Block -> {
            val blockedCleartext = isBlockedCleartextUrl(targetUrl)
            PimWebViewMessage(
                modifier = modifier,
                title = if (blockedCleartext) "已阻止不安全连接" else "无法加载页面",
                reason = if (blockedCleartext) "已阻止明文 HTTP 连接，请使用 HTTPS 服务器地址。"
                else "服务器地址无效或不受支持。"
            )
            return
        }
        PimWebNavigationAction.OpenInSystemBrowser -> {
            PimWebViewMessage(
                modifier = modifier,
                title = if (externalOpenError == null) "已在系统浏览器中打开" else "无法打开页面",
                reason = externalOpenError ?: "此页面不在受信任的嵌入范围内。",
                actionLabel = "再次打开",
                onAction = { externalOpenError = openSystemBrowser(context, targetUrl) }
            )
            return
        }
        PimWebNavigationAction.LoadInWebView -> Unit
    }

    var state by remember(documentKey) { mutableStateOf<PimWebViewState>(PimWebViewState.Loading) }

    val previousReloadKey = remember(documentKey) { mutableStateOf(reloadKey) }
    LaunchedEffect(reloadKey) {
        if (shouldReloadWebView(previousReloadKey.value, reloadKey)) {
            val webView = webViewRef.value
            if (webView != null) {
                state = PimWebViewState.Loading
                // PW-07a §3：reloadKey 变化时先取消该 WebView 的在飞 call，再把快照代次加一。
                embedProxy?.onDocumentReloaded()
                webView.reload()
            }
        }
        previousReloadKey.value = reloadKey
    }

    val secureBridgeAvailable = remember(bridge, serverUrl, hostSessionEnabled) {
        bridge == null || runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
                (!hostSessionEnabled ||
                    WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
        }.getOrDefault(false)
    }
    var bridgeInstallFailed by remember(bridge, serverUrl) { mutableStateOf(false) }

    if (!secureBridgeAvailable || bridgeInstallFailed) {
        PimWebViewMessage(
            modifier = modifier,
            title = "无法安全加载页面",
            reason = "当前系统 WebView 不支持安全嵌入，请更新 Android System WebView。"
        )
        return
    }
    var httpWarningVisible by remember(documentKey) { mutableStateOf(isHttpScheme(targetUrl)) }

    Column(modifier = modifier) {
        if (httpWarningVisible) {
            PimStatusBanner(
                text = "连接未加密，数据可能被第三方查看",
                tone = PimStatusTone.Warning
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            key(bridge, trustedOrigin, documentKey) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { webContext ->
                        WebView(webContext).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.databaseEnabled = true
                            webViewClient = createPimWebViewClient(
                                trustedOrigin = trustedOrigin,
                                openExternal = { url -> openSystemBrowser(context, url) },
                                onLoading = { url ->
                                    state = PimWebViewState.Loading
                                    httpWarningVisible = isHttpScheme(url)
                                },
                                onContent = { url ->
                                    state = PimWebViewState.Content(url)
                                    if (matchesTrustedRoute(url, currentServerUrl, currentRoute)) {
                                        currentOnUrlChanged?.invoke(url)
                                    }
                                },
                                onError = { error -> state = error },
                                onHistoryUrlChanged = { url ->
                                    if (matchesTrustedRoute(url, currentServerUrl, currentRoute)) {
                                        currentOnUrlChanged?.invoke(url)
                                    }
                                },
                                embedProxy = embedProxy,
                                allowHostSessionDocuments = hostSessionEnabled,
                            )
                            webViewRef.value = this
                            val bridgeInstalled = bridge == null || bridge.install(this)
                            val hostChannelInstalled = bridge == null ||
                                !hostSessionEnabled ||
                                (trustedOrigin != null && installPimHostSession(this, trustedOrigin))
                            val ready = bridgeInstalled && hostChannelInstalled
                            bridgeInstallFailed = !ready
                            if (ready) {
                                loadPimWebDocument(this, targetUrl, embedProxy)
                            } else {
                                webViewRef.value = null
                                destroy()
                            }
                        }
                    },
                    update = { }
                )
            }

            when (val current = state) {
                PimWebViewState.Loading -> PimWebViewLoadingOverlay()
                is PimWebViewState.Error -> PimWebViewErrorOverlay(
                    error = current,
                    onRetry = {
                        state = PimWebViewState.Loading
                        webViewRef.value?.let { webView ->
                            loadPimWebDocument(webView, targetUrl, embedProxy)
                        }
                    }
                )
                is PimWebViewState.Content -> Unit
            }
        }
    }
}

/**
 * The reviewed Web host-session protocol is exposed through `chrome.webview`.
 * Android has no such object, so a document-start shim publishes the fixed
 * host marker and adapts the existing `pimAndroid` message listener. Tokens
 * never enter this script.
 */
internal const val HOST_SESSION_BOOTSTRAP_SCRIPT = """
(function () {
  window.__PIM_HOST_CHANNEL__ = { v: 1, product: "pim-host-windows" };
  var listeners = [];
  function dispatch(data) {
    var snapshot = listeners.slice();
    for (var i = 0; i < snapshot.length; i++) {
      try { snapshot[i]({ data: data }); } catch (error) {}
    }
  }
  function install(bridge) {
    if (bridge.__pimHostChannelInstalled) return;
    bridge.__pimHostChannelInstalled = true;
    bridge.onmessage = function (event) { dispatch(event && event.data); };
    window.chrome = window.chrome || {};
    if (!window.chrome.webview) {
      window.chrome.webview = {
        postMessage: function (message) { bridge.postMessage(String(message)); },
        addEventListener: function (type, handler) {
          if (type === "message" && typeof handler === "function" &&
              listeners.indexOf(handler) < 0) {
            listeners.push(handler);
          }
        },
        removeEventListener: function (type, handler) {
          if (type !== "message") return;
          var index = listeners.indexOf(handler);
          if (index >= 0) listeners.splice(index, 1);
        }
      };
    }
  }
  function attach() {
    var bridge = window.pimAndroid;
    if (bridge && typeof bridge.postMessage === "function") {
      install(bridge);
      return;
    }
    setTimeout(attach, 10);
  }
  attach();
})();
"""

internal fun installPimHostSession(webView: WebView, trustedOrigin: String): Boolean {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return false
    return try {
        WebViewCompat.addDocumentStartJavaScript(
            webView,
            HOST_SESSION_BOOTSTRAP_SCRIPT,
            setOf(trustedOrigin),
        )
        true
    } catch (_: Exception) {
        false
    }
}

/** Authorize a known document before `loadUrl` can schedule its first subresource. */
internal fun loadPimWebDocument(
    webView: WebView,
    url: String,
    embedProxy: NativeEmbedRequestProxy?
) {
    embedProxy?.authorizeMainDocument(url)
    webView.loadUrl(url)
}

/*
 * PW-07a 实施（唯一规格 remediation/native-embed/reviewed-spec.md §4、§10）：
 * - `createPimWebViewClient` 从 `private` 提为 `internal` 并接收每个 WebView 一份的
 *   `embedProxy`（`review-policy.md` §7 允许的接缝）；
 * - `shouldInterceptRequest` 只做三件事：把请求交给允许表 + 代发器、把结果转成
 *   `WebResourceResponse`、返回 null 表示不拦截。**不做任何 View 调用**，日志只有
 *   固定原因码 + origin/path（在代发器里）。
 */
internal fun createPimWebViewClient(
    trustedOrigin: String?,
    openExternal: (String) -> String?,
    onLoading: (String) -> Unit,
    onContent: (String) -> Unit,
    onError: (PimWebViewState.Error) -> Unit,
    onHistoryUrlChanged: ((String) -> Unit)? = null,
    embedProxy: NativeEmbedRequestProxy? = null,
    allowHostSessionDocuments: Boolean = false,
): WebViewClient {
    return object : WebViewClient() {
        private val TAG = "PimWebView"
        private var mainFrameError = false
        private var currentMainFrameUrl: String? = null

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            onHistoryUrlChanged?.invoke(url.orEmpty())
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            mainFrameError = false
            currentMainFrameUrl = if (url.isNullOrEmpty()) null else url
            // Validate the final URL again after redirects. Interception threads only read it.
            embedProxy?.authorizeMainDocument(url)
            onLoading(url.orEmpty())
        }

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            val proxy = embedProxy ?: return null
            if (request == null) return null
            val url = request.url?.toString() ?: return null
            val headers = request.requestHeaders
                ?.mapValues { (_, value) -> listOf(value) }
                .orEmpty()
            val pageResponse = try {
                proxy.proxyRequest(
                    rawUrl = url,
                    method = request.method ?: "GET",
                    isForMainFrame = request.isForMainFrame,
                    pageRequestHeaders = headers
                )
            } catch (_: Exception) {
                // 绝不把异常消息写进 logcat（可能含 URL/令牌）；代发器内部已按固定原因码记录。
                Log.w(TAG, "embed-proxy dispatch_failed")
                null
            } ?: return null
            return pageResponse.toWebResourceResponse()
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (!mainFrameError) onContent(url.orEmpty())
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            if (request?.isForMainFrame != true) {
                Log.w(TAG, "SubresourceError ${safeUrlForLogging(request?.url?.toString())} ${error?.errorCode} ${error?.description}")
                return
            }
            mainFrameError = true
            onError(
                PimWebViewState.Error(
                    webViewInternalErrorToReason(error?.description?.toString() ?: "未知错误")
                )
            )
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?
        ) {
            if (request?.isForMainFrame != true) {
                Log.w(TAG, "SubresourceHttpError ${safeUrlForLogging(request?.url?.toString())} ${errorResponse?.statusCode} ${errorResponse?.reasonPhrase}")
                return
            }
            mainFrameError = true
            val code = errorResponse?.statusCode ?: 0
            val mapped = errorCodeToErrorMessage(
                code,
                errorResponse?.reasonPhrase ?: "HTTP $code"
            )
            onError(PimWebViewState.Error(mapped.reason, mapped.isLoginExpired))
        }

        override fun onReceivedSslError(
            view: WebView?,
            handler: SslErrorHandler?,
            error: SslError?
        ) {
            handler?.cancel()
            val failedUrl = error?.url
            if (!shouldSurfaceSslError(currentMainFrameUrl, failedUrl)) {
                Log.w(TAG, "SslWarning ${safeUrlForLogging(failedUrl)} ${error?.primaryError}")
                return
            }
            mainFrameError = true
            val reason = when (error?.primaryError) {
                SslError.SSL_EXPIRED -> "SSL 证书已过期"
                SslError.SSL_NOTYETVALID -> "SSL 证书尚未生效"
                SslError.SSL_UNTRUSTED -> "SSL 证书不受信任"
                SslError.SSL_IDMISMATCH -> "SSL 证书域名不匹配"
                SslError.SSL_DATE_INVALID -> "SSL 证书日期无效"
                else -> "SSL 连接失败"
            }
            onError(PimWebViewState.Error(reason))
        }

        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?
        ): Boolean {
            if (request?.isForMainFrame != true) return false
            val url = request.url.toString()
            val action = if (allowHostSessionDocuments && trustedOrigin != null &&
                isHostSessionDocument(url, trustedOrigin)
            ) {
                PimWebNavigationAction.LoadInWebView
            } else {
                decidePimWebNavigation(url, trustedOrigin)
            }
            return when (action) {
                PimWebNavigationAction.LoadInWebView -> {
                    embedProxy?.authorizeMainDocument(url)
                    false
                }
                PimWebNavigationAction.OpenInSystemBrowser -> {
                    openExternal(url)?.let { reason ->
                        onError(PimWebViewState.Error("无法打开外部页面：$reason"))
                    }
                    true
                }
                PimWebNavigationAction.Block -> {
                    onError(PimWebViewState.Error("已阻止不受信任的页面导航。"))
                    true
                }
            }
        }
    }
}

/**
 * PW-07a §6：只使用六参构造。`data` 是 `ByteArrayInputStream` 或 §5.3 的扫描流。
 * 头表由 §5.1 剥离后的 `Map<String, List<String>>` 合成（同名多值按 HTTP 语义合并），
 * 已被丢弃的头不会因为合并而回来。
 */
private fun EmbedProxyResponse.toWebResourceResponse(): WebResourceResponse {
    val flattened = LinkedHashMap<String, String>()
    for ((name, values) in headers) {
        flattened[name] = values.joinToString(", ")
    }
    return WebResourceResponse(
        mimeType,
        "UTF-8",
        statusCode,
        reasonPhrase,
        flattened,
        body
    )
}

private fun openSystemBrowser(context: Context, url: String): String? {    val exception = runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }.exceptionOrNull() ?: return null
    return exception.message ?: "系统浏览器不可用"
}

@Composable
private fun PimWebViewLoadingOverlay() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text("加载中...", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun PimWebViewErrorOverlay(
    error: PimWebViewState.Error,
    onRetry: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.96f))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = if (error.isLoginExpired) "登录已过期" else "页面加载失败",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = error.reason,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        PimButton(onClick = onRetry) {
            Icon(Icons.Filled.Refresh, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text("重试")
        }
    }
}

@Composable
private fun PimWebViewMessage(
    modifier: Modifier,
    title: String,
    reason: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = reason,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(16.dp))
            PimButton(onClick = onAction) {
                Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(actionLabel)
            }
        }
    }
}
