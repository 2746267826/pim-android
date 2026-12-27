package com.pim.core.network

import com.pim.core.auth.AuthSessionStore
import com.pim.core.auth.validOwnerId
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSessionCommitResult
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

/** Local transport tag only. It is neither a remote DTO nor exported material, and contains no tokens. */
data class BoundUploadSession(val serverIdentity: String, val ownerId: String) {
    init {
        require(PimServerEndpoints.normalizeTrustedOrigin(serverIdentity) == serverIdentity)
        require(validOwnerId(ownerId))
    }
}

internal enum class BoundUploadRoute {
    NativeNotes,
    RecycleBin,
    MobileUsage,
    NativeWorkbench,
    NotificationAction,
    NoteSearch;

    fun permits(request: Request): Boolean = when (this) {
        NativeNotes -> {
            val path = request.url.encodedPath
            (request.method == "GET" && path == "/api/v1/native-notes") ||
                path.startsWith("/api/v1/native-notes/")
        }
        RecycleBin -> {
            val path = request.url.encodedPath
            (request.method == "GET" && path == "/api/v1/recycle-bin") ||
                (request.method == "POST" && path in setOf(
                    "/api/v1/recycle-bin/restore",
                    "/api/v1/recycle-bin/purge",
                ))
        }
        MobileUsage -> request.method == "POST" &&
            request.url.encodedPath == "/api/v1/mobile/usage/events"
        NotificationAction -> request.method == "POST" && request.url.query == null &&
            Regex("^/api/v1/endpoints/[^/]+/notification-actions$").matches(request.url.encodedPath)
        NoteSearch -> request.method == "GET" && request.url.encodedPath == "/api/v1/search"
        NativeWorkbench -> {
            val path = request.url.encodedPath
            path == "/api/v1/status" ||
                path == "/api/v1/mobile/summary" ||
                (request.method == "GET" && path == "/api/v1/mobile/timeline") ||
                path.startsWith("/api/v1/calendar/") ||
                path.startsWith("/api/v1/mobile/devices/") ||
                (request.method == "GET" && path == "/api/v1/mobile/location/history") ||
                (request.method == "GET" && path == "/api/v1/mobile/location/analytics/overview") ||
                (request.method == "GET" && path == "/api/v1/mobile/location/analytics/tracks") ||
                (request.method == "GET" &&
                    Regex("^/api/v1/mobile/location/analytics/segments/[^/]+/points$")
                        .matches(path)) ||
                path.startsWith("/api/v1/pc/categories") ||
                path.startsWith("/api/v1/pc/app-knowledge/") ||
                request.method == "GET" && (
                    path == "/api/v1/pc/detail" ||
                        path == "/api/v1/pc/browser-tt/summary" ||
                        path == "/api/v1/pc/browser-tt/daily" ||
                        path == "/api/v1/pc/browser-tt/timeline"
                    ) ||
                path.startsWith("/api/v1/quick-notes")
        }
    }
}

/** Local request metadata: the exact route family is part of the transport binding, not a caller option. */
internal data class BoundUploadRequestTag(
    val binding: BoundUploadSession,
    val route: BoundUploadRoute,
    val identityGeneration: Long? = null,
    val sessionIdentity: String? = null
)

class UploadSessionChangedException : IOException("上传绑定的账号或服务器已变化，请登录原账号后明确继续；本地数据保留")

internal class BoundUploadTagInterceptor @JvmOverloads constructor(
    binding: BoundUploadSession,
    route: BoundUploadRoute,
    identityGeneration: Long? = null,
    sessionIdentity: String? = null
) : Interceptor {
    private val tag = BoundUploadRequestTag(binding, route, identityGeneration, sessionIdentity)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val builder = request.newBuilder().tag(BoundUploadRequestTag::class.java, tag)
        val body = request.body
        val requestCannotBeReplayed = tag.route == BoundUploadRoute.NotificationAction ||
            (tag.route == BoundUploadRoute.NativeNotes &&
                request.method == "POST" &&
                request.url.encodedPath == "/api/v1/native-notes/bulk/execute")
        if (requestCannotBeReplayed && body != null) {
            // These operations carry no client-side retry protocol. Even an HTTP follow-up
            // must not replay the delivery after the server may have received it.
            builder.method(request.method, object : RequestBody() {
                override fun isOneShot() = true
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
            })
        }
        return chain.proceed(builder.build())
    }
}

internal fun interface BoundSessionCommitGate {
    fun commitIfCurrentServer(
        expectedServerIdentity: String,
        buildRequest: () -> Boolean
    ): ServerSessionCommitResult
}

internal fun authorizedUploadRequest(
    request: Request,
    tagged: BoundUploadRequestTag,
    sessions: AuthSessionStore,
    commitBoundSession: BoundSessionCommitGate
): Pair<Request, String> {
    val binding = tagged.binding
    if (PimServerEndpoints.trustedOriginOf(request.url) != binding.serverIdentity ||
        !tagged.route.permits(request)
    ) {
        throw UploadSessionChangedException()
    }
    var prepared: Pair<Request, String>? = null
    fun prepareHeaders(): Boolean {
        val snapshot = sessions.snapshot()
        val token = snapshot.tokens?.accessToken?.takeIf(String::isNotBlank)
        if (snapshot.serverIdentity != binding.serverIdentity || snapshot.ownerId != binding.ownerId || token == null) return false
        prepared = request.newBuilder()
            .removeHeader("Authorization")
            .header("Authorization", "Bearer $token")
            .build() to token
        return true
    }
    // Same lock order as login/server changes: settings -> session. Only hold the locks
    // while preparing headers, never during network I/O or token refresh.
    val result = commitBoundSession.commitIfCurrentServer(binding.serverIdentity) {
        val sessionIdentity = tagged.sessionIdentity
        val generation = tagged.identityGeneration
        when {
            sessionIdentity != null -> sessions.runIfSessionIdentity(sessionIdentity, ::prepareHeaders)
            generation != null -> sessions.runIfIdentityGeneration(generation, ::prepareHeaders)
            else -> prepareHeaders()
        }
    }
    if (result != ServerSessionCommitResult.Committed) throw UploadSessionChangedException()
    return prepared ?: throw UploadSessionChangedException()
}
