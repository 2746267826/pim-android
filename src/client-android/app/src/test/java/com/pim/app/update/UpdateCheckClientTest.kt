package com.pim.app.update

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class UpdateCheckClientTest {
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
    fun anonymousContractLookupUsesTheRootEndpointWithoutAuthorization() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "androidVersion": "26.11.1201",
                      "androidUrl": "https://github.com/2746267826/pim-android/releases/download/android-v26.11.1201/pim-android-v26.11.1201.apk",
                      "checkedAt": "2026-11-29T00:00:00Z",
                      "error": null
                    }
                    """.trimIndent()
                ),
        )

        val response = fetchClientLatest(
            client = OkHttpClient(),
            json = Json { ignoreUnknownKeys = true },
            configuredApiUrl = server.url("/api/v1").toString(),
        )

        assertEquals("26.11.1201", response.androidVersion)
        assertNull(response.error)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/client/shell/latest", request.path)
        assertNull(request.getHeader("Authorization"))
    }

    @Test
    fun httpFailureIsReportedInsteadOfBecomingAReleaseResult() {
        server.enqueue(MockResponse().setResponseCode(503))
        val failure = assertThrows(java.io.IOException::class.java) {
            runBlocking {
                fetchClientLatest(
                    client = OkHttpClient(),
                    json = Json { ignoreUnknownKeys = true },
                    configuredApiUrl = server.url("/api/v1").toString(),
                )
            }
        }
        assertTrue(failure.message.orEmpty().contains("503"))
    }
}
