package com.pim.app.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Singleton
class UpdateDownloader @Inject constructor(@ApplicationContext private val context: Context) {
    @Volatile
    private var active: HttpURLConnection? = null

    fun cancel() {
        val connection = active
        active = null
        runCatching { connection?.disconnect() }
    }

    suspend fun download(
        url: String,
        expectedVersion: String,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        validateReleaseUrl(url) ?: error("下载地址不是可接受的 HTTPS 发布来源")
        val fileVersion = expectedVersion.filter { it.isLetterOrDigit() || it in "._+-" }
            .ifBlank { "update" }
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(directory, "pim-android-$fileVersion.apk")
        val partial = File(directory, "$fileVersion.apk.part").apply { delete() }
        var connection: HttpURLConnection? = null
        try {
            var requestUrl = url
            var redirects = 0
            while (true) {
                val current = (URL(requestUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "PIM-Android")
                    setRequestProperty("Accept", "application/vnd.android.package-archive,application/octet-stream")
                }
                connection = current
                active = current
                val code = current.responseCode
                if (code in 300..399) {
                    val location = current.getHeaderField("Location")
                        ?: error("下载重定向缺少目标地址")
                    val next = runCatching { URL(current.url, location).toString() }
                        .getOrElse { error("下载重定向地址无法解析") }
                    current.disconnect()
                    if (++redirects > 5) error("下载重定向次数过多")
                    validateReleaseRedirectUrl(next)
                        ?: error("下载被重定向到非发布来源，已停止")
                    requestUrl = next
                    continue
                }
                if (code !in 200..299) error("下载失败（HTTP $code）")
                validateReleaseRedirectUrl(current.url.toString())
                    ?: error("下载被重定向到非发布来源，已停止")
                val total = current.contentLengthLong
                current.inputStream.use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var downloaded = 0L
                        var lastReported = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastReported >= 256 * 1024 || downloaded == total) {
                                lastReported = downloaded
                                onProgress(downloaded, total)
                            }
                        }
                        output.fd.sync()
                    }
                }
                if (total >= 0 && partial.length() != total) {
                    error("下载不完整：收到 ${partial.length()} / $total 字节")
                }
                break
            }
            target.delete()
            if (!partial.renameTo(target)) error("下载文件无法保存")
            target
        } catch (error: Exception) {
            partial.delete()
            if (error is CancellationException) throw error
            throw error
        } finally {
            if (active === connection) active = null
            runCatching { connection?.disconnect() }
        }
    }

    fun delete(file: File) {
        runCatching { file.delete() }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * The current API does not expose a release digest or versionCode. Verify the parts that
     * are available locally: the archive must parse as this application's package and carry
     * the version that the server named. The system installer still performs the final
     * signature and upgrade checks.
     */
    fun verifyPackage(file: File, expectedVersion: String): String? {
        val pm = context.packageManager
        val archive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(file.absolutePath, 0)
        } ?: return "下载的文件不是可解析的 Android 安装包。"
        if (archive.packageName != context.packageName) {
            return "安装包包名与本应用不一致，已停止安装。"
        }
        if (archive.versionName != expectedVersion) {
            return "安装包版本 ${archive.versionName ?: "unknown"} 与服务器版本 $expectedVersion 不一致，已停止安装。"
        }
        return null
    }
}
