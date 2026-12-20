package com.pim.app.ui.shell

import com.pim.core.settings.PimServerEndpoints
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/*
 * PW-07a 实施（唯一规格 remediation/native-embed/reviewed-spec.md §3）。
 *
 * 只依赖 OkHttp `HttpUrl` 与 `java.time`。按顺序 R0–R9，任一条失败即 `Skip`：
 * Skip 对 WebView 返回 null，不附带令牌，不发起上游请求。R10 返回的 `Proxy.url`
 * 必须是**同一次** `rawUrl.toHttpUrlOrNull()` 得到的那个对象（执行层只发这个对象）。
 *
 * trustedOrigin 由调用方每次请求现算（`PimServerEndpoints.from(getBaseUrl()).trustedOrigin`），
 * 本对象不缓存任何跨请求状态、不读会话、不读设置。
 */
sealed interface EmbedRequestDecision {
    /** R0–R9 任一条失败：对 WebView 返回 null，不附带令牌，不发起上游请求。 */
    data object Skip : EmbedRequestDecision

    /** R10：执行层只发这个对象里的 HttpUrl。 */
    data class Proxy(val url: HttpUrl) : EmbedRequestDecision
}

object EmbedRequestAllowlist {

    private const val TODAY_DOCUMENT_PATH = "/embed/android/today"
    private const val TRACKS_DOCUMENT_PATH = "/embed/android/tracks"
    private const val TASKS_DOCUMENT_PATH = "/tasks"
    private const val CALENDAR_DOCUMENT_PATH = "/calendar"

    private const val OVERVIEW_PATH = "/api/v1/mobile/location/analytics/overview"
    private const val TRACKS_PATH = "/api/v1/mobile/location/analytics/tracks"
    private const val SUMMARY_PATH = "/api/v1/mobile/summary"
    private const val AUTH_ME_PATH = "/api/v1/auth/me"
    private const val CALENDAR_CALENDARS_PATH = "/api/v1/calendar/calendars"
    private const val CALENDAR_TASK_BOOKS_PATH = "/api/v1/calendar/task-books"
    private const val CALENDAR_TASKS_PATH = "/api/v1/calendar/tasks"
    private const val CALENDAR_EVENTS_PATH = "/api/v1/calendar/events"
    private const val CALENDAR_LAYERS_PATH = "/api/v1/calendar/layers"

    private const val DATE_PARAMETER = "date"

    private val CALENDAR_TASK_ITEM = Regex("^/api/v1/calendar/tasks/[^/]+$")
    private val CALENDAR_TASK_ITEM_PART = Regex("^/api/v1/calendar/tasks/[^/]+/(segments|timer)$")
    private val CALENDAR_EVENT_ITEM = Regex("^/api/v1/calendar/events/[^/]+$")

    /** 严格日历日：长度 10、第 5 与第 8 字符是 `-`，且 STRICT 解析成功。 */
    private val STRICT_ISO_DATE: DateTimeFormatter =
        DateTimeFormatter.ISO_LOCAL_DATE.withResolverStyle(ResolverStyle.STRICT)

    /**
     * Resolve the document context that may authorize embedded requests before WebView starts
     * loading the document. This uses the same trusted-origin and exact-path rules as Referer.
     */
    fun authorizedMainDocumentPath(rawUrl: String?, trustedOrigin: String?): String? {
        val trusted = trustedOrigin ?: return null
        val url = rawUrl?.toHttpUrlOrNull() ?: return null
        if (url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) return null
        val urlOrigin = runCatching { PimServerEndpoints.trustedOriginOf(url) }.getOrNull()
            ?: return null
        if (urlOrigin != trusted) return null
        return url.encodedPath.takeIf(::isEmbedDocumentPath)
    }

    fun decide(
        isForMainFrame: Boolean,
        method: String,
        rawUrl: String,
        requestHeaders: Map<String, List<String>>,
        trustedOrigin: String?,
        mainDocumentPath: String?
    ): EmbedRequestDecision {
        // R0：主框架导航仍走现有 shouldOverrideUrlLoading + decidePimWebNavigation。
        if (isForMainFrame) return EmbedRequestDecision.Skip

        // R1：method 逐字等于 GET。
        if (method != "GET") return EmbedRequestDecision.Skip

        // R2：URL 必须能解析成 HttpUrl（非 http/https、畸形串都在这里失败）。
        val url = rawUrl.toHttpUrlOrNull() ?: return EmbedRequestDecision.Skip

        // R3：userinfo 不放行。
        if (url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) {
            return EmbedRequestDecision.Skip
        }

        // R4：fragment 不放行。
        if (url.fragment != null) return EmbedRequestDecision.Skip

        // R5：请求 origin 必须等于本次 trustedOrigin（现算，不缓存）。
        val trusted = trustedOrigin ?: return EmbedRequestDecision.Skip
        val requestOrigin = runCatching { PimServerEndpoints.trustedOriginOf(url) }.getOrNull()
            ?: return EmbedRequestDecision.Skip
        if (requestOrigin != trusted) return EmbedRequestDecision.Skip

        // R6：Referer 必须恰好一个大小写不敏感匹配的头值，且是两条 embed 文档路径之一。
        val refererDocumentPath = trustedEmbedDocumentPath(requestHeaders, trusted)
            ?: return EmbedRequestDecision.Skip

        // R7：Origin 缺失放行；存在时必须恰好一个头值且逐字等于 trustedOrigin。
        if (!originHeaderIsAllowed(requestHeaders, trusted)) return EmbedRequestDecision.Skip

        // R8：主文档快照必须与 Referer 同属一个文档类别（legacy 内部今日/轨迹
        // 互通，host 内部任务/日历互通；跨类别不匹配整次 Skip）。
        if (mainDocumentPath == null || !isEmbedDocumentPath(mainDocumentPath)) {
            return EmbedRequestDecision.Skip
        }
        val sameCategory =
            (isLegacyEmbedDocumentPath(refererDocumentPath) &&
                isLegacyEmbedDocumentPath(mainDocumentPath)) ||
                (isHostDocumentPath(refererDocumentPath) &&
                    isHostDocumentPath(mainDocumentPath))
        if (!sameCategory) {
            return EmbedRequestDecision.Skip
        }

        // R9：按文档类别分发——legacy 文档仅旧三条，host 文档仅新增同源 GET。
        val allowed = if (isLegacyEmbedDocumentPath(refererDocumentPath)) {
            legacyOperationIsAllowed(url)
        } else {
            hostOperationIsAllowed(url)
        }
        if (!allowed) return EmbedRequestDecision.Skip

        // R10：执行层只发判定时这一个 canonical HttpUrl。
        return EmbedRequestDecision.Proxy(url)
    }

    private fun isEmbedDocumentPath(path: String): Boolean =
        isLegacyEmbedDocumentPath(path) || isHostDocumentPath(path)

    private fun isLegacyEmbedDocumentPath(path: String): Boolean =
        path == TODAY_DOCUMENT_PATH || path == TRACKS_DOCUMENT_PATH

    private fun isHostDocumentPath(path: String): Boolean =
        path == TASKS_DOCUMENT_PATH || path == CALENDAR_DOCUMENT_PATH

    private fun headerValues(requestHeaders: Map<String, List<String>>, name: String): List<String> =
        requestHeaders.entries
            .filter { it.key.equals(name, ignoreCase = true) }
            .flatMap { it.value }

    private fun trustedEmbedDocumentPath(
        requestHeaders: Map<String, List<String>>,
        trustedOrigin: String
    ): String? {
        val values = headerValues(requestHeaders, "referer")
        if (values.size != 1) return null
        val raw = values.first()
        if (raw.isBlank()) return null
        return authorizedMainDocumentPath(raw, trustedOrigin)
    }

    private fun originHeaderIsAllowed(
        requestHeaders: Map<String, List<String>>,
        trustedOrigin: String
    ): Boolean {
        val values = headerValues(requestHeaders, "origin")
        if (values.isEmpty()) return true
        if (values.size != 1) return false
        return values.first() == trustedOrigin
    }

    private fun legacyOperationIsAllowed(url: HttpUrl): Boolean {
        val path = url.encodedPath
        return when (path) {
            OVERVIEW_PATH, TRACKS_PATH -> url.encodedQuery == null
            SUMMARY_PATH -> {
                if (url.encodedQuery == null) return false
                if (url.querySize != 1) return false
                if (url.queryParameterName(0) != DATE_PARAMETER) return false
                val value = url.queryParameter(DATE_PARAMETER) ?: return false
                isStrictCalendarDay(value)
            }
            else -> false
        }
    }

    private fun hostOperationIsAllowed(url: HttpUrl): Boolean {
        val path = url.encodedPath
        return when {
            path == AUTH_ME_PATH ||
                path == CALENDAR_TASK_BOOKS_PATH -> url.encodedQuery == null
            path == CALENDAR_CALENDARS_PATH -> calendarsQueryIsAllowed(url)
            path == CALENDAR_TASKS_PATH -> tasksListQueryIsAllowed(url)
            path == CALENDAR_EVENTS_PATH -> eventsListQueryIsAllowed(url)
            path == CALENDAR_LAYERS_PATH -> layersQueryIsAllowed(url)
            CALENDAR_TASK_ITEM_PART.matches(path) -> {
                isWellFormedEncodedPathId(url, pathSegment(path, 4)) && url.encodedQuery == null
            }
            CALENDAR_TASK_ITEM.matches(path) -> {
                isWellFormedEncodedPathId(url, pathSegment(path, 4)) && url.encodedQuery == null
            }
            CALENDAR_EVENT_ITEM.matches(path) -> {
                isWellFormedEncodedPathId(url, pathSegment(path, 4)) && url.encodedQuery == null
            }
            else -> false
        }
    }

    private fun pathSegment(encodedPath: String, index: Int): String =
        encodedPath.split('/').getOrElse(index) { "" }

    private fun isWellFormedEncodedPathId(url: HttpUrl, encodedSegment: String): Boolean {
        // OkHttp keeps %XX normalized in encodedPath; the decoded segment is
        // the authority for shape decisions (reserved words, embedded slashes).
        val decodedSegment = url.pathSegments.getOrNull(4) ?: return false
        if (encodedSegment.contains('%') &&
            percentDecodeSegment(encodedSegment) != decodedSegment
        ) {
            return false
        }
        if (decodedSegment.contains('/')) return false
        return isWellFormedPathId(decodedSegment)
    }

    private fun percentDecodeSegment(segment: String): String? {
        val bytes = mutableListOf<Byte>()
        var index = 0
        while (index < segment.length) {
            val current = segment[index]
            if (current == '%') {
                if (index + 2 >= segment.length) return null
                val hex = segment.substring(index + 1, index + 3)
                val byte = hex.toIntOrNull(16) ?: return null
                bytes.add(byte.toByte())
                index += 3
            } else {
                bytes.addAll(current.toString().toByteArray(Charsets.UTF_8).toList())
                index += 1
            }
        }
        return runCatching { String(bytes.toByteArray(), Charsets.UTF_8) }.getOrNull()
    }

    private fun isWellFormedPathId(segment: String): Boolean {
        if (segment.isEmpty()) return false
        if (segment.startsWith('.')) return false
        if (segment.contains('%')) return false
        if (segment in RESERVED_PATH_IDS) return false
        return PLAIN_PATH_ID_TEXT.matches(segment)
    }

    private fun calendarsQueryIsAllowed(url: HttpUrl): Boolean {
        if (url.encodedQuery == null) return true
        if (url.querySize != 1 || url.queryParameterName(0) != "kind") return false
        val kind = url.queryParameter("kind") ?: return false
        return kind == "calendar" || kind == "task"
    }

    private fun tasksListQueryIsAllowed(url: HttpUrl): Boolean {
        val allowedNames = TASKS_LIST_PARAMS
        val seen = mutableSetOf<String>()
        for (index in 0 until url.querySize) {
            val name = url.queryParameterName(index)
            if (name !in allowedNames) return false
            if (name != "status" && !seen.add(name)) return false
            val value = url.queryParameterValues(name).singleOrNull() ?: return false
            if (!taskListValueIsAllowed(name, value)) return false
        }
        return true
    }

    private fun taskListValueIsAllowed(name: String, value: String): Boolean {
        return when (name) {
            "inbox" -> value == "true" || value == "false"
            "priority" -> value.toIntOrNull()?.let { it in 0..3 } == true
            "page" -> value.toIntOrNull()?.let { it >= 1 } == true
            "pageSize" -> value.toIntOrNull()?.let { it in 1..500 } == true
            "plannedFrom", "plannedTo", "dueFrom", "dueTo" -> isStrictCalendarDay(value)
            "search" -> value.isNotEmpty() && value.length <= 200 && value.none { it.isISOControl() }
            "calendarId", "taskBookId", "status" ->
                value.isNotEmpty() && PLAIN_PATH_ID_TEXT.matches(value)
            else -> false
        }
    }

    private fun eventsListQueryIsAllowed(url: HttpUrl): Boolean {
        val seen = mutableSetOf<String>()
        for (index in 0 until url.querySize) {
            val name = url.queryParameterName(index)
            if (name !in EVENTS_LIST_PARAMS) return false
            if (!seen.add(name)) return false
        }
        val start = url.queryParameter("start") ?: return false
        val end = url.queryParameter("end") ?: return false
        if (!isStrictDateOrDateTimeValue(start) || !isStrictDateOrDateTimeValue(end)) return false
        val page = url.queryParameter("page")
        if (page != null && page.toIntOrNull()?.let { it >= 1 } != true) return false
        val pageSize = url.queryParameter("pageSize")
        if (pageSize != null && pageSize.toIntOrNull()?.let { it in 1..500 } != true) return false
        return true
    }

    private fun layersQueryIsAllowed(url: HttpUrl): Boolean {
        val seen = mutableSetOf<String>()
        for (index in 0 until url.querySize) {
            val name = url.queryParameterName(index)
            if (name !in LAYERS_PARAMS) return false
            if (!seen.add(name)) return false
        }
        val start = url.queryParameter("start") ?: return false
        val end = url.queryParameter("end") ?: return false
        if (!isStrictDateOrDateTimeValue(start) || !isStrictDateOrDateTimeValue(end)) return false
        val layers = url.queryParameter("layers")
        if (layers != null && !layersValueIsAllowed(layers)) return false
        val outlookOnly = url.queryParameter("outlookOnly")
        if (outlookOnly != null && outlookOnly != "true" && outlookOnly != "false") return false
        return true
    }

    private fun layersValueIsAllowed(value: String): Boolean {
        if (value.isEmpty() || value.length > 512) return false
        return value.split(',').all { token ->
            PLAIN_PATH_ID_TEXT.matches(token)
        }
    }

    private fun isStrictDateOrDateTimeValue(value: String): Boolean {
        if (value.length < 10) return false
        if (!isStrictCalendarDay(value.substring(0, 10))) return false
        if (value.length == 10) return true
        if (value[10] != 'T') return false
        val rest = value.substring(11)
        return rest.isNotEmpty() && rest.none { it.isISOControl() } && rest.endsWith("Z")
    }

    private val RESERVED_PATH_IDS = setOf("batch-delete")
    private val PLAIN_PATH_ID_TEXT = Regex("^[A-Za-z0-9._~-]+$")
    private val TASKS_LIST_PARAMS = setOf(
        "inbox", "search", "calendarId", "taskBookId", "status",
        "priority", "plannedFrom", "plannedTo", "dueFrom", "dueTo", "page", "pageSize",
    )
    private val EVENTS_LIST_PARAMS = setOf("start", "end", "page", "pageSize")
    private val LAYERS_PARAMS = setOf("start", "end", "layers", "outlookOnly")

    private fun isStrictCalendarDay(value: String): Boolean {
        if (value.length != 10) return false
        if (value[4] != '-' || value[7] != '-') return false
        return runCatching { LocalDate.parse(value, STRICT_ISO_DATE) }.isSuccess
    }
}
