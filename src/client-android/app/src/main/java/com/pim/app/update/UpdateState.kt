package com.pim.app.update

import java.net.URI

enum class UpdateCheckOutcome {
    NotChecked,
    Checking,
    UpToDate,
    UpdateAvailable,
    NoApplicableRelease,
    Failed,
}

enum class UpdateDownloadState {
    Idle,
    Downloading,
    Verifying,
    ReadyToInstall,
    Failed,
}

data class UpdateTask(
    val targetVersion: String? = null,
    val sourceUrl: String? = null,
    val serverIdentity: String? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val state: UpdateDownloadState = UpdateDownloadState.Idle,
    val error: String? = null,
    val sha256: String? = null,
)

data class UpdateUiState(
    val outcome: UpdateCheckOutcome = UpdateCheckOutcome.NotChecked,
    val currentVersion: String = "unknown",
    val latestVersion: String? = null,
    val downloadUrl: String? = null,
    val checkedAt: String? = null,
    val lastTrustedOutcome: UpdateCheckOutcome? = null,
    val lastTrustedCheckedAt: String? = null,
    val lastTrustedLatestVersion: String? = null,
    val error: String? = null,
    val task: UpdateTask = UpdateTask(),
)

internal const val UPDATE_CHECK_INTERVAL_MILLIS = 24 * 60 * 60 * 1_000L

/**
 * A successful platform lookup advances the automatic-check window. Failures do not call
 * [recordSuccess], so they leave the previous success timestamp — and the next due time —
 * untouched.
 */
internal data class UpdateCheckSchedule(val lastSuccessfulAtMillis: Long = 0L) {
    fun isDue(nowMillis: Long, force: Boolean = false): Boolean {
        if (force || lastSuccessfulAtMillis <= 0L) return true
        val age = nowMillis - lastSuccessfulAtMillis
        return age < 0L || age >= UPDATE_CHECK_INTERVAL_MILLIS
    }

    fun recordSuccess(nowMillis: Long): UpdateCheckSchedule =
        UpdateCheckSchedule(lastSuccessfulAtMillis = nowMillis)
}

/**
 * A failed refresh keeps the last successful result, but the failure itself must remain the
 * user-visible state. This resolves what that trusted result said without letting a network
 * error turn an older release into an unqualified "up to date" claim.
 */
fun UpdateUiState.displayOutcome(): UpdateCheckOutcome {
    if (outcome != UpdateCheckOutcome.Failed) return outcome
    val trusted = lastTrustedLatestVersion
    if (trusted != null && !isNewerRelease(currentVersion, trusted)) {
        return UpdateCheckOutcome.UpToDate
    }
    lastTrustedOutcome?.let { return it }
    trusted ?: return UpdateCheckOutcome.Failed
    return when {
        downloadUrl != null -> UpdateCheckOutcome.UpdateAvailable
        else -> UpdateCheckOutcome.Failed
    }
}

/**
 * A download is only offered when the resolved release is both newer than this install and
 * has a source that passed the publish-host check. On a failed refresh, the previous trusted
 * release remains eligible, but only when it is still newer than the current version.
 */
fun UpdateUiState.hasAvailableUpdate(): Boolean {
    if (outcome == UpdateCheckOutcome.Failed &&
        (lastTrustedOutcome != UpdateCheckOutcome.UpdateAvailable ||
            latestVersion != lastTrustedLatestVersion)
    ) {
        return false
    }
    val target = latestVersion ?: return false
    if (downloadUrl == null) return false
    if (!isNewerRelease(currentVersion, target)) return false
    return when (outcome) {
        UpdateCheckOutcome.UpdateAvailable -> true
        UpdateCheckOutcome.Failed -> {
            lastTrustedLatestVersion != null &&
                isNewerRelease(currentVersion, target)
        }
        else -> false
    }
}

/**
 * The release flow has used the final numeric segment as a monotonically increasing build
 * number. Parse only that documented shape; do not invent a semantic-version ordering.
 */
fun parseReleaseSequence(value: String?): Int? {
    val text = value?.trim()?.trimStart('v', 'V') ?: return null
    if (text.isEmpty()) return null
    val core = text.split('+', '-').first().trim()
    if (core.isEmpty()) return null
    val parts = core.split('.')
    if (parts.size < 2) return null
    if (!parts.dropLast(1).all { it.isNotEmpty() && it.all(Char::isDigit) }) return null
    return parts.last().toIntOrNull()
}

fun isNewerRelease(current: String?, remote: String?): Boolean {
    val remoteN = parseReleaseSequence(remote) ?: return false
    val currentN = parseReleaseSequence(current) ?: return true
    return remoteN > currentN
}

fun releaseVersionProblem(current: String?, remote: String?): String? {
    if (remote.isNullOrBlank()) return "服务器未提供 Android 版本号。"
    if (parseReleaseSequence(remote) == null) {
        return "服务器返回的 Android 版本号“$remote”无法解析。"
    }
    if (parseReleaseSequence(current) == null) {
        return "当前安装版本“${current ?: "unknown"}”无法解析。"
    }
    return null
}

private const val RELEASE_REPOSITORY_PATH =
    "/2746267826/pim-android/releases/download/"

fun validateReleaseUrl(raw: String?): String? {
    val uri = parseHttpsUri(raw) ?: return null
    val host = uri.host?.lowercase() ?: return null
    if (host != "github.com" && host != "www.github.com") return null
    if (!uri.path.orEmpty().startsWith(RELEASE_REPOSITORY_PATH, ignoreCase = true)) return null
    return raw?.trim()
}

/**
 * GitHub release downloads redirect to a GitHub-controlled asset host. Redirects may change
 * the host, but never the HTTPS requirement or the GitHub-owned host boundary.
 */
fun validateReleaseRedirectUrl(raw: String?): String? {
    val uri = parseHttpsUri(raw) ?: return null
    val host = uri.host?.lowercase() ?: return null
    val trustedHost = host == "github.com" ||
        host == "www.github.com" ||
        host.endsWith(".github.com") ||
        host.endsWith(".githubusercontent.com")
    return raw?.trim()?.takeIf { trustedHost }
}

private fun parseHttpsUri(raw: String?): URI? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (!uri.isAbsolute || uri.scheme != "https") return null
    return uri
}
