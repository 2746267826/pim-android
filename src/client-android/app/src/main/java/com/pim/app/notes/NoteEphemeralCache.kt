package com.pim.app.notes

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable

/**
 * Q07 独立临时缓存。播放器副本、照片缩略图和页面恢复游标只放在 `cacheDir`，
 * 与 `noBackupFilesDir` 中的持久正文、固定版本、录音、编辑历史和共享 Blob 分离。
 * 清理这里永远不应触碰持久材料；任何删除失败都保留具体路径和可重试结果。
 */
class NoteEphemeralCache private constructor(private val root: File) {
    enum class Bucket(val directoryName: String) {
        Player("player"),
        Thumbnails("thumbnails"),
        PageRestore("page-restore"),
    }

    @Serializable
    data class PageRestore(
        val noteId: String,
        val blockId: String,
        val offset: Int,
        val savedAtMillis: Long,
    )

    data class Stats(
        val playerFiles: Int = 0,
        val playerBytes: Long = 0,
        val thumbnailFiles: Int = 0,
        val thumbnailBytes: Long = 0,
        val pageRestoreFiles: Int = 0,
        val pageRestoreBytes: Long = 0,
    ) {
        val files: Int get() = playerFiles + thumbnailFiles + pageRestoreFiles
        val bytes: Long get() = playerBytes + thumbnailBytes + pageRestoreBytes
    }

    data class ClearResult(
        val deletedFiles: Int,
        val deletedBytes: Long,
        val failures: List<String>,
        val remainingFiles: Int,
        val remainingBytes: Long,
    ) {
        val succeeded: Boolean get() = failures.isEmpty() && remainingFiles == 0
    }

    fun stats(): Stats = Stats(
        playerFiles = files(Bucket.Player).size,
        playerBytes = bytes(Bucket.Player),
        thumbnailFiles = files(Bucket.Thumbnails).size,
        thumbnailBytes = bytes(Bucket.Thumbnails),
        pageRestoreFiles = files(Bucket.PageRestore).size,
        pageRestoreBytes = bytes(Bucket.PageRestore),
    )

    /** Copy a recording segment into the player cache and return the stable cache file. */
    fun playerFile(recordingId: String, segment: Int, source: java.io.File): File {
        require(validId(recordingId) && segment > 0)
        require(source.isFile) { "录音源文件不存在" }
        val key = digest("$recordingId:$segment:${source.name}:${source.length()}:${source.lastModified()}")
        val target = File(bucket(Bucket.Player), "$key.wav")
        if (target.isFile && target.length() == source.length()) return target
        val temp = File(target.parentFile, ".$key.tmp")
        try {
            source.copyTo(temp, overwrite = true)
            check(temp.renameTo(target)) { "无法发布播放器缓存" }
        } finally {
            if (temp.exists()) temp.delete()
        }
        return target
    }

    /** Render a bounded thumbnail into the cache. Null means the source is not a decodable image. */
    fun thumbnailFor(source: java.io.File): File? {
        if (!source.isFile) return null
        val key = digest("${source.absolutePath}:${source.length()}:${source.lastModified()}")
        val target = File(bucket(Bucket.Thumbnails), "$key.jpg")
        if (target.isFile && target.length() > 0) return target
        val bitmap = runCatching { NoteFileStore.photoPreview(source, maxSize = 400) }.getOrNull() ?: return null
        val temp = File(target.parentFile, ".$key.tmp")
        try {
            temp.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output))
            }
            check(temp.renameTo(target)) { "无法发布缩略图缓存" }
            return target
        } finally {
            bitmap.recycle()
            if (temp.exists()) temp.delete()
        }
    }

    fun savePageRestore(noteId: String, blockId: String, offset: Int) {
        require(validId(noteId) && validId(blockId) && offset >= 0)
        val value = PageRestore(noteId, blockId, offset, System.currentTimeMillis())
        val target = File(bucket(Bucket.PageRestore), "$noteId.json")
        val temp = File(target.parentFile, ".$noteId.tmp")
        try {
            temp.writeText(NoteJson.encodeToString(PageRestore.serializer(), value), Charsets.UTF_8)
            check(temp.renameTo(target)) { "无法发布页面恢复缓存" }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    fun pageRestore(noteId: String): PageRestore? {
        if (!validId(noteId)) return null
        val file = File(bucket(Bucket.PageRestore), "$noteId.json")
        if (!file.isFile) return null
        return runCatching {
            NoteJson.decodeFromString(PageRestore.serializer(), file.readText(Charsets.UTF_8))
                .takeIf { it.noteId == noteId && validId(it.blockId) && it.offset >= 0 }
        }.getOrNull()
    }

    fun removePageRestore(noteId: String) {
        if (!validId(noteId)) return
        File(bucket(Bucket.PageRestore), "$noteId.json").delete()
    }

    fun clear(): ClearResult {
        val before = stats()
        var deletedFiles = 0
        var deletedBytes = 0L
        val failures = mutableListOf<String>()
        Bucket.values().forEach { bucket ->
            files(bucket).forEach { file ->
                val size = file.length()
                val deleted = deletionOverrideForTest?.invoke(file) ?: file.delete()
                if (deleted) {
                    deletedFiles++
                    deletedBytes += size
                } else {
                    failures += "${bucket.directoryName}/${file.name}"
                }
            }
            bucketDirectory(bucket).delete()
        }
        val after = stats()
        return ClearResult(
            deletedFiles = deletedFiles,
            deletedBytes = deletedBytes,
            failures = failures.take(32),
            remainingFiles = after.files,
            remainingBytes = after.bytes,
        ).also {
            if (it.succeeded) {
                // Defensive: only empty bucket directories are removed; persistent roots are elsewhere.
                root.delete()
            } else {
                check(before.bytes >= after.bytes)
            }
        }
    }

    private fun files(bucket: Bucket): List<File> = bucketDirectory(bucket).listFiles()
        .orEmpty()
        .filter { it.isFile }
        .sortedBy { it.name }

    private fun bytes(bucket: Bucket): Long = files(bucket).sumOf { it.length() }

    private fun bucket(bucket: Bucket): File =
        bucketDirectory(bucket).apply { check(isDirectory || mkdirs()) { "无法创建临时缓存目录" } }

    private fun bucketDirectory(bucket: Bucket) = File(root, bucket.directoryName)

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun validId(value: String) = runCatching { java.util.UUID.fromString(value).toString() == value }
        .getOrDefault(false)

    companion object {
        /**
         * 仅隔离验收使用的删除故障注入。设置页和测试必须命中同一个缓存实例背后的
         * 同一份注入状态；生产默认值始终为 null。
         */
        @Volatile
        internal var deletionOverrideForTest: ((File) -> Boolean)? = null

        fun at(context: Context): NoteEphemeralCache =
            NoteEphemeralCache(File(context.cacheDir, "note-ephemeral"))

        internal fun at(root: File): NoteEphemeralCache = NoteEphemeralCache(root)
    }
}
