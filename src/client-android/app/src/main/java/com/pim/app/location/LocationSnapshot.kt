package com.pim.app.location

data class LocationSnapshot(
    val latitude: Double,
    val longitude: Double,
    val horizontalAccuracyMeters: Float?,
    val provider: String,
    val source: String,
    val altitudeMeters: Double?,
    val speedMetersPerSecond: Float?,
    val bearingDegrees: Float?,
    val timeMillis: Long,
    val elapsedRealtimeNanos: Long? = null,
    /**
     * 平台 mock 标记（`Location.isFromMockProvider`），在 `Location.toSnapshot()` 处捕获；
     * 无平台标记的来源默认 false。仅供质量门可信来源判定，不按 provider 字符串推断。
     */
    val isMock: Boolean = false
)
