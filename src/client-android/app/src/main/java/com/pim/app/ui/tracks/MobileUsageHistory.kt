package com.pim.app.ui.tracks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.nativework.NativeWorkbenchSession
import com.pim.app.nativework.NativeWorkbenchTransport
import com.pim.core.contract.DeviceListDto
import com.pim.core.contract.MobileTimelineResponse
import com.pim.core.contract.MobileUsageSummaryResponse
import com.pim.core.network.ApiService
import com.pim.core.network.UploadSessionChangedException
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal const val MOBILE_USAGE_HISTORY_MAX_DAYS = 7L
internal const val MOBILE_USAGE_HISTORY_MAX_APPS_PER_DAY = 10
internal const val MOBILE_USAGE_HISTORY_PAGE_SIZE = 50
internal const val MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY = 10

data class MobileUsageHistoryQuery(
    val dates: List<LocalDate>,
    val deviceId: String?,
)

enum class MobileUsageDayRetry {
    DAY,
    MORE,
}

data class MobileUsageDeviceTotal(
    val deviceId: String,
    val displayName: String,
    val eventSeconds: Long = 0,
    val fallbackSeconds: Long = 0,
    val eventSessionCount: Int = 0,
    val timelineSessionTotalCount: Int = 0,
    val truncated: Boolean = false,
    val timelineComplete: Boolean = false,
    val error: String? = null,
    val detailError: String? = null,
    val reportedTotalSeconds: Long? = null,
) {
    val totalSeconds: Long
        get() = reportedTotalSeconds?.takeIf { it > 0L } ?: (eventSeconds + fallbackSeconds)
    val hasUsage: Boolean get() = totalSeconds > 0
    val hasReferencedSummary: Boolean get() = (reportedTotalSeconds ?: 0L) > 0L
    val fallbackOnly: Boolean
        get() = detailError == null &&
            eventSessionCount == 0 &&
            timelineSessionTotalCount <= 0 &&
            fallbackSeconds > 0L
}

data class MobileUsageHistoryDay(
    val date: LocalDate,
    val summary: MobileUsageSummaryResponse? = null,
    val timeline: MobileTimelineResponse? = null,
    val deviceTotals: List<MobileUsageDeviceTotal> = emptyList(),
    val loadingMore: Boolean = false,
    val error: String? = null,
    val retry: MobileUsageDayRetry? = null,
) {
    val hasContent: Boolean get() = summary != null || timeline != null || deviceTotals.isNotEmpty()
    val isAllDevices: Boolean get() = summary == null && timeline == null
}

data class MobileUsageHistoryUiState(
    val startDate: String = LocalDate.now().toString(),
    val endDate: String = LocalDate.now().toString(),
    val selectedDeviceId: String? = null,
    val devices: List<DeviceListDto> = emptyList(),
    val days: List<MobileUsageHistoryDay> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val message: String? = null,
)

internal fun mobileUsageHistoryQuery(
    startDate: String,
    endDate: String,
    deviceId: String?,
): MobileUsageHistoryQuery {
    val start = runCatching { LocalDate.parse(startDate) }.getOrElse {
        throw IllegalArgumentException("开始日期请使用 YYYY-MM-DD 格式。")
    }
    val end = runCatching { LocalDate.parse(endDate) }.getOrElse {
        throw IllegalArgumentException("结束日期请使用 YYYY-MM-DD 格式。")
    }
    if (end.isBefore(start)) throw IllegalArgumentException("结束日期不能早于开始日期。")
    val days = ChronoUnit.DAYS.between(start, end) + 1
    if (days > MOBILE_USAGE_HISTORY_MAX_DAYS) {
        throw IllegalArgumentException("单次手机使用查询最多覆盖 7 天。")
    }
    return MobileUsageHistoryQuery(
        dates = (0 until days).map(start::plusDays),
        deviceId = deviceId,
    )
}

internal fun mobileUsageFailureReason(error: Throwable): String {
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = error
    while (current != null && seen.add(current)) {
        val message = current.message?.trim()
        if (!message.isNullOrEmpty()) {
            return message.replace(Regex("\\s+"), " ").take(160)
        }
        current = current.cause
    }
    return error::class.simpleName?.takeIf { it.isNotBlank() } ?: "未知错误"
}

class MobileUsageHistoryRepository(
    private val transport: NativeWorkbenchTransport,
) {
    suspend fun devices(session: NativeWorkbenchSession): List<DeviceListDto> =
        withSession(session) { api ->
            val response = api.getManagedDevices()
            requireData(response.code, response.data, "读取设备列表")
        }

    suspend fun loadDay(
        session: NativeWorkbenchSession,
        date: LocalDate,
        deviceId: String?,
        page: Int = 1,
        existingSummary: MobileUsageSummaryResponse? = null,
    ): MobileUsageHistoryDay {
        require(page in 1..MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY) {
            "单日手机使用详情最多读取 $MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY 页。"
        }
        val summary = existingSummary ?: loadSummary(session, date, deviceId)
        val timeline = loadTimelinePage(session, date, deviceId, page)
        return MobileUsageHistoryDay(date, summary, timeline)
    }

    suspend fun loadSummary(
        session: NativeWorkbenchSession,
        date: LocalDate,
        deviceId: String?,
    ): MobileUsageSummaryResponse =
        loadSummaryOrNull(session, date, deviceId)
            ?: throw IllegalStateException("读取手机使用摘要失败（服务端未返回数据）。")

    internal suspend fun loadSummaryOrNull(
        session: NativeWorkbenchSession,
        date: LocalDate,
        deviceId: String?,
    ): MobileUsageSummaryResponse? =
        withSession(session) { api ->
            val response = api.getMobileSummary(date = date.toString(), deviceId = deviceId)
            if (response.code != 0) {
                throw IllegalStateException("读取手机使用摘要失败（服务端代码 ${response.code}）。")
            }
            val summary = response.data ?: return@withSession null
            requireResponseDate(summary.date, date, "手机使用摘要")
            if (deviceId != null && summary.deviceId != deviceId) {
                throw IllegalStateException("读取手机使用摘要失败（服务端设备与筛选条件不一致）。")
            }
            summary
        }

    suspend fun loadTimelinePage(
        session: NativeWorkbenchSession,
        date: LocalDate,
        deviceId: String?,
        page: Int,
    ): MobileTimelineResponse {
        require(page in 1..MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY) {
            "单日手机使用详情最多读取 $MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY 页。"
        }
        return withSession(session) { api ->
            val response = api.getMobileTimeline(
                date = date.toString(),
                deviceId = deviceId,
                page = page,
                pageSize = MOBILE_USAGE_HISTORY_PAGE_SIZE,
            )
            val timeline = requireData(response.code, response.data, "读取手机使用时间线")
            requireResponseDate(timeline.date, date, "手机使用时间线")
            if (timeline.page != null && timeline.page != page) {
                throw IllegalStateException("读取手机使用时间线失败（服务端页码与请求不一致）。")
            }
            if (deviceId != null && timeline.deviceId != deviceId) {
                throw IllegalStateException("读取手机使用时间线失败（服务端设备与筛选条件不一致）。")
            }
            if (timeline.items.size > MOBILE_USAGE_HISTORY_PAGE_SIZE) {
                throw IllegalStateException("读取手机使用时间线失败（单页记录超过客户端限制）。")
            }
            timeline.copy(
                hasMore = timeline.hasMore == true || timeline.truncated == true,
                truncated = timeline.hasMore == true || timeline.truncated == true,
            )
        }
    }

    suspend fun loadAllDeviceDay(
        session: NativeWorkbenchSession,
        date: LocalDate,
        devices: List<DeviceListDto>,
    ): MobileUsageHistoryDay {
        val totals = devices.map { device -> loadDeviceTotal(session, date, device) }
        return MobileUsageHistoryDay(date = date, deviceTotals = totals)
    }

    internal suspend fun loadDeviceTotal(
        session: NativeWorkbenchSession,
        date: LocalDate,
        device: DeviceListDto,
    ): MobileUsageDeviceTotal {
        var eventSeconds = 0L
        var fallbackFromItems = 0L
        var sessionCount = 0
        var timelineSessionTotalCount = 0
        var summaryFallbackSeconds = 0L
        var page = 1
        var truncated = false
        var timelineComplete = false
        var reportedTotalSeconds: Long? = null
        var summaryReadable = false
        return try {
            val summary = loadSummaryOrNull(session, date, device.deviceId)
            summaryReadable = true
            if (summary != null) {
                summaryFallbackSeconds = summary.fallbackForegroundSeconds
                reportedTotalSeconds = summary.totalForegroundSeconds
            }
            while (true) {
                val timeline = loadTimelinePage(session, date, device.deviceId, page)
                timelineSessionTotalCount = maxOf(
                    timelineSessionTotalCount,
                    timeline.sessionTotalCount ?: 0,
                )
                val pageItems = timeline.items.ifEmpty { timeline.sessions }
                eventSeconds += pageItems
                    .asSequence()
                    .filter { it.kind == "session" }
                    .sumOf { it.durationSeconds }
                sessionCount += pageItems.count { it.kind == "session" }
                fallbackFromItems += timeline.items
                    .ifEmpty { timeline.fallbackSummaries }
                    .asSequence()
                    .filter { it.kind == "fallback" }
                    .sumOf { it.durationSeconds }
                if (timeline.hasMore != true) {
                    timelineComplete = true
                    break
                }
                if (page >= MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY) {
                    truncated = true
                    break
                }
                page += 1
            }
            val fallbackSeconds = if ((reportedTotalSeconds ?: 0L) > 0L) {
                summaryFallbackSeconds
            } else {
                summaryFallbackSeconds.takeIf { it > 0L } ?: fallbackFromItems
            }
            MobileUsageDeviceTotal(
                deviceId = device.deviceId,
                displayName = device.displayName.ifBlank {
                    device.model.ifBlank { device.deviceId }
                },
                eventSeconds = eventSeconds,
                fallbackSeconds = fallbackSeconds,
                eventSessionCount = sessionCount,
                timelineSessionTotalCount = timelineSessionTotalCount,
                truncated = truncated,
                timelineComplete = timelineComplete,
                reportedTotalSeconds = reportedTotalSeconds,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: UploadSessionChangedException) {
            throw error
        } catch (error: Exception) {
            val reason = mobileUsageFailureReason(error)
            val fallbackSeconds = if ((reportedTotalSeconds ?: 0L) > 0L) {
                summaryFallbackSeconds
            } else {
                summaryFallbackSeconds.takeIf { it > 0L } ?: fallbackFromItems
            }
            MobileUsageDeviceTotal(
                deviceId = device.deviceId,
                displayName = device.displayName.ifBlank {
                    device.model.ifBlank { device.deviceId }
                },
                eventSeconds = eventSeconds,
                fallbackSeconds = fallbackSeconds,
                eventSessionCount = sessionCount,
                timelineSessionTotalCount = timelineSessionTotalCount,
                truncated = truncated,
                reportedTotalSeconds = reportedTotalSeconds,
                error = if (summaryReadable) null else reason,
                detailError = if (summaryReadable) {
                    if (page == 1) "读取时间线明细失败：$reason"
                    else "读取第 $page 页时间线失败：$reason"
                } else {
                    null
                },
            )
        }
    }

    private fun <T> requireData(code: Int, data: T?, operation: String): T {
        if (code != 0) throw IllegalStateException("${operation}失败（服务端代码 $code）。")
        return data ?: throw IllegalStateException("${operation}失败（服务端未返回数据）。")
    }

    private fun requireResponseDate(value: String, requested: LocalDate, operation: String) {
        if (runCatching { LocalDate.parse(value) }.getOrNull() != requested) {
            throw IllegalStateException("读取${operation}失败（服务端日期与请求不一致）。")
        }
    }

    private suspend fun <T> withSession(
        session: NativeWorkbenchSession,
        block: suspend (ApiService) -> T,
    ): T {
        if (!transport.isCurrent(session)) throw UploadSessionChangedException()
        val result = block(transport.apiFor(session))
        if (!transport.isCurrent(session)) throw UploadSessionChangedException()
        return result
    }
}

@HiltViewModel
class MobileUsageHistoryViewModel @Inject constructor(
    private val transport: NativeWorkbenchTransport,
) : ViewModel() {
    private val repository = MobileUsageHistoryRepository(transport)
    private val mutableState = MutableStateFlow(MobileUsageHistoryUiState())
    val state: StateFlow<MobileUsageHistoryUiState> = mutableState.asStateFlow()

    private var requestGeneration = 0L
    private var loadedSession: NativeWorkbenchSession? = null
    private var queryJob: Job? = null

    fun setStartDate(value: String) = updateFilter { copy(startDate = value) }

    fun setEndDate(value: String) = updateFilter { copy(endDate = value) }

    fun setDevice(deviceId: String?) {
        if (mutableState.value.selectedDeviceId == deviceId) return
        updateFilter { copy(selectedDeviceId = deviceId) }
    }

    fun refresh() {
        queryJob?.cancel()
        val generation = ++requestGeneration
        var current = mutableState.value
        val session = transport.currentSession()
        if (session == null) {
            clearAccountData(current)
            mutableState.value = mutableState.value.copy(message = "请先登录，再读取此账号的手机使用记录。")
            return
        }
        if (loadedSession != null && loadedSession != session) {
            clearAccountData(current)
            current = mutableState.value
        }
        val query = try {
            mobileUsageHistoryQuery(current.startDate, current.endDate, current.selectedDeviceId)
        } catch (error: IllegalArgumentException) {
            mutableState.value = current.copy(
                loading = false,
                error = error.message,
                message = null,
                days = current.days,
            )
            return
        }
        loadedSession = session
        val previousDays = current.days.map { it.copy(loadingMore = false) }
        mutableState.value = current.copy(
            loading = true,
            error = null,
            message = null,
            days = previousDays,
        )
        queryJob = viewModelScope.launch {
            try {
                val devices = repository.devices(session)
                if (!isCurrent(generation, session)) {
                    clearForSessionChange(generation, session)
                    return@launch
                }
                val days = mutableListOf<MobileUsageHistoryDay>()
                for (date in query.dates) {
                    if (!isCurrent(generation, session)) {
                        clearForSessionChange(generation, session)
                        return@launch
                    }
                    val previous = previousDays.firstOrNull { it.date == date }
                    try {
                        val day = if (query.deviceId == null) {
                            repository.loadAllDeviceDay(session, date, devices)
                        } else {
                            repository.loadDay(session, date, query.deviceId)
                        }
                        days += if (query.deviceId == null) {
                            mergeAllDeviceDay(previous, day)
                        } else {
                            day
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (!transport.isCurrent(session)) {
                            clearForSessionChange(generation, session)
                            return@launch
                        }
                        days += failedDay(date, previous, error)
                    }
                }
                val hasFailures = days.any { it.error != null }
                val message = when {
                    hasFailures -> null
                    devices.isEmpty() && query.deviceId == null -> "该账号暂无手机设备，无法分设备累计。"
                    days.all { it.isEmpty() } -> "所选日期与设备暂无手机使用记录。"
                    else -> null
                }
                mutableState.value = mutableState.value.copy(
                    devices = devices,
                    days = days,
                    loading = false,
                    error = null,
                    message = message,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation != requestGeneration) return@launch
                if (!transport.isCurrent(session)) {
                    clearForSessionChange(generation, session)
                } else {
                    mutableState.value = mutableState.value.copy(
                        loading = false,
                        error = "刷新手机使用记录失败：${mobileUsageFailureReason(error)}；已保留上次成功内容。",
                        days = previousDays,
                    )
                }
            }
        }
    }

    fun loadMore(date: LocalDate) {
        val current = mutableState.value
        val session = transport.currentSession()
        if (session == null || loadedSession != session) {
            queryJob?.cancel()
            requestGeneration++
            clearAccountData(current)
            mutableState.value = mutableState.value.copy(
                message = "账号、服务器或登录会话已变化；旧手机使用数据已清除，请重新查询。",
            )
            return
        }
        val day = current.days.firstOrNull { it.date == date } ?: return
        if (day.retry == MobileUsageDayRetry.DAY) {
            retryDay(date)
            return
        }
        val timeline = day.timeline ?: run {
            retryDay(date)
            return
        }
        if (current.days.any { it.loadingMore } && !day.loadingMore) return
        val nextPage = (timeline.page ?: 1) + 1
        if (timeline.hasMore != true || nextPage > MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY) {
            return
        }
        val summary = day.summary ?: return
        val generation = ++requestGeneration
        queryJob?.cancel()
        mutableState.value = current.copy(
            loading = false,
            days = current.days.map {
                if (it.date == date) {
                    it.copy(loadingMore = true, error = null, retry = null)
                } else {
                    it.copy(loadingMore = false)
                }
            },
            error = null,
            message = null,
        )
        queryJob = viewModelScope.launch {
            try {
                val next = repository.loadDay(
                    session = session,
                    date = date,
                    deviceId = current.selectedDeviceId,
                    page = nextPage,
                    existingSummary = summary,
                )
                if (!isCurrent(generation, session)) {
                    clearForSessionChange(generation, session)
                    return@launch
                }
                val nextTimeline = next.timeline ?: error("手机使用时间线未返回数据。")
                mutableState.value = mutableState.value.copy(
                    loading = false,
                    days = mutableState.value.days.map { existing ->
                        if (existing.date != date) existing else existing.copy(
                            timeline = nextTimeline.copy(
                                items = (existing.timeline?.items.orEmpty() + nextTimeline.items)
                                    .distinctBy { it.id },
                                sessions = (existing.timeline?.sessions.orEmpty() + nextTimeline.sessions)
                                    .distinctBy { it.id },
                                fallbackSummaries = (
                                    existing.timeline?.fallbackSummaries.orEmpty() + nextTimeline.fallbackSummaries
                                ).distinctBy { it.id },
                            ),
                            loadingMore = false,
                            error = null,
                            retry = null,
                        )
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation != requestGeneration) return@launch
                if (!transport.isCurrent(session)) {
                    clearForSessionChange(generation, session)
                } else {
                    mutableState.value = mutableState.value.copy(
                        loading = false,
                        days = mutableState.value.days.map {
                            if (it.date != date) it else it.copy(
                                loadingMore = false,
                                error = "读取更多手机使用记录失败：${mobileUsageFailureReason(error)}",
                                retry = MobileUsageDayRetry.MORE,
                            )
                        },
                    )
                }
            }
        }
    }

    fun retryDevice(date: LocalDate, deviceId: String) {
        val current = mutableState.value
        val session = transport.currentSession()
        if (session == null || loadedSession != session) {
            queryJob?.cancel()
            requestGeneration++
            clearAccountData(current)
            mutableState.value = mutableState.value.copy(
                message = "账号、服务器或登录会话已变化；旧手机使用数据已清除，请重新查询。",
            )
            return
        }
        if (current.selectedDeviceId != null) return
        val day = current.days.firstOrNull { it.date == date } ?: return
        val device = current.devices.firstOrNull { it.deviceId == deviceId } ?: return
        if (current.days.any { it.loadingMore } && !day.loadingMore) return
        val generation = ++requestGeneration
        queryJob?.cancel()
        mutableState.value = current.copy(
            loading = false,
            days = current.days.map {
                if (it.date == date) {
                    it.copy(loadingMore = true, error = null, retry = null)
                } else {
                    it.copy(loadingMore = false)
                }
            },
            error = null,
            message = null,
        )
        queryJob = viewModelScope.launch {
            try {
                val reloaded = repository.loadDeviceTotal(session, date, device)
                if (!isCurrent(generation, session)) {
                    clearForSessionChange(generation, session)
                    return@launch
                }
                val merged = day.copy(
                    deviceTotals = day.deviceTotals.map { existing ->
                        when {
                            existing.deviceId != deviceId -> existing
                            reloaded.error != null ||
                                reloaded.detailError != null ||
                                !reloaded.timelineComplete ->
                                mergeFailedDeviceTotal(existing, reloaded)
                            else -> reloaded
                        }
                    },
                    loadingMore = false,
                    error = null,
                    retry = null,
                )
                mutableState.value = mutableState.value.copy(
                    loading = false,
                    days = mutableState.value.days.map { if (it.date == date) merged else it },
                    error = null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation != requestGeneration) return@launch
                if (!transport.isCurrent(session)) {
                    clearForSessionChange(generation, session)
                } else {
                    mutableState.value = mutableState.value.copy(
                        loading = false,
                        days = mutableState.value.days.map {
                            if (it.date != date) it else day.copy(
                                loadingMore = false,
                                error = "读取设备手机使用记录失败：${mobileUsageFailureReason(error)}",
                                retry = MobileUsageDayRetry.DAY,
                            )
                        },
                    )
                }
            }
        }
    }

    private fun retryDay(date: LocalDate) {
        val current = mutableState.value
        val session = transport.currentSession()
        if (session == null || loadedSession != session) {
            queryJob?.cancel()
            requestGeneration++
            clearAccountData(current)
            mutableState.value = mutableState.value.copy(
                message = "账号、服务器或登录会话已变化；旧手机使用数据已清除，请重新查询。",
            )
            return
        }
        val day = current.days.firstOrNull { it.date == date } ?: return
        if (current.days.any { it.loadingMore } && !day.loadingMore) return
        val generation = ++requestGeneration
        queryJob?.cancel()
        mutableState.value = current.copy(
            loading = false,
            days = current.days.map {
                if (it.date == date) {
                    it.copy(loadingMore = true, error = null, retry = null)
                } else {
                    it.copy(loadingMore = false)
                }
            },
            error = null,
        )
        queryJob = viewModelScope.launch {
            try {
                val reloaded = if (current.selectedDeviceId == null) {
                    repository.loadAllDeviceDay(session, date, current.devices)
                } else {
                    repository.loadDay(session, date, current.selectedDeviceId)
                }
                if (!isCurrent(generation, session)) {
                    clearForSessionChange(generation, session)
                    return@launch
                }
                val merged = if (current.selectedDeviceId == null) {
                    mergeAllDeviceDay(day, reloaded)
                } else {
                    reloaded
                }
                mutableState.value = mutableState.value.copy(
                    loading = false,
                    days = mutableState.value.days.map { if (it.date == date) merged else it },
                    error = null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation != requestGeneration) return@launch
                if (!transport.isCurrent(session)) {
                    clearForSessionChange(generation, session)
                } else {
                    mutableState.value = mutableState.value.copy(
                        loading = false,
                        days = mutableState.value.days.map {
                            if (it.date != date) it else day.copy(
                                loadingMore = false,
                                error = "读取 ${date} 手机使用记录失败：${mobileUsageFailureReason(error)}",
                                retry = MobileUsageDayRetry.DAY,
                            )
                        },
                    )
                }
            }
        }
    }

    private fun failedDay(
        date: LocalDate,
        previous: MobileUsageHistoryDay?,
        error: Exception,
    ): MobileUsageHistoryDay =
        (previous ?: MobileUsageHistoryDay(date)).copy(
            loadingMore = false,
            error = "读取 ${date} 手机使用记录失败：${mobileUsageFailureReason(error)}",
            retry = MobileUsageDayRetry.DAY,
        )

    private fun MobileUsageHistoryDay.isEmpty(): Boolean =
        if (isAllDevices) {
            deviceTotals.all { !it.hasUsage && it.error == null && it.detailError == null }
        } else {
            (summary?.totalForegroundSeconds ?: 0L) <= 0L && timeline?.items.isNullOrEmpty()
        }

    private fun updateFilter(change: MobileUsageHistoryUiState.() -> MobileUsageHistoryUiState) {
        queryJob?.cancel()
        requestGeneration++
        mutableState.value = mutableState.value.change().copy(
            days = emptyList(),
            loading = false,
            error = null,
            message = "筛选条件已更改，请重新查询。",
        )
    }

    private fun clearAccountData(current: MobileUsageHistoryUiState) {
        loadedSession = null
        mutableState.value = MobileUsageHistoryUiState(
            startDate = current.startDate,
            endDate = current.endDate,
        )
    }

    private fun isCurrent(generation: Long, session: NativeWorkbenchSession): Boolean =
        generation == requestGeneration && transport.isCurrent(session)

    private fun clearForSessionChange(generation: Long, session: NativeWorkbenchSession) {
        if (generation != requestGeneration || transport.isCurrent(session)) return
        clearAccountData(mutableState.value)
        mutableState.value = mutableState.value.copy(
            loading = false,
            message = "账号、服务器或登录会话已变化；旧手机使用数据已清除，请重新查询。",
        )
    }
}

internal fun mergeAllDeviceDay(
    previous: MobileUsageHistoryDay?,
    loaded: MobileUsageHistoryDay,
): MobileUsageHistoryDay {
    if (!loaded.isAllDevices) return loaded
    val previousTotals = previous
        ?.takeIf { it.isAllDevices }
        ?.deviceTotals
        .orEmpty()
        .associateBy { it.deviceId }
    return loaded.copy(
        deviceTotals = loaded.deviceTotals.map { total ->
            if (total.error == null && total.detailError == null && total.timelineComplete) {
                total
            } else {
                mergeFailedDeviceTotal(previousTotals[total.deviceId], total)
            }
        },
    )
}

internal fun mergeFailedDeviceTotal(
    previous: MobileUsageDeviceTotal?,
    failed: MobileUsageDeviceTotal,
): MobileUsageDeviceTotal {
    if (previous == null) return failed
    val failedReferencedTotal = failed.reportedTotalSeconds?.takeIf { it > 0L }
    if (failedReferencedTotal != null) {
        return failed.copy(
            reportedTotalSeconds = failedReferencedTotal,
            timelineComplete = false,
        )
    }
    val keepPreviousDetail =
        (previous.timelineComplete || previous.hasReferencedSummary) && !failed.timelineComplete
    if (keepPreviousDetail) {
        return previous.copy(
            displayName = failed.displayName,
            truncated = previous.truncated || failed.truncated,
            error = failed.error,
            detailError = failed.detailError,
        )
    }
    val useLoadedEvents = !keepPreviousDetail &&
        failed.eventSessionCount > previous.eventSessionCount
    val useLoadedFallback = failed.fallbackSeconds > 0L
    return MobileUsageDeviceTotal(
        deviceId = failed.deviceId,
        displayName = failed.displayName,
        eventSeconds = if (useLoadedEvents) failed.eventSeconds else previous.eventSeconds,
        fallbackSeconds = if (useLoadedFallback) {
            failed.fallbackSeconds
        } else {
            previous.fallbackSeconds
        },
        eventSessionCount = if (useLoadedEvents) failed.eventSessionCount else previous.eventSessionCount,
        timelineSessionTotalCount = maxOf(
            previous.timelineSessionTotalCount,
            failed.timelineSessionTotalCount,
        ),
        truncated = previous.truncated || failed.truncated,
        timelineComplete = previous.timelineComplete || failed.timelineComplete,
        error = failed.error,
        detailError = failed.detailError,
        reportedTotalSeconds = failedReferencedTotal ?: previous.reportedTotalSeconds,
    )
}
