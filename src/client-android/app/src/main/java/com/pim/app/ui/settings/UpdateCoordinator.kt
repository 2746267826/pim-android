package com.pim.app.ui.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber

/**
 * WO-L12-DEVICE-UPDATE 检查更新切片的状态机（Android 维护页手动检查）。
 *
 * 只消费既有锁定的 `GET /api/client/shell/latest`（devices 模块）响应字段：
 * `androidVersion` / `androidUrl` / `checkedAt` / `error`。不臆造安装包字段
 * （size / digest / versionCode / release notes）：应用内下载与校验、录音期间
 * 安装门控、真实安装不在本切片内，留待同一工单号的后继切片，所需上游信息见 PR。
 *
 * 本切片落实的已确认行为（L12 原文）：
 * - 手动检查合并重复请求：同一时刻只有一个在飞请求，重复点击只等待同一个结果，
 *   不创建第二次网络请求（[requestCheck] 返回同一个 [Deferred]）。
 * - 切换服务器后丢弃迟到结果：请求开始时捕获服务器绑定代次
 *   （`serverGenerationProvider`，即 `ServerSettingsStore.getServerBinding()`
 *   的代次），结果返回时与当前代次比对，不一致直接丢弃；`resetForServerChange` 亦会
 *   作废在飞结果并清空旧服务器的可信结果。
 * - 检查失败保留上次可信结果：失败（异常或响应 `error`）时只记录错误，
 *   保留 `latestVersion` / `updateUrl` / `updateCheckedAt` / `hasUpdate`，
 *   并标注上次可信结果时间。
 * - 无适用发布与已是最新版严格区分：响应成功但 `androidVersion` 为空 →
 *   [UpdateStatus.NoApplicableRelease]（“暂未获取到适用版本”），绝不显示为最新版；
 *   只有拿到不为空的版本号且不比当前版本新，才是 [UpdateStatus.UpToDate]。
 * - 自动检查窗口：成功核实后 24 小时内前台/页面恢复不重复检查；失败不推进窗口。
 *   页面级轮询间隔由 [nextPollDelayMillis] 给出，成功后为 24 小时，失败后短重试。
 *
 * 线程模型：所有状态写入走 [MutableStateFlow] 的原子 `update`，且以请求代次
 * （generation）守卫迟到结果，调用方可在任意协程上调用。
 */
enum class UpdateStatus {
    /** 从未成功检查过。 */
    NotChecked,

    /** 正在检查（存在在飞请求）。 */
    Checking,

    /** 成功拿到版本号且不比当前版本新。 */
    UpToDate,

    /** 成功拿到比当前版本新的版本号。 */
    UpdateAvailable,

    /** 成功请求但服务端没有适用于本平台的发布信息。 */
    NoApplicableRelease,

    /** 本次检查失败；可信结果保留在独立字段中（见 [UpdateUiState.lastTrusted*]）。 */
    Failed,
}

data class UpdateUiState(
    val status: UpdateStatus = UpdateStatus.NotChecked,
    val checking: Boolean = false,
    /** 服务端返回的最新 Android 版本号（可信结果，失败时保持不变）。 */
    val latestVersion: String? = null,
    /** 与 [latestVersion] 同一次成功响应配套的下载地址（可信结果，失败时保持不变）。 */
    val updateUrl: String? = null,
    /** 上次成功检查的服务端时间（checkedAt）；失败时不变，即「上次可信结果时间」。 */
    val lastTrustedCheckedAt: String? = null,
    /** 本次检查的具体失败原因；成功检查时清空。 */
    val error: String? = null,
    /** 是否存在比当前版本新的版本（仅由可信结果派生）。 */
    val hasUpdate: Boolean = false,
) {
    /** 页面退出的兼容视图：checkedAt 只在成功时前进，失败保留上次可信值。 */
    val checkedAt: String? get() = lastTrustedCheckedAt
}

/** 检查一次更新所需的外界输入，由 `SettingsViewModel` 注入，便于单测替换。 */
class UpdateCheckerInputs(
    /** 当前应用版本名，如 `2026.12.1200`；与既有 `SettingsViewModel.isNewer` 同口径比较。 */
    val currentVersionProvider: () -> String,
    /** 当前服务器绑定代次；服务器切换后代次变化，用于丢弃迟到结果。 */
    val serverGenerationProvider: () -> Long,
    /** 调用既有接口 `GET /api/client/shell/latest`。 */
    val fetchLatest: suspend () -> UpdateLatestSnapshot,
)

data class UpdateLatestSnapshot(
    val androidVersion: String?,
    val androidUrl: String?,
    val checkedAt: String?,
    val error: String?,
)

class UpdateCoordinator(
    private val inputs: UpdateCheckerInputs,
) {
    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    /** 在飞检查（去重键）；非空时 [requestCheck] 直接返回同一实例。 */
    private var inFlight: Deferred<Unit>? = null

    /**
     * 测试专用接缝：一次响应完成客户端处理（[applyResult] 的全部状态改动或迟到丢弃）后同步回调。
     * [staleDropped] 表示该响应因代次不匹配被丢弃；生产默认未安装，不改变任何产品行为。
     */
    @Volatile
    internal var afterResultHandledForTest: ((staleDropped: Boolean) -> Unit)? = null

    /** 结果代次：每次新检查与每次服务器切换递增，迟到结果凭它被丢弃。 */
    private var generation: Long = 0L

    /** 上次成功核实的本机时间（24 小时自动检查窗口的起点）；失败不更新。 */
    private var lastSuccessAtMillis: Long? = null

    /**
     * 发起一次检查并返回其完成用的 [Deferred]。重复调用（手动按钮连点、页面恢复、
     * 自动轮询撞车）全部合并到同一次网络请求：已有在飞请求时返回原 [Deferred]。
     *
     * [scope] 应为 ViewModel 的 `viewModelScope`：离开页面不取消检查，返回后恢复同一任务。
     */
    fun requestCheck(scope: CoroutineScope): Deferred<Unit> {
        inFlight?.let { if (it.isActive) return it }
        val requestGeneration = ++generation
        val serverGeneration = inputs.serverGenerationProvider()
        _state.update { it.copy(status = UpdateStatus.Checking, checking = true, error = null) }
        val deferred = scope.async { runCheck(requestGeneration, serverGeneration) }
        inFlight = deferred
        deferred.invokeOnCompletion { if (inFlight === deferred) inFlight = null }
        return deferred
    }

    /**
     * 供页面轮询/恢复直接 await 的挂起入口：内部仍走 [requestCheck] 的去重，
     * 因此与手动按钮撞车时只等待同一请求，不会发出第二次请求。
     */
    suspend fun checkNow(scope: CoroutineScope) {
        requestCheck(scope).await()
    }

    /** 距离下一次自动检查还有多久：成功后 24 小时，失败后 5 分钟重试，其余情况立即。 */
    fun nextPollDelayMillis(nowMillis: Long = System.currentTimeMillis()): Long {
        val last = lastSuccessAtMillis
        return when (_state.value.status) {
            UpdateStatus.Failed -> AUTO_RETRY_DELAY_MS
            else -> {
                if (last == null) 0L
                else (last + AUTO_CHECK_WINDOW_MS - nowMillis).coerceAtLeast(0L)
            }
        }
    }

    /** 自动检查是否到期：24 小时窗口内返回 false（手动检查不受此限制）。 */
    fun isAutoCheckDue(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val last = lastSuccessAtMillis ?: return true
        return nowMillis - last >= AUTO_CHECK_WINDOW_MS
    }

    /**
     * 服务器已切换：作废在飞请求的迟到结果，并清空旧服务器的可信结果——
     * 更新信息必须继续与当前服务器和平台匹配，旧服务器的版本号不能留在当前页面。
     */
    fun resetForServerChange() {
        generation++
        inFlight = null
        lastSuccessAtMillis = null
        _state.value = UpdateUiState()
    }

    private suspend fun runCheck(requestGeneration: Long, serverGeneration: Long) {
        try {
            val snapshot = inputs.fetchLatest()
            applyResult(requestGeneration, serverGeneration, snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 网络/解析失败：保留上次可信结果，只在独立字段记本次原因。
            // 迟到失败同样零状态改动：不得干扰后来请求的进度与终态。
            if (!isCurrent(requestGeneration, serverGeneration)) return
            Timber.w(e, "update check failed")
            _state.update {
                it.copy(
                    status = UpdateStatus.Failed,
                    checking = false,
                    error = e.message ?: "检查更新失败，请重试。",
                )
            }
        }
    }

    private fun applyResult(
        requestGeneration: Long,
        serverGeneration: Long,
        snapshot: UpdateLatestSnapshot,
    ) {
        val staleDropped = !isCurrent(requestGeneration, serverGeneration)
        try {
            if (staleDropped) {
                // 迟到结果（期间已切换服务器或已发起更新的检查）：直接丢弃，绝不触碰当前状态。
                // 重点：若当前状态正属于后来启动的检查（例如 B 检查等待期间释放 A 的迟到响应），
                // A 不得把 B 的 Checking 改回 NotChecked、不得放开 B 的按钮或提前收口；
                // B 的进度与终态只由 B 自己的响应决定。不再用「状态仍在 Checking」回收，
                // 以免迟到响应误杀后来请求的加载状态。
                Timber.i("dropping stale update-check result request=$requestGeneration server=$serverGeneration")
                return
            }
            val serverError = snapshot.error?.takeIf { it.isNotBlank() }
            if (serverError != null) {
                // 服务端报告的读取错误同样保留可信结果；checkedAt 不因此前进。
                Timber.w("update check failed: $serverError")
                _state.update {
                    it.copy(
                        status = UpdateStatus.Failed,
                        checking = false,
                        error = serverError,
                    )
                }
                return
            }
            lastSuccessAtMillis = System.currentTimeMillis()
            val remoteVersion = snapshot.androidVersion?.trim()?.takeIf { it.isNotEmpty() }
            if (remoteVersion == null) {
                // 无适用发布 ≠ 已是最新版：清空不可信的旧下载入口，状态独立展示。
                _state.update {
                    it.copy(
                        status = UpdateStatus.NoApplicableRelease,
                        checking = false,
                        latestVersion = null,
                        updateUrl = null,
                        hasUpdate = false,
                        lastTrustedCheckedAt = snapshot.checkedAt ?: it.lastTrustedCheckedAt,
                        error = null,
                    )
                }
                return
            }
            val newer = isNewer(inputs.currentVersionProvider(), remoteVersion)
            _state.update {
                it.copy(
                    status = if (newer) UpdateStatus.UpdateAvailable else UpdateStatus.UpToDate,
                    checking = false,
                    latestVersion = remoteVersion,
                    updateUrl = snapshot.androidUrl,
                    hasUpdate = newer,
                    lastTrustedCheckedAt = snapshot.checkedAt ?: it.lastTrustedCheckedAt,
                    error = null,
                )
            }
        } finally {
            // 无论正常应用还是迟到丢弃，回调都发生在 applyResult 的所有状态处理之后；
            // 回归据此确认客户端已处理完旧服务器响应，而不是只看到服务端写回。
            afterResultHandledForTest?.invoke(staleDropped)
        }
    }

    private fun isCurrent(requestGeneration: Long, serverGeneration: Long): Boolean =
        requestGeneration == generation && inputs.serverGenerationProvider() == serverGeneration

    companion object {
        /** 自动检查窗口：距上次成功检查达到 24 小时才再次自动检查（L12 已确认）。 */
        const val AUTO_CHECK_WINDOW_MS: Long = 24L * 60 * 60 * 1000

        /** 自动检查失败后的短重试间隔；失败不打断当前操作，也不推进 24 小时窗口。 */
        const val AUTO_RETRY_DELAY_MS: Long = 5L * 60 * 1000

        /**
         * 版本比较口径与既有 `SettingsViewModel.isNewer` 一致：去掉 `v` 前缀与
         * `+`/`-` 构建后缀后比较最后一段整数 `N`；解析失败时按字符串比较。
         * 发布脚本的单调递增序号即以此为准，不改完整字符串排序。
         */
        fun isNewer(current: String?, remote: String?): Boolean {
            if (remote.isNullOrBlank()) return false
            if (current.isNullOrBlank()) return true
            fun parseN(v: String): Int? {
                val t = v.trim().trimStart('v', 'V')
                if (t.isEmpty()) return null
                val core = t.split("+", "-").firstOrNull()?.trim() ?: return null
                if (core.isEmpty()) return null
                return core.split(".").lastOrNull()?.toIntOrNull()
            }
            val rn = parseN(remote)
            val cn = parseN(current)
            if (rn != null && cn != null) return rn > cn
            return remote.trim() > current.trim()
        }
    }
}
