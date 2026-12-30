package com.pim.app.ui.shell

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.pim.core.auth.AuthSessionStore
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class AndroidWebMessageBridge(
    private val serverSettingsStore: ServerSettingsStore,
    private val scope: CoroutineScope,
    private val nativeStateProvider: (() -> Map<String, Any?>)? = null,
    private val pageReportSink: ((Map<String, String?>) -> Unit)? = null,
    private val authSessionStore: AuthSessionStore? = null,
    private val authRefreshCoordinator: AuthRefreshCoordinator? = null,
    private val beforeLogout: (suspend () -> Unit)? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val hostHandshakeLock = Any()
    private var hostHandshake: HostHandshake? = null

    suspend fun handleMessage(
        rawJson: String,
        sourceOrigin: String,
        isMainFrame: Boolean
    ): String {
        if (!isMainFrame) {
            return errorJson(null, "invalid_request")
        }

        val root = try {
            json.parseToJsonElement(rawJson).jsonObject
        } catch (_: Exception) {
            return errorJson(null, "invalid_request")
        }

        val version = root["version"]?.asIntOrNull()
        val id = root["id"]?.asStringOrNull()
        val type = root["type"]?.asStringOrNull()
        val hostVersion = root["v"]?.asIntOrNull()

        if (root.keys.contains("v")) {
            val requestId = root.strictStringField("requestId")
            if (!validHostFrame(rawJson, root, type, hostVersion)) {
                return errorJson(requestId, "invalid_request")
            }
            val trustedOrigin = currentTrustedOrigin()
            if (trustedOrigin == null || sourceOrigin != trustedOrigin) {
                return errorJson(requestId, "server_mismatch")
            }
            return try {
                handleHostPageFrame(root, type, requestId, trustedOrigin)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                errorJson(requestId, "host_state_unavailable")
            }
        }

        if (version != PROTOCOL_VERSION || id.isNullOrBlank() || type.isNullOrBlank()) {
            return errorJson(id, "invalid_request")
        }

        val trustedOrigin = currentTrustedOrigin()
        if (trustedOrigin == null || sourceOrigin != trustedOrigin) {
            return errorJson(id, "server_mismatch")
        }

        return try {
            when (type) {
                /*
                 * PW-07a §7 令牌退役：类型保留，但在协议版本、id、type、主框架、origin
                 * 都通过之后固定回 auth_unavailable。不读令牌、不刷新、不 clear()，
                 * 回复与日志都不含 access/refresh 的字节。页面数据改由原生代发（§4）。
                 */
                "token.request", "token.refresh" -> errorJson(id, AUTH_UNAVAILABLE)
                "native.state.request" -> handleNativeStateRequest(id)
                "page.report" -> handlePageReport(id, root)
                else -> errorJson(id, "invalid_request")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            errorJson(id, when (type) {
                "token.request", "token.refresh" -> AUTH_UNAVAILABLE
                "native.state.request" -> "native_state_unavailable"
                "page.report" -> "page_report_failed"
                "page.ready" -> "host_state_unavailable"
                "page.refresh" -> "host_refresh_failed"
                "page.logout" -> "host_logout_failed"
                else -> "invalid_request"
            })
        }
    }

    /**
     * Host-session frames are a closed protocol: check the UTF-8 byte ceiling,
     * version, type and field set before any session, refresh or clear call.
     */
    private fun validHostFrame(
        rawJson: String,
        root: JsonObject,
        type: String?,
        version: Int?,
    ): Boolean {
        if (!root.strictVersionIsOne()) return false
        if (type == null || type !in HOST_PAGE_TYPES) return false
        if (rawJson.toByteArray(Charsets.UTF_8).size > HOST_FRAME_MAX_BYTES) return false
        val allowedFields = when (type) {
            "page.ready" -> HOST_READY_FIELDS
            "page.refresh", "page.logout" -> HOST_REQUEST_FIELDS
            else -> return false
        }
        return root.keys.all { it in allowedFields }
    }

    private suspend fun handleHostPageFrame(
        root: JsonObject,
        type: String?,
        requestId: String?,
        trustedOrigin: String,
    ): String {
        return when (type) {
            "page.ready" -> handlePageReady(root, requestId, trustedOrigin)
            "page.refresh" -> handlePageRefresh(requestId, trustedOrigin)
            "page.logout" -> handlePageLogout(requestId)
            else -> errorJson(requestId, "invalid_request")
        }
    }

    private fun handlePageReady(
        root: JsonObject,
        requestId: String?,
        trustedOrigin: String,
    ): String {
        if (requestId == null || !REQUEST_ID.matches(requestId)) {
            return errorJson(requestId, "invalid_request")
        }
        val clientNonce = root.strictStringField("clientNonce")
        if (clientNonce == null || !CLIENT_NONCE.matches(clientNonce)) {
            return errorJson(requestId, "invalid_request")
        }
        val handshakeId = UUID.randomUUID().toString()
        synchronized(hostHandshakeLock) {
            hostHandshake = HostHandshake(handshakeId)
        }
        return encode(
            buildJsonObject {
                put("v", HOST_PROTOCOL_VERSION)
                put("type", "host.state")
                put("requestId", requestId)
                put("clientNonce", clientNonce)
                put("handshakeId", handshakeId)
                put("product", HOST_PRODUCT)
                put("apiOrigin", trustedOrigin)
                put("authenticated", hasAuthenticatedSession(trustedOrigin))
            }
        )
    }

    private suspend fun handlePageRefresh(requestId: String?, trustedOrigin: String): String {
        if (requestId == null || !REQUEST_ID.matches(requestId)) {
            return errorJson(requestId, "invalid_request")
        }
        val store = authSessionStore
            ?: return refreshResult(requestId, ok = false, reason = "unauthenticated")
        val coordinator = authRefreshCoordinator
            ?: return refreshResult(requestId, ok = false, reason = "unauthenticated")
        val snapshot = store.snapshot()
        val accessToken = snapshot.tokens?.accessToken
        if (snapshot.serverIdentity != trustedOrigin || accessToken.isNullOrBlank()) {
            return refreshResult(requestId, ok = false, reason = "unauthenticated")
        }
        val refreshed = try {
            coordinator.refreshAfterUnauthorized(accessToken, trustedOrigin)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return refreshResult(requestId, ok = false, reason = "transient")
        }
        return refreshResult(
            requestId = requestId,
            ok = refreshed,
            reason = if (refreshed) null else "unauthenticated",
        )
    }

    private suspend fun handlePageLogout(requestId: String?): String {
        if (requestId == null || !REQUEST_ID.matches(requestId)) {
            return errorJson(requestId, "invalid_request")
        }
        val handshakeId = synchronized(hostHandshakeLock) { hostHandshake?.handshakeId }
            ?: return errorJson(requestId, "invalid_request")
        try {
            beforeLogout?.invoke()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A best-effort device-subscription revoke must not strand the user's local session.
        }
        val cleared = authSessionStore?.clear() ?: false
        if (!cleared) {
            return errorJson(requestId, "host_logout_failed")
        }
        return encode(
            buildJsonObject {
                put("v", HOST_PROTOCOL_VERSION)
                put("type", "host.session.ended")
                put("handshakeId", handshakeId)
                put("reason", "logout")
                put("requestId", requestId)
            }
        )
    }

    private fun refreshResult(requestId: String, ok: Boolean, reason: String?): String {
        return encode(
            buildJsonObject {
                put("v", HOST_PROTOCOL_VERSION)
                put("type", "host.refresh.result")
                put("requestId", requestId)
                put("ok", ok)
                if (!ok && reason != null) put("reason", reason)
            }
        )
    }

    private fun hasAuthenticatedSession(trustedOrigin: String): Boolean {
        val snapshot = authSessionStore?.snapshot() ?: return false
        val tokens = snapshot.tokens ?: return false
        return snapshot.serverIdentity == trustedOrigin &&
            tokens.accessToken.isNotBlank() &&
            tokens.refreshToken.isNotBlank()
    }

    private fun handleNativeStateRequest(id: String): String {
        val state = try {
            nativeStateProvider?.invoke() ?: emptyMap()
        } catch (_: Exception) {
            return errorJson(id, "native_state_unavailable")
        }
        return encode(
            buildJsonObject {
                put("version", 1)
                put("id", id)
                put("ok", true)
                putJsonObject("nativeState") {
                    state.forEach { (key, value) ->
                        if (key !in NATIVE_STATE_WHITELIST) return@forEach
                        when (value) {
                            null -> put(key, JsonNull)
                            is Boolean -> put(key, value)
                            is Int -> put(key, value)
                            is Long -> put(key, value)
                            is Double -> put(key, value)
                            is Float -> put(key, value)
                            is Number -> put(key, value.toInt())
                            is String -> put(key, value)
                            else -> Unit
                        }
                    }
                }
            }
        )
    }

    private fun handlePageReport(id: String, root: JsonObject): String {
        val reportObject = root["report"]?.let { element ->
            runCatching { element.jsonObject }.getOrNull()
        }
        val report = linkedMapOf<String, String?>()
        for (key in PAGE_REPORT_WHITELIST) {
            val element = reportObject?.get(key) ?: continue
            report[key] = when (element) {
                is JsonNull -> null
                is JsonPrimitive -> {
                    if (element.isString) {
                        element.content
                    } else {
                        element.contentOrNull ?: element.toString()
                    }
                }
                else -> continue
            }
        }
        pageReportSink?.invoke(report)
        return encode(
            buildJsonObject {
                put("version", 1)
                put("id", id)
                put("ok", true)
            }
        )
    }

    fun install(
        webView: WebView,
        isFeatureSupported: () -> Boolean = {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        },
        addListener: (WebView, String, Set<String>, WebViewCompat.WebMessageListener) -> Unit =
            { view, objectName, allowedOrigins, listener ->
                WebViewCompat.addWebMessageListener(view, objectName, allowedOrigins, listener)
            }
    ): Boolean {
        if (!isFeatureSupported()) {
            return false
        }

        val origin = currentTrustedOrigin() ?: return false
        val listener = WebViewCompat.WebMessageListener { _, message, sourceOrigin, isMainFrame, replyProxy ->
            val data = message.data ?: return@WebMessageListener
            scope.launch {
                val result = handleMessage(data, sourceOrigin.toString(), isMainFrame)
                // WebView may be destroyed before the async result is ready
                try {
                    replyProxy.postMessage(result)
                } catch (_: Exception) {
                    // The WebView may be destroyed while the async request is handled.
                }
            }
        }

        return try {
            addListener(webView, JS_OBJECT_NAME, setOf(origin), listener)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun remove(webView: WebView) {
        try {
            WebViewCompat.removeWebMessageListener(webView, JS_OBJECT_NAME)
        } catch (_: Throwable) {
            // Best-effort cleanup on destroy paths.
        }
    }

    private fun currentTrustedOrigin(): String? {
        return runCatching {
            PimServerEndpoints.from(serverSettingsStore.getBaseUrl()).trustedOrigin
        }.getOrNull()
    }

    private fun errorJson(id: String?, errorCode: String): String {
        return encode(
            buildJsonObject {
                put("version", 1)
                if (id != null) {
                    put("id", id)
                }
                put("ok", false)
                put("errorCode", errorCode)
            }
        )
    }

    private fun encode(obj: JsonObject): String {
        return json.encodeToString(JsonElement.serializer(), obj)
    }

    private fun JsonElement.asStringOrNull(): String? {
        return runCatching { jsonPrimitive.contentOrNull }.getOrNull()
    }

    private fun JsonElement.asIntOrNull(): Int? {
        return runCatching { jsonPrimitive.intOrNull }.getOrNull()
    }

    private fun JsonObject.strictStringField(name: String): String? {
        val element = this[name] as? JsonPrimitive ?: return null
        return if (element.isString) element.content else null
    }

    private fun JsonObject.strictVersionIsOne(): Boolean {
        val element = this["v"] as? JsonPrimitive ?: return false
        if (element.isString) return false
        val value = element.contentOrNull ?: return false
        return value == "1" || value == "1.0"
    }

    private data class HostHandshake(val handshakeId: String)

    companion object {
        private const val PROTOCOL_VERSION = 1
        private const val HOST_PROTOCOL_VERSION = 1
        private const val HOST_PRODUCT = "pim-host-windows"
        private const val HOST_FRAME_MAX_BYTES = 4096
        private val HOST_READY_FIELDS = setOf("v", "type", "requestId", "clientNonce")
        private val HOST_REQUEST_FIELDS = setOf("v", "type", "requestId")
        private val HOST_PAGE_TYPES = setOf("page.ready", "page.refresh", "page.logout")
        private val REQUEST_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val CLIENT_NONCE = Regex("^[A-Za-z0-9_-]{8,64}$")
        const val JS_OBJECT_NAME = "pimAndroid"

        /** PW-07a §7：token.request / token.refresh 的固定失败码。 */
        const val AUTH_UNAVAILABLE = "auth_unavailable"

        private val PAGE_REPORT_WHITELIST = listOf("hasServerData", "generatedAt", "error")
        private val NATIVE_STATE_WHITELIST = setOf(
            "collectionMode",
            "batteryOptimized",
            "triggerReason",
            "nextLocationAt",
            "pending",
            "uploading",
            "confirmed",
            "rejected",
            "lastSuccessAt",
            "nextAttemptAt"
        )
    }
}
