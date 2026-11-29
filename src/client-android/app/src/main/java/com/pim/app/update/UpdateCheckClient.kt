package com.pim.app.update

import com.pim.app.di.AnonymousProbeClient
import com.pim.core.contract.ClientShellLatestResponse
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The release endpoint is anonymous in the committed contract. It deliberately uses the
 * anonymous OkHttp client, so an expired access token cannot block an update check and no
 * credentials are attached to this request.
 */
@Singleton
open class UpdateCheckClient @Inject constructor(
    @AnonymousProbeClient private val client: OkHttpClient,
    private val json: Json,
    private val serverSettings: ServerSettingsStore,
) {
    open suspend fun getLatest(): ClientShellLatestResponse =
        fetchClientLatest(client, json, serverSettings.getBaseUrl())
}

internal fun updateCheckUrl(configuredApiUrl: String): HttpUrl =
    PimServerEndpoints.from(configuredApiUrl)
        .webOrigin
        .resolve("/api/client/shell/latest")
        ?: error("更新检查地址无法解析")

internal suspend fun fetchClientLatest(
    client: OkHttpClient,
    json: Json,
    configuredApiUrl: String,
): ClientShellLatestResponse = withContext(Dispatchers.IO) {
    val request = Request.Builder()
        .url(updateCheckUrl(configuredApiUrl))
        .header("Accept", "application/json")
        .get()
        .build()
    client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) {
            throw IOException("更新检查请求失败（HTTP ${response.code}）")
        }
        val body = response.body?.string().orEmpty()
        if (body.isBlank()) throw IOException("更新检查响应为空")
        json.decodeFromString<ClientShellLatestResponse>(body)
    }
}
