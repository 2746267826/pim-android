package com.pim.core.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * pim-api@20edae19 predates the published native-note list contract and may serialize an
 * unknown edit clock as `lastModifiedAt: null`, while the generated DTO requires a string.
 * The app does not use that field; fill it from the item's `createdAt`, matching the fallback
 * of the newer API, so the authorized list path remains readable on that fixed server.
 * Only the exact GET list path is touched.
 */
internal class NativeNoteListClockCompatInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (request.method != "GET" || request.url.encodedPath != "/api/v1/native-notes") return response
        val body = response.body ?: return response
        val bytes = body.bytes()
        val patched = runCatching { patch(bytes) }.getOrNull()
        return response.newBuilder()
            .body((patched ?: bytes).toResponseBody(body.contentType()))
            .removeHeader("Content-Length")
            .build()
    }

    private fun patch(bytes: ByteArray): ByteArray {
        val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        val data = root["data"]?.jsonObject ?: return bytes
        val items = data["items"] as? JsonArray ?: return bytes
        var changed = false
        val patchedItems = items.map { element ->
            val item = element.jsonObject
            if (item["lastModifiedAt"] is JsonNull) {
                val createdAt = item["createdAt"] ?: return@map element
                changed = true
                JsonObject(item + ("lastModifiedAt" to createdAt))
            } else item
        }
        if (!changed) return bytes
        val patchedRoot = JsonObject(
            root + ("data" to JsonObject(data + ("items" to JsonArray(patchedItems))))
        )
        return Json.encodeToString(JsonObject.serializer(), patchedRoot).toByteArray(Charsets.UTF_8)
    }
}
