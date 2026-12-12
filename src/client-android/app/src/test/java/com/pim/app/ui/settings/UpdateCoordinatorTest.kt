package com.pim.app.ui.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WO-L12-DEVICE-UPDATE 检查切片的纯逻辑验收（[UpdateCoordinator]）：
 * 手动检查重复请求合并、切换服务器丢弃迟到结果、失败保留上次可信结果、
 * 无适用发布与已是最新版区分。真实 HTTP 响应断言走 MockWebServer 用例；
 * 本类只替换 fetchLatest 输入，不经网络、不经产品默认服务器。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateCoordinatorTest {

    private class Harness(
        var serverGeneration: Long = 1L,
        var currentVersion: String = "2026.12.1200",
        var behavior: suspend () -> UpdateLatestSnapshot = {
            UpdateLatestSnapshot("2026.12.1201", "https://example.invalid/pim.apk", "2026-12-12T00:00:00Z", null)
        },
    ) {
        var fetchCount: Int = 0
        val coordinator = UpdateCoordinator(
            UpdateCheckerInputs(
                currentVersionProvider = { currentVersion },
                serverGenerationProvider = { serverGeneration },
                fetchLatest = { fetchCount++; behavior() },
            )
        )
    }

    @Test
    fun `repeated manual checks merge into one request`() = runTest(UnconfinedTestDispatcher()) {
        val gate = CompletableDeferred<UpdateLatestSnapshot>()
        val h = Harness(behavior = { gate.await() })
        val scope = this
        val first = h.coordinator.requestCheck(scope)
        val second = h.coordinator.requestCheck(scope)
        val third = h.coordinator.requestCheck(scope)
        assertSame("重复点击必须合并到同一请求", first, second)
        assertSame("重复点击必须合并到同一请求", first, third)
        assertEquals(1, h.fetchCount)
        assertTrue(h.coordinator.state.value.checking)

        gate.complete(
            UpdateLatestSnapshot("2026.12.1201", "https://example.invalid/pim.apk", "2026-12-12T00:00:00Z", null)
        )
        first.await()
        val s = h.coordinator.state.value
        assertEquals(1, h.fetchCount)
        assertEquals(UpdateStatus.UpdateAvailable, s.status)
        assertEquals("2026.12.1201", s.latestVersion)
        assertTrue(s.hasUpdate)
        assertFalse(s.checking)
    }

    @Test
    fun `late result after server switch is discarded`() = runTest(UnconfinedTestDispatcher()) {
        val gate = CompletableDeferred<UpdateLatestSnapshot>()
        val h = Harness(behavior = { gate.await() })
        val pending = h.coordinator.requestCheck(this)
        // 服务器在请求在飞期间切换：代次变化应使迟到结果被丢弃。
        h.serverGeneration = 2L
        gate.complete(
            UpdateLatestSnapshot("2026.12.9999", "https://example.invalid/stale.apk", "2026-12-12T00:00:00Z", null)
        )
        pending.await()
        val s = h.coordinator.state.value
        assertNull("旧服务器迟到结果不得写入当前状态", s.latestVersion)
        assertNull(s.updateUrl)
        assertFalse(s.hasUpdate)
        // Important 2 返修：迟到响应零状态改动。它不得收回任何 Checking——
        // 包括仍由本请求占用的 Checking（正式切服路径会先 reset 清空、再启动 B 请求，
        // B 的进度只能由 B 自己的响应收口）。故此处状态保持 Checking 直至下一次
        // 请求/reset 收口；这不是「永久卡检查中」回归，而是所有权规则的直接结果，
        // 正式入口的 reset→B 检查交错由 Settings 双服回归覆盖最终收口。
        assertTrue("迟到响应不得改动当前进度状态", s.checking)
        assertEquals(UpdateStatus.Checking, s.status)
    }

    @Test
    fun `reset for server change clears trusted result`() = runTest(UnconfinedTestDispatcher()) {
        val h = Harness()
        h.coordinator.checkNow(this)
        assertEquals("2026.12.1201", h.coordinator.state.value.latestVersion)
        h.coordinator.resetForServerChange()
        val s = h.coordinator.state.value
        assertNull(s.latestVersion)
        assertNull(s.updateUrl)
        assertNull(s.lastTrustedCheckedAt)
        assertFalse(s.hasUpdate)
        assertEquals(UpdateStatus.NotChecked, s.status)
    }

    @Test
    fun `failure keeps last trusted result and checkedAt`() = runTest(UnconfinedTestDispatcher()) {
        val h = Harness()
        h.coordinator.checkNow(this)
        assertEquals("2026-12-12T00:00:00Z", h.coordinator.state.value.lastTrustedCheckedAt)

        h.behavior = { throw IllegalStateException("网络不可用") }
        h.coordinator.checkNow(this)
        val afterThrow = h.coordinator.state.value
        assertEquals(UpdateStatus.Failed, afterThrow.status)
        assertEquals("网络不可用", afterThrow.error)
        assertEquals("2026.12.1201", afterThrow.latestVersion)
        assertEquals("https://example.invalid/pim.apk", afterThrow.updateUrl)
        assertEquals("2026-12-12T00:00:00Z", afterThrow.lastTrustedCheckedAt)
        assertTrue(afterThrow.hasUpdate)

        h.behavior = {
            UpdateLatestSnapshot(null, null, "2026-12-12T01:00:00Z", "上游读取失败")
        }
        h.coordinator.checkNow(this)
        val afterServerError = h.coordinator.state.value
        assertEquals(UpdateStatus.Failed, afterServerError.status)
        assertEquals("上游读取失败", afterServerError.error)
        assertEquals("2026.12.1201", afterServerError.latestVersion)
        assertEquals("2026-12-12T00:00:00Z", afterServerError.lastTrustedCheckedAt)
    }

    @Test
    fun `no applicable release is distinct from up to date`() = runTest(UnconfinedTestDispatcher()) {
        val h = Harness(behavior = {
            UpdateLatestSnapshot(null, null, "2026-12-12T00:00:00Z", null)
        })
        h.coordinator.checkNow(this)
        val none = h.coordinator.state.value
        assertEquals(UpdateStatus.NoApplicableRelease, none.status)
        assertNull(none.latestVersion)
        assertFalse(none.hasUpdate)
        assertEquals("2026-12-12T00:00:00Z", none.lastTrustedCheckedAt)

        h.behavior = {
            UpdateLatestSnapshot("2026.12.1200", "https://example.invalid/pim.apk", "2026-12-12T01:00:00Z", null)
        }
        h.coordinator.checkNow(this)
        val current = h.coordinator.state.value
        assertEquals(UpdateStatus.UpToDate, current.status)
        assertEquals("2026.12.1200", current.latestVersion)
        assertFalse(current.hasUpdate)
    }

    @Test
    fun `auto check window advances only after success`() = runTest(UnconfinedTestDispatcher()) {
        val h = Harness()
        assertTrue(h.coordinator.isAutoCheckDue(1_000L))
        h.coordinator.checkNow(this)
        val after = System.currentTimeMillis()
        assertFalse("成功后 24 小时内自动检查不重复触发", h.coordinator.isAutoCheckDue(after + 1000L))
        assertTrue(
            h.coordinator.isAutoCheckDue(after + UpdateCoordinator.AUTO_CHECK_WINDOW_MS),
        )

        // 失败不推进窗口：新协调器失败后仍到期，且下一次轮询为短重试间隔。
        val failing = Harness(behavior = { throw IllegalStateException("down") })
        failing.coordinator.checkNow(this)
        assertTrue(failing.coordinator.isAutoCheckDue(System.currentTimeMillis()))
        assertEquals(
            UpdateCoordinator.AUTO_RETRY_DELAY_MS,
            failing.coordinator.nextPollDelayMillis(System.currentTimeMillis()),
        )
    }

    @Test
    fun `cancellation propagates instead of being reported as failure`() = runTest(UnconfinedTestDispatcher()) {
        val h = Harness(behavior = { throw CancellationException("cancelled") })
        var cancelled = false
        try {
            h.coordinator.checkNow(this)
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(UpdateStatus.Checking, h.coordinator.state.value.status)
    }
}
