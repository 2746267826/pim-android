package com.pim.app.files

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.request.ImageRequest
import com.pim.app.ui.theme.PimMotionSettings
import com.pim.core.auth.TokenManager
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerBindingSnapshot
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.StateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * Authenticated image access for note body photos. The URL is obtained from the existing PIM
 * files endpoint, then Coil uses the shared authenticated OkHttp client to fetch it.
 */
@Singleton
internal class PimBodyPhotoLoader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val filesRepository: FilesRepository,
    private val httpClient: OkHttpClient,
    private val sessions: TokenManager,
    private val settings: ServerSettingsStore,
) : PimBodyPhotoSource {
    override val sessionIdentityChanges: StateFlow<Long> get() = sessions.sessionIdentityChanges
    override val serverBindingChanges: StateFlow<ServerBindingSnapshot?> get() = settings.serverBindingChanges

    override val imageLoader: ImageLoader by lazy {
        ImageLoader.Builder(context.applicationContext)
            .callFactory(httpClient)
            .diskCache {
                DiskCache.Builder()
                    .directory(File(context.cacheDir, BODY_PHOTO_CACHE_DIRECTORY))
                    .maxSizeBytes(MAX_CACHE_BYTES)
                    .build()
            }
            .build()
    }

    override fun cacheIdentity(
        contentIdentity: String,
        displayPurpose: String,
    ): PimBodyPhotoCacheIdentity {
        require(contentIdentity.isNotBlank())
        require(displayPurpose.isNotBlank())
        val session = sessions.snapshot()
        return PimBodyPhotoCacheIdentity(
            environment = session.serverIdentity ?: settings.getServerBinding()?.identity ?: UNBOUND_ENVIRONMENT,
            account = session.ownerId ?: session.sessionIdentity ?: UNBOUND_ACCOUNT,
            contentIdentity = contentIdentity,
            displayPurpose = displayPurpose,
        )
    }

    override suspend fun resolveRemoteUrl(
        fileId: String,
        expectedIdentity: PimBodyPhotoCacheIdentity,
    ): String {
        require(fileId.isNotBlank())
        check(cacheIdentity(expectedIdentity.contentIdentity, expectedIdentity.displayPurpose) == expectedIdentity) {
            "图片所属账号或服务器已变化"
        }
        val trustedOrigin = PimServerEndpoints.normalizeTrustedOrigin(expectedIdentity.environment)
        val url = resolveImageUrl(filesRepository.loader().downloadUrl(fileId), trustedOrigin)
        require(url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty()) {
            "图片下载链接不能包含凭据"
        }
        check(cacheIdentity(expectedIdentity.contentIdentity, expectedIdentity.displayPurpose) == expectedIdentity) {
            "图片所属账号或服务器已变化"
        }
        return url.toString()
    }

    override fun request(
        context: Context,
        source: Any,
        identity: PimBodyPhotoCacheIdentity,
        motion: PimMotionSettings,
    ): ImageRequest = ImageRequest.Builder(context)
        .data(source)
        .memoryCacheKey(identity.cacheKey())
        .diskCacheKey(identity.cacheKey())
        .apply {
            if (motion.enabled) crossfade(motion.panelDurationMillis) else crossfade(false)
        }
        .build()

    companion object {
        private const val BODY_PHOTO_CACHE_DIRECTORY = "pim-body-photos"
        private const val MAX_CACHE_BYTES = 64L * 1024L * 1024L
        private const val UNBOUND_ENVIRONMENT = "unbound-environment"
        private const val UNBOUND_ACCOUNT = "unbound-account"
        const val NOTE_BODY_DISPLAY_PURPOSE = "note-body-photo"

        internal fun cacheKey(identity: PimBodyPhotoCacheIdentity): String {
            val input = listOf(
                identity.environment,
                identity.account,
                identity.contentIdentity,
                identity.displayPurpose,
            ).joinToString("\u0000")
            return sha256(input)
        }

        internal fun resolveImageUrl(rawUrl: String, trustedOrigin: String): okhttp3.HttpUrl {
            val origin = PimServerEndpoints.normalizeTrustedOrigin(trustedOrigin)
            val base = PimServerEndpoints.rootUrlForTrustedOrigin(origin)
            val trimmed = rawUrl.trim()
            require(trimmed.isNotBlank()) { "图片下载链接为空" }
            val url = trimmed.toHttpUrlOrNull() ?: base.resolve(trimmed)
                ?: throw IllegalArgumentException("图片下载链接无效")
            require(url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty()) {
                "图片下载链接不能包含凭据"
            }
            require(url.scheme == "https" ||
                (url.scheme == "http" && PimServerEndpoints.trustedOriginOf(url) == origin)) {
                "图片下载链接协议或来源无效"
            }
            return url
        }

        private fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}

/** Authenticated photo-loading contract consumed by the note editor and focused UI tests. */
internal interface PimBodyPhotoSource {
    val imageLoader: ImageLoader
    val sessionIdentityChanges: StateFlow<Long>
    val serverBindingChanges: StateFlow<ServerBindingSnapshot?>

    fun cacheIdentity(
        contentIdentity: String,
        displayPurpose: String = PimBodyPhotoLoader.NOTE_BODY_DISPLAY_PURPOSE,
    ): PimBodyPhotoCacheIdentity

    suspend fun resolveRemoteUrl(
        fileId: String,
        expectedIdentity: PimBodyPhotoCacheIdentity,
    ): String

    fun request(
        context: Context,
        source: Any,
        identity: PimBodyPhotoCacheIdentity,
        motion: PimMotionSettings,
    ): ImageRequest
}

internal data class PimBodyPhotoCacheIdentity(
    val environment: String,
    val account: String,
    val contentIdentity: String,
    val displayPurpose: String,
) {
    init {
        require(environment.isNotBlank())
        require(account.isNotBlank())
        require(contentIdentity.isNotBlank())
        require(displayPurpose.isNotBlank())
    }

    fun cacheKey(): String = PimBodyPhotoLoader.cacheKey(this)
}
