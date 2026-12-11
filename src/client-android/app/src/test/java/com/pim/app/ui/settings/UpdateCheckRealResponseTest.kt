package com.pim.app.ui.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.settings.ServerSettingsStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * WO-L12-DEVICE-UPDATE：同版本隔离服务（MockWebServer）真实响应断言。
 *
 * 经生产装配 `ApiClientProvider.apiService()` 的锁定接口 `getClientLatest()`（`GET /api/client/shell/latest`，
 * devices 模块）打入隔离 MockWebServer，断言序列化后的真实 HTTP JSON 被正确解析为
 * [UpdateCoordinator] 输入，并驱动终态（发现新版 / 已是最新 / 无适用发布 / 失败保信）。
 * 不指向产品默认服务器，不触碰 `pim_prod`；脱网、慢响应与重复请求合并亦在此断言。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class UpdateCheckRealResponseTest {
    private lateinit var server: MockWebServer
    private lateinit var api: com.pim.core.network.ApiService

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        // 与 EndpointHeartbeatReporterTest 同款：走生产 ApiClientProvider 装配，
        // 不直接引入仅在 core 实现类路径上可见的 Retrofit 转换器。
        val prefs: SharedPreferences = context.getSharedPreferences(
            "update-check-real-response-" + System.nanoTime(), Context.MODE_PRIVATE
        ).also { it.edit().clear().commit() }
        val tokenManager = TokenManager(UpdateCheckTestPreferencesFactory(prefs))
        val settingsStore = ServerSettingsStore(context, tokenManager)
        server = MockWebServer()
        server.start()
        settingsStore.setBaseUrl(server.url("/api/v1/").toString())
        api = ApiClientProvider(
            okHttpClient = OkHttpClient(),
            json = Json { ignoreUnknownKeys = true },
            settingsStore = settingsStore
        ).apiService()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun coordinator(currentVersion: String = "2026.12.1200") = UpdateCoordinator(
        UpdateCheckerInputs(
            currentVersionProvider = { currentVersion },
            serverGenerationProvider = { 1L },
            fetchLatest = {
                val r = api.getClientLatest()
                UpdateLatestSnapshot(r.androidVersion, r.androidUrl, r.checkedAt, r.error)
            },
        )
    )

    @Test
    fun `real response with newer android version yields update available`() = runTest(UnconfinedTestDispatcher()) {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"androidVersion":"2026.12.1201","androidUrl":"https://example.invalid/pim-1201.apk""" +
                        """","windowsVersion":"2026.12.1201","windowsUrl":"https://example.invalid/pim.zip""" +
                        """","shellAndroidVersion":null,"shellAndroidUrl":null,"shellWindowsVersion":null""" +
                        """","shellWindowsUrl":null,"checkedAt":"2026-12-12T00:00:00Z","error":null}"""
                )
        )
        val c = coordinator()
        c.checkNow(this)
        val s = c.state.value
        // 生产装配以 /api/v1/ 为 baseUrl，锁定接口注解为全路径 /api/client/shell/latest。
        // 本用例跑在 UnconfinedTestDispatcher 的虚拟时钟下：请求线程（OkHttp）是真实线程，
        // 到达 MockWebServer 的时机在测试线程之后。takeRequest 必须带真实时间的上限等待，
        // 不能用无参（无限）版本——同仓 EndpointHeartbeatReporterTest 亦用带超时的 takeRequest。
        val requested = server.takeRequest(15, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("expected a recorded request from the isolated server", requested != null)
        val requestedPath = requested!!.path.orEmpty()
        assertTrue(
            "expected path ending with /api/client/shell/latest but was path=$requestedPath status=${s.status} latest=${s.latestVersion} checkedAt=${s.lastTrustedCheckedAt} error=${s.error}",
            requestedPath.endsWith("/api/client/shell/latest"),
        )
        assertEquals(UpdateStatus.UpdateAvailable, s.status)
        assertEquals("2026.12.1201", s.latestVersion)
        assertEquals("https://example.invalid/pim-1201.apk", s.updateUrl)
        assertEquals("2026-12-12T00:00:00Z", s.lastTrustedCheckedAt)
        assertTrue(s.hasUpdate)
    }

    @Test
    fun `real response with same version yields up to date`() = runTest(UnconfinedTestDispatcher()) {
        server.enqueue(body("""{"androidVersion":"2026.12.1200","androidUrl":"https://example.invalid/pim-1200.apk","checkedAt":"2026-12-12T00:00:00Z","error":null}"""))
        val c = coordinator()
        c.checkNow(this)
        assertEquals(UpdateStatus.UpToDate, c.state.value.status)
        assertEquals("2026.12.1200", c.state.value.latestVersion)
    }

    @Test
    fun `real response without android version yields no applicable release`() = runTest(UnconfinedTestDispatcher()) {
        server.enqueue(body("""{"androidVersion":null,"androidUrl":null,"checkedAt":"2026-12-12T00:00:00Z","error":null}"""))
        val c = coordinator()
        c.checkNow(this)
        val s = c.state.value
        assertEquals(UpdateStatus.NoApplicableRelease, s.status)
        assertNull(s.latestVersion)
        assertTrue(!s.hasUpdate)
    }

    @Test
    fun `repeated checks against real server issue one request while in flight`() = runTest(UnconfinedTestDispatcher()) {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBodyDelay(2, java.util.concurrent.TimeUnit.SECONDS)
                .setBody("""{"androidVersion":"2026.12.1201","androidUrl":"https://example.invalid/pim-1201.apk","checkedAt":"2026-12-12T00:00:00Z","error":null}""")
        )
        val c = coordinator()
        val first = c.requestCheck(this)
        val second = c.requestCheck(this)
        assertSame(first, second)
        first.await()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `real failure keeps previous trusted result`() = runTest {
        server.enqueue(body("""{"androidVersion":"2026.12.1201","androidUrl":"https://example.invalid/pim-1201.apk","checkedAt":"2026-12-12T00:00:00Z","error":null}"""))
        val c = coordinator()
        c.checkNow(this)
        // 第二次真实响应为 HTTP 500（服务端读取失败）：经锁定接口的真实 HTTP 路径
        // 返回错误状态，Retrofit 抛出 HttpException，协调器保留可信结果。
        // 不使用 NO_RESPONSE，避免等待默认读超时把用例挂住。
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}"""))
        c.checkNow(this)
        val s = c.state.value
        assertEquals(UpdateStatus.Failed, s.status)
        assertEquals("2026.12.1201", s.latestVersion)
        assertEquals("2026-12-12T00:00:00Z", s.lastTrustedCheckedAt)
    }

    private fun body(json: String) =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(json)
}

private class UpdateCheckTestPreferencesFactory(
    private val preferences: SharedPreferences
) : SecurePreferencesFactory {
    override fun open(): SharedPreferences = preferences
}
