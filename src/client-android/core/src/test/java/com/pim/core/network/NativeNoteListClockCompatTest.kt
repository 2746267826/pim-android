package com.pim.core.network

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit

class NativeNoteListClockCompatTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun listReadbackFillsANullLastModifiedAtFromCreatedAtOnTheFixedOlderApi() {
        val createdAt = "2026-12-01T00:00:00Z"
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "code": 0,
                  "data": {
                    "items": [{
                      "audio": {"recordingCount": 0, "sampleRate": 16000, "totalDurationMilliseconds": 0, "totalSamples": 0},
                      "createdAt": "$createdAt",
                      "currentVersionId": "11111111-1111-4111-8111-111111111111",
                      "hasConflict": false,
                      "lastModifiedAt": null,
                      "noteId": "22222222-2222-4222-8222-222222222222",
                      "processing": {
                        "organizationState": "NotApplicable",
                        "state": "Completed",
                        "transcriptionState": "Succeeded",
                        "uploadCreatedAt": "$createdAt",
                        "uploadPhase": "Uploaded"
                      },
                      "title": "离线新篇"
                    }],
                    "offset": 0,
                    "total": 1
                  },
                  "message": "ok",
                  "timestamp": "$createdAt"
                }
                """.trimIndent()
            )
        )
        val json = Json { ignoreUnknownKeys = true }
        val client = OkHttpClient.Builder()
            .addInterceptor(NativeNoteListClockCompatInterceptor())
            .build()
        val api = Retrofit.Builder()
            .baseUrl(server.url("/api/v1/"))
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(ApiService::class.java)

        val page = runBlocking { api.listNativeNotes(0, 20) }

        assertEquals(0, page.code)
        val item = checkNotNull(page.data).items.single()
        assertEquals(createdAt, item.lastModifiedAt)
        assertEquals("离线新篇", item.title)
        assertEquals("/api/v1/native-notes?offset=0&limit=20", server.takeRequest().path)
    }
}
