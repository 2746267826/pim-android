package com.pim.app.tracks

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.location.LocationPointPayload
import com.pim.app.location.LocationSnapshot
import com.pim.app.location.acquisition.AcquisitionPhase
import com.pim.app.location.acquisition.LocationAcquisitionCoordinator
import com.pim.app.location.acquisition.LocationAcquisitionEngine
import com.pim.app.location.acquisition.LocationAcquisitionOperations
import com.pim.app.location.acquisition.LocationAcquisitionRunner
import com.pim.app.location.acquisition.LocationEngineCompletion
import com.pim.app.location.acquisition.LocationEngineRequest
import com.pim.app.location.acquisition.LocationEngineResult
import com.pim.app.location.acquisition.LocationPrerequisiteChecker
import com.pim.app.location.acquisition.LocationPrerequisiteResult
import com.pim.app.location.acquisition.SessionStartResult
import com.pim.app.location.acquisition.TriggerType
import com.pim.app.location.acquisition.LocationUpdateEvent
import com.pim.app.location.acquisition.LocationUpdateRequest
import com.pim.app.location.acquisition.LocationUpdateSource
import com.pim.app.location.quality.AltitudeWaitCoordinator
import com.pim.app.location.quality.LocationQualityGate
import com.pim.app.location.quality.PendingAltitudeFix
import com.pim.app.location.quality.QualityAcceptedLocation
import com.pim.app.location.quality.QualityDecision
import com.pim.app.location.quality.RawLocationFix
import com.pim.app.location.passive.PassiveFix
import com.pim.app.location.passive.PassiveLocationProcessor
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.status.StatusDisplayText
import com.pim.app.ui.status.droppedReasonLabel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * P01 / WO-P01-LOCATION-QUALITY：定位质量门四维验收（Android 产品类，stable connected）。
 *
 * 入口是同一道质量门 [LocationQualityGate]（现有采集链：`LocationAcquisitionEngine`
 * 交付候选 -> 质量门判定 -> [LocationPointPayload] 入队负载）。每条样本只改变一个维度，
 * 其余维度保持合格，因此拒绝原因可逐项对账、互不混淆：
 *
 * - 合格样本：精度 < 30 米且海拔 present -> AcceptNow，并经负载编码读回；
 * - 精度：缺失 / >= 30 米 / 非有限 -> Drop，原因精确匹配；
 * - 海拔：缺失时 WaitForAltitude，在限时前不接受；限时到达后以空海拔 +
 *   `altitude-missing-timeout` 标记接受（产品既有语义，不是 Drop）；
 * - 陈旧（P01 扩位裁决）：质量门不新增陈旧年龄 Drop；陈旧边界由既有
 *   [LocationAcquisitionEngine] 会话开始时刻承担（开始前的候选不交付），
 *   本文件以引擎桩源断言该边界，并断言单凭年龄老不触发质量门 Drop；
 * - 不可信来源（P01 扩位裁决）：平台 mock 标记按
 *   `Location.isFromMockProvider -> Location.toSnapshot() -> LocationSnapshot.isMock
 *   -> RawLocationFix.isMock` 贯通，质量门以 `untrusted-location-source` Drop；
 *   禁止按 provider 字符串判定（provider=mock 但标记 false 必须接受，
 *   provider 看似正常但标记 true 必须拒绝）。被动源无平台标记时默认 false，
 *   被动 mock 标记经 [PassiveLocationProcessor] 以
 *   `passive-untrusted-location-source` 留痕（处理器入口口径）。
 * - 手动会话兜底（Critical 返修）：模拟点不得参与 bestFix 比较，唯一模拟点被
 *   质量门 Drop 后会话结束不得经 low-quality 兜底入队；可信低精度点仍兜底入队 1 条。
 *   `ForegroundLocationService` 的一条
 *   样本映射不在本单写位内、未贯通，登记为未完成路径（见 PR 正文）。
 *
 * 合成变异自检：放宽门槛、吞掉拒绝原因、忽略可信维度的替身决策必须被
 * 同一组断言辅助函数抓住，避免空断言。
 *
 * 本文件不依赖真实 GPS、权限或设备能力（全部合成样本 + 假时钟），可在无条件
 * stable connected 通道运行；不标注 RequiresDevice。
 */
@RunWith(AndroidJUnit4::class)
class P01AndroidLocationAcceptanceTest {

    private val gate = LocationQualityGate(
        altitudeWaitTimeoutMillis = ALTITUDE_WAIT_TIMEOUT_MILLIS
    )

    // ---- 合格样本：接受且可读回 ----

    @Test
    fun qualifiedSampleIsAcceptedImmediatelyAndPayloadReadsBack() {
        val fix = fix(
            horizontalAccuracyMeters = 12f,
            altitudeMeters = 12.5,
            provider = "gps",
            recordedAtMillis = BASE_TIME_MILLIS
        )

        val accepted = assertAcceptNow(
            decision = gate.evaluate(fix, nowMillis = BASE_TIME_MILLIS),
            expectedAltitudeMeters = 12.5
        )
        assertEquals(BASE_TIME_MILLIS, accepted.acceptedAtMillis)
        assertTrue(accepted.qualityFlags.isEmpty())
        assertEquals(fix, accepted.fix)

        val payload = JSONObject(
            LocationPointPayload.encode(
                accepted = accepted,
                source = "manual",
                submittedAtMillis = BASE_TIME_MILLIS + 1_000L
            )
        )
        assertEquals(31.230416, payload.getDouble("latitude"), 0.000001)
        assertEquals(121.473701, payload.getDouble("longitude"), 0.000001)
        assertEquals(12.0, payload.getDouble("horizontalAccuracyMeters"), 0.001)
        assertEquals("gps", payload.getString("provider"))
        assertEquals("manual", payload.getString("source"))
        assertEquals(12.5, payload.getDouble("altitudeMeters"), 0.001)
        assertEquals(BASE_TIME_MILLIS, payload.getLong("recordedAtUnixMs"))
        assertEquals(BASE_TIME_MILLIS + 1_000L, payload.getLong("submittedAtUnixMs"))
        assertEquals("PowerSavingNormal", payload.getString("policyMode"))
        assertEquals(0, payload.getJSONArray("qualityFlags").length())
    }

    // ---- 精度维度：拒绝原因精确且互不混淆 ----

    @Test
    fun accuracyBoundaryIsStrictlyBelowThirtyMeters() {
        assertEquals(30f, LocationQualityGate.MAX_ACCURACY_METERS_EXCLUSIVE, 0.0f)
        assertEquals("30", LocationQualityGate.displayThresholdMeters())

        assertAcceptNow(
            decision = gate.evaluate(
                fix(horizontalAccuracyMeters = 29.9f, altitudeMeters = 12.5),
                nowMillis = BASE_TIME_MILLIS
            ),
            expectedAltitudeMeters = 12.5
        )

        val reasons = listOf(
            expectDrop(
                decision = gate.evaluate(
                    fix(horizontalAccuracyMeters = 30.0f, altitudeMeters = 12.5),
                    nowMillis = BASE_TIME_MILLIS
                ),
                expectedReason = REASON_ACCURACY_TOO_LOW
            ).reason,
            expectDrop(
                decision = gate.evaluate(
                    fix(horizontalAccuracyMeters = null, altitudeMeters = 12.5),
                    nowMillis = BASE_TIME_MILLIS
                ),
                expectedReason = REASON_MISSING_ACCURACY
            ).reason,
            expectDrop(
                decision = gate.evaluate(
                    fix(horizontalAccuracyMeters = Float.NaN, altitudeMeters = 12.5),
                    nowMillis = BASE_TIME_MILLIS
                ),
                expectedReason = REASON_ACCURACY_TOO_LOW
            ).reason
        )
        assertEquals(setOf(REASON_ACCURACY_TOO_LOW, REASON_MISSING_ACCURACY), reasons.toSet())
    }

    // ---- 海拔维度：限时前不接受，限时后空海拔标记接受 ----

    @Test
    fun missingAltitudeWaitsUntilDeadlineThenAcceptsWithTimeoutFlag() {
        val waiting = gate.evaluate(
            fix(
                horizontalAccuracyMeters = 18f,
                altitudeMeters = null,
                recordedAtMillis = BASE_TIME_MILLIS
            ),
            nowMillis = BASE_TIME_MILLIS
        )
        val pending = assertWaitForAltitude(waiting)
        assertEquals(
            BASE_TIME_MILLIS + ALTITUDE_WAIT_TIMEOUT_MILLIS,
            pending.deadlineMillis
        )

        // 限时前任何时刻都不得被接受为合格样本（仍为等待）。
        assertWaitForAltitude(
            gate.timeoutDecision(pending, nowMillis = pending.deadlineMillis - 1L)
        )

        // 限时到达：以空海拔 + 专属标记接受，与精度拒绝原因互不混淆。
        val accepted = assertAcceptNow(
            decision = gate.timeoutDecision(pending, nowMillis = pending.deadlineMillis),
            expectedAltitudeMeters = null
        )
        assertEquals(setOf(FLAG_ALTITUDE_MISSING_TIMEOUT), accepted.qualityFlags)
        assertEquals(pending.deadlineMillis, accepted.acceptedAtMillis)
    }

    @Test
    fun altitudeWaitCoordinatorDelaysExactlyUntilDeadlineWithFakeClock() = runBlocking {
        var now = BASE_TIME_MILLIS
        var delayedMillis = 0L
        val coordinator = AltitudeWaitCoordinator(
            gate = LocationQualityGate(altitudeWaitTimeoutMillis = ALTITUDE_WAIT_TIMEOUT_MILLIS),
            nowMillis = { now },
            nowElapsedRealtimeMillis = { now },
            delayMillis = { millis ->
                delayedMillis += millis
                now += millis
            }
        )
        val accepted = mutableListOf<QualityAcceptedLocation>()
        val droppedReasons = mutableListOf<String>()

        coordinator.handleFix(
            fix(
                horizontalAccuracyMeters = 18f,
                altitudeMeters = null,
                recordedAtMillis = BASE_TIME_MILLIS
            ),
            onAccepted = { accepted += it },
            onDropped = { _, reason -> droppedReasons += reason }
        )

        assertEquals(ALTITUDE_WAIT_TIMEOUT_MILLIS, delayedMillis)
        assertTrue(droppedReasons.isEmpty())
        assertEquals(1, accepted.size)
        assertNull(accepted.single().altitudeMeters)
        assertEquals(setOf(FLAG_ALTITUDE_MISSING_TIMEOUT), accepted.single().qualityFlags)
    }

    // ---- 采集引擎：会话开始前的陈旧候选不交付（扩位裁决下陈旧维度的既有承担点） ----

    @Test
    fun engineDoesNotDeliverSampleRecordedBeforeSessionStart() = runBlocking {
        val stale = snapshot(timeMillis = BASE_TIME_MILLIS - 60_000L)
        val atSessionStart = snapshot(timeMillis = BASE_TIME_MILLIS)
        val fresh = snapshot(timeMillis = BASE_TIME_MILLIS + 1_000L)
        val engine = LocationAcquisitionEngine(
            StubLocationUpdateSource(listOf(stale, atSessionStart, fresh))
        )
        val delivered = mutableListOf<LocationSnapshot>()

        val result = engine.acquire(
            request = LocationEngineRequest(
                sessionId = "p01-stale-session",
                // 优先级仅透传给更新源（本桩忽略），取高精度档位数值即可。
                priority = 100,
                timeoutMillis = 5_000L,
                startedAtWallClockMillis = BASE_TIME_MILLIS
            ),
            onCandidate = { delivered += it }
        )

        // 边界：早于开始时刻的不交付；恰等于开始时刻与之后均交付。
        assertEquals(listOf(atSessionStart, fresh), delivered)
        assertEquals(fresh, result.bestLocation)
        assertEquals(LocationEngineCompletion.TimedOut, result.completion)
    }

    // ---- 陈旧维度（裁决：质量门不做年龄 Drop，年龄老本身不触发 Drop） ----

    @Test
    fun oldSampleAloneIsNotDroppedByQualityGatePerRuling() {
        // 精度、海拔与可信标记均合格，唯一异常是年龄（记录于 1 小时前、此刻才判定）。
        // 裁决明文不在质量门新增陈旧年龄 Drop；陈旧拦截由引擎会话边界承担（见上）。
        val staleFix = fix(
            horizontalAccuracyMeters = 12f,
            altitudeMeters = 12.5,
            provider = "gps",
            recordedAtMillis = BASE_TIME_MILLIS
        )

        assertAcceptNow(
            decision = gate.evaluate(
                staleFix,
                nowMillis = BASE_TIME_MILLIS + 3_600_000L
            ),
            expectedAltitudeMeters = 12.5
        )
    }

    // ---- 来源可信维度：只认平台 mock 标记，不认 provider 字符串 ----

    @Test
    fun untrustedMockFlagRejectedWithDistinctReasonRegardlessOfProviderString() {
        // 精度、海拔均合格，唯一不合格维度是平台 mock 标记（provider 仍写作 gps）。
        expectDrop(
            decision = gate.evaluate(
                fix(
                    horizontalAccuracyMeters = 12f,
                    altitudeMeters = 12.5,
                    provider = "gps",
                    recordedAtMillis = BASE_TIME_MILLIS,
                    isMock = true
                ),
                nowMillis = BASE_TIME_MILLIS
            ),
            expectedReason = REASON_UNTRUSTED_SOURCE
        )
        // provider 字符串写 mock、但平台标记为 false：不得按字符串判定，须接受。
        assertAcceptNow(
            decision = gate.evaluate(
                fix(
                    horizontalAccuracyMeters = 12f,
                    altitudeMeters = 12.5,
                    provider = "mock",
                    recordedAtMillis = BASE_TIME_MILLIS,
                    isMock = false
                ),
                nowMillis = BASE_TIME_MILLIS
            ),
            expectedAltitudeMeters = 12.5
        )
    }

    @Test
    fun passiveMockFlagIsDroppedAndPassiveDefaultIsNotMock() = runBlocking {
        val droppedReasons = mutableListOf<String>()
        val processor = PassiveLocationProcessor(qualityGate = gate)
        processor.onDrop = { _, reason -> droppedReasons += reason }

        // 被动源一旦带上平台 mock 标记，须以被动专属编码留痕拒绝（不误归精度）。
        val mockResult = processor.handle(
            PassiveFix(
                latitude = 31.230416,
                longitude = 121.473701,
                horizontalAccuracyMeters = 12f,
                altitudeMeters = 12.5,
                provider = "gps",
                recordedAtMillis = BASE_TIME_MILLIS,
                isMock = true
            )
        )
        assertNull(mockResult)
        assertEquals(listOf(REASON_PASSIVE_UNTRUSTED_SOURCE), droppedReasons)

        // 被动源无平台标记时默认 false：即使 provider 字符串写作 mock 也照常接受。
        val defaultResult = processor.handle(
            PassiveFix(
                latitude = 31.230416,
                longitude = 121.473701,
                horizontalAccuracyMeters = 12f,
                altitudeMeters = 12.5,
                provider = "mock",
                recordedAtMillis = BASE_TIME_MILLIS + 60_000L
            )
        )
        assertEquals(
            BASE_TIME_MILLIS + 60_000L,
            defaultResult?.accepted?.fix?.recordedAtMillis
        )
        assertEquals(listOf(REASON_PASSIVE_UNTRUSTED_SOURCE), droppedReasons)
    }

    // ---- 协调器级：手动会话低质量兜底不得收下模拟点（Critical 返修） ----

    @Test
    fun mockOnlyManualSessionRecordsUntrustedDropAndEnqueuesNothing() {
        val mockSnapshot = manualSnapshot(
            horizontalAccuracyMeters = 12f,
            isMock = true
        )
        val (coordinator, operations) = newCoordinatorHarness(listOf(mockSnapshot))

        val started = coordinator.startManualSession()
        assertTrue(
            "P01 manual session must start but was $started",
            started is SessionStartResult.Started
        )
        awaitManualSessionTerminal(coordinator)

        assertEquals(
            listOf(REASON_UNTRUSTED_SOURCE),
            operations.droppedReasons()
        )
        assertTrue(
            "P01 mock-only manual session must enqueue nothing after session end " +
                "(bestFix fallback), but enqueueCount=${operations.enqueueCount()} " +
                "dropped=${operations.droppedReasons()} phase=${coordinator.state.value.phase}",
            operations.enqueueCount() == 0
        )
        assertEquals(AcquisitionPhase.TimedOut, coordinator.state.value.phase)
    }

    @Test
    fun trustedLowAccuracyManualSessionFallsBackToSingleLowQualityEnqueue() {
        val trustedSnapshot = manualSnapshot(
            horizontalAccuracyMeters = 100f,
            isMock = false
        )
        val (coordinator, operations) = newCoordinatorHarness(listOf(trustedSnapshot))

        val started = coordinator.startManualSession()
        assertTrue(
            "P01 manual session must start but was $started",
            started is SessionStartResult.Started
        )
        awaitManualSessionTerminal(coordinator)

        assertEquals(
            listOf(REASON_ACCURACY_TOO_LOW),
            operations.droppedReasons()
        )
        assertEquals(1, operations.enqueueCount())
        assertTrue(
            "P01 trusted fallback must carry low-quality flag but was " +
                "${operations.enqueuedAccepteds().single().qualityFlags}",
            operations.enqueuedAccepteds().single().qualityFlags
                .contains(FLAG_LOW_QUALITY_ACCURACY)
        )
        assertEquals(AcquisitionPhase.Completed, coordinator.state.value.phase)
    }

    @Test
    fun untrustedDropReasonsHaveChineseDisplayLabels() {
        assertEquals(
            "定位来源不可信",
            StatusDisplayText.droppedReason(REASON_UNTRUSTED_SOURCE)
        )
        assertEquals(
            "被动定位来源不可信",
            StatusDisplayText.droppedReason(REASON_PASSIVE_UNTRUSTED_SOURCE)
        )
        assertEquals(
            "定位来源不可信",
            droppedReasonLabel(REASON_UNTRUSTED_SOURCE)
        )
        assertEquals(
            "被动定位来源不可信",
            droppedReasonLabel(REASON_PASSIVE_UNTRUSTED_SOURCE)
        )
    }

    // ---- 合成变异自检：同一组断言辅助函数必须抓住变异决策 ----

    @Test
    fun mutatedRelaxedThresholdAcceptanceIsCaught() {
        val relaxedGate = LocationQualityGate(
            maxAccuracyMetersExclusive = 1_000f,
            altitudeWaitTimeoutMillis = ALTITUDE_WAIT_TIMEOUT_MILLIS
        )
        val mutatedDecision = relaxedGate.evaluate(
            fix(horizontalAccuracyMeters = 80f, altitudeMeters = 12.5),
            nowMillis = BASE_TIME_MILLIS
        )

        val error = catchAssertionError {
            expectDrop(mutatedDecision, REASON_ACCURACY_TOO_LOW)
        }
        assertTrue(
            "mutation failure must name the expected reason: ${error.message}",
            error.message.orEmpty().contains(REASON_ACCURACY_TOO_LOW)
        )
    }

    @Test
    fun mutatedSwallowedDropReasonIsCaught() {
        val realDrop = expectDrop(
            decision = gate.evaluate(
                fix(horizontalAccuracyMeters = 80f, altitudeMeters = 12.5),
                nowMillis = BASE_TIME_MILLIS
            ),
            expectedReason = REASON_ACCURACY_TOO_LOW
        )
        // 模拟判定入口把具体拒绝原因吞成笼统编码。
        val mutatedDecision = QualityDecision.Drop(realDrop.fix, "unknown")

        val error = catchAssertionError {
            expectDrop(mutatedDecision, REASON_ACCURACY_TOO_LOW)
        }
        assertTrue(
            "mutation failure must name the expected reason: ${error.message}",
            error.message.orEmpty().contains(REASON_ACCURACY_TOO_LOW)
        )
    }

    @Test
    fun mutatedIgnoredUntrustedDimensionIsCaught() {
        val untrustedFix = fix(
            horizontalAccuracyMeters = 12f,
            altitudeMeters = 12.5,
            provider = "gps",
            recordedAtMillis = BASE_TIME_MILLIS,
            isMock = true
        )
        // 替身决策模拟门对该维度不设防、直接接受；辅助函数必须拒绝放行。
        val untrustedError = catchAssertionError {
            expectDrop(
                QualityDecision.AcceptNow(acceptedOf(untrustedFix)),
                REASON_UNTRUSTED_SOURCE
            )
        }
        assertTrue(untrustedError.message.orEmpty().contains(REASON_UNTRUSTED_SOURCE))
    }

    // ---- 断言辅助（真实门与变异替身共用同一组判据） ----

    private fun expectDrop(
        decision: QualityDecision,
        expectedReason: String
    ): QualityDecision.Drop {
        val drop = decision as? QualityDecision.Drop
            ?: throw AssertionError(
                "P01 expected Drop(reason=$expectedReason) but was $decision"
            )
        if (drop.reason != expectedReason) {
            throw AssertionError(
                "P01 expected drop reason '$expectedReason' but was '${drop.reason}'"
            )
        }
        return drop
    }

    private fun assertAcceptNow(
        decision: QualityDecision,
        expectedAltitudeMeters: Double?
    ): QualityAcceptedLocation {
        val accepted = (decision as? QualityDecision.AcceptNow)?.accepted
            ?: throw AssertionError("P01 expected AcceptNow but was $decision")
        assertEquals(expectedAltitudeMeters, accepted.altitudeMeters)
        return accepted
    }

    private fun assertWaitForAltitude(decision: QualityDecision): PendingAltitudeFix =
        (decision as? QualityDecision.WaitForAltitude)?.pending
            ?: throw AssertionError("P01 expected WaitForAltitude but was $decision")

    private fun catchAssertionError(block: () -> Unit): AssertionError {
        try {
            block()
        } catch (error: AssertionError) {
            return error
        }
        throw AssertionError("P01 mutated decision was not caught by the assertions")
    }

    private fun acceptedOf(fix: RawLocationFix): QualityAcceptedLocation =
        QualityAcceptedLocation(
            fix = fix,
            altitudeMeters = fix.altitudeMeters,
            acceptedAtMillis = fix.recordedAtMillis,
            qualityFlags = emptySet()
        )

    // ---- 协调器级 harness：假 runner 喂候选，operations 计数 enqueue/drop ----

    private fun manualSnapshot(
        horizontalAccuracyMeters: Float,
        isMock: Boolean
    ) = LocationSnapshot(
        latitude = 31.230416,
        longitude = 121.473701,
        horizontalAccuracyMeters = horizontalAccuracyMeters,
        provider = "gps",
        source = "test",
        altitudeMeters = 12.5,
        speedMetersPerSecond = null,
        bearingDegrees = null,
        timeMillis = System.currentTimeMillis(),
        isMock = isMock
    )

    private fun newCoordinatorHarness(
        candidates: List<LocationSnapshot>
    ): Pair<LocationAcquisitionCoordinator, P01CountingOperations> {
        val operations = P01CountingOperations()
        val prefs = InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences(
                "p01-coordinator-test-${System.nanoTime()}",
                Context.MODE_PRIVATE
            )
        prefs.edit().clear().commit()
        val coordinator = LocationAcquisitionCoordinator(
            runner = P01ScriptedRunner(candidates),
            prerequisiteChecker = P01ReadyChecker(),
            operations = operations,
            json = Json,
            trackingSettingsStore = TrackingSettingsStore(prefs)
        )
        return coordinator to operations
    }

    private fun awaitManualSessionTerminal(coordinator: LocationAcquisitionCoordinator) {
        val deadlineMillis = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadlineMillis) {
            when (coordinator.state.value.phase) {
                AcquisitionPhase.Completed,
                AcquisitionPhase.TimedOut,
                AcquisitionPhase.Failed -> return
                else -> Thread.sleep(20L)
            }
        }
        throw AssertionError(
            "P01 manual session did not reach a terminal phase " +
                "(last=${coordinator.state.value.phase})"
        )
    }

    private class P01ScriptedRunner(
        private val candidates: List<LocationSnapshot>
    ) : LocationAcquisitionRunner {
        override suspend fun acquire(
            request: LocationEngineRequest,
            onCandidate: suspend (LocationSnapshot) -> Unit,
            onAvailabilityChanged: suspend (Boolean) -> Unit
        ): LocationEngineResult {
            candidates.forEach { onCandidate(it) }
            return LocationEngineResult(
                sessionId = request.sessionId,
                bestLocation = candidates.lastOrNull(),
                completion = LocationEngineCompletion.TimedOut
            )
        }

        override suspend fun stream(
            request: LocationUpdateRequest,
            onCandidate: suspend (LocationSnapshot) -> Unit
        ) = Unit
    }

    private class P01ReadyChecker : LocationPrerequisiteChecker {
        override fun check(triggerType: TriggerType): LocationPrerequisiteResult =
            LocationPrerequisiteResult.Ready
    }

    private class P01CountingOperations : LocationAcquisitionOperations {
        private val enqueued = CopyOnWriteArrayList<QualityAcceptedLocation>()
        private val dropped = CopyOnWriteArrayList<Pair<RawLocationFix, String>>()
        private val syncs = AtomicInteger(0)

        fun enqueueCount(): Int = enqueued.size
        fun enqueuedAccepteds(): List<QualityAcceptedLocation> = enqueued.toList()
        fun droppedReasons(): List<String> = dropped.map { it.second }
        fun syncCount(): Int = syncs.get()

        override suspend fun enqueueAccepted(
            accepted: QualityAcceptedLocation,
            rawJson: String,
            source: String
        ) {
            enqueued += accepted
        }

        override suspend fun recordDropped(fix: RawLocationFix, reason: String) {
            dropped += fix to reason
        }

        override fun scheduleSync() {
            syncs.incrementAndGet()
        }
    }

    private fun fix(
        horizontalAccuracyMeters: Float?,
        altitudeMeters: Double? = 12.5,
        provider: String = "gps",
        recordedAtMillis: Long = BASE_TIME_MILLIS,
        isMock: Boolean = false
    ) = RawLocationFix(
        latitude = 31.230416,
        longitude = 121.473701,
        horizontalAccuracyMeters = horizontalAccuracyMeters,
        altitudeMeters = altitudeMeters,
        provider = provider,
        recordedAtMillis = recordedAtMillis,
        policyMode = "PowerSavingNormal",
        scheduleLowFrequency = false,
        motionSignal = "Unknown",
        isMock = isMock
    )

    private fun snapshot(timeMillis: Long, isMock: Boolean = false) = LocationSnapshot(
        latitude = 31.230416,
        longitude = 121.473701,
        horizontalAccuracyMeters = 12f,
        provider = "gps",
        source = "realtime",
        altitudeMeters = 12.5,
        speedMetersPerSecond = null,
        bearingDegrees = null,
        timeMillis = timeMillis,
        isMock = isMock
    )

    private class StubLocationUpdateSource(
        private val snapshots: List<LocationSnapshot>
    ) : LocationUpdateSource {
        override fun updates(
            request: LocationUpdateRequest
        ): Flow<LocationUpdateEvent> =
            flowOf(*snapshots.map { LocationUpdateEvent.Candidate(it) }.toTypedArray())
    }

    private companion object {
        const val BASE_TIME_MILLIS = 1_700_000_000_000L
        const val ALTITUDE_WAIT_TIMEOUT_MILLIS = 15_000L
        const val REASON_ACCURACY_TOO_LOW = "horizontal-accuracy-too-low"
        const val REASON_MISSING_ACCURACY = "missing-horizontal-accuracy"
        const val FLAG_ALTITUDE_MISSING_TIMEOUT = "altitude-missing-timeout"

        // 可信维度原因编码：与既有精度两码互不重叠；陈旧按裁决不设门编码。
        const val REASON_UNTRUSTED_SOURCE = "untrusted-location-source"
        const val REASON_PASSIVE_UNTRUSTED_SOURCE =
            "passive-untrusted-location-source"
        const val FLAG_LOW_QUALITY_ACCURACY = "low-quality-accuracy"
    }
}
