package com.pim.app.notes

import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.network.ApiService
import java.io.IOException

/**
 * Q07 按需读取：只下载调用方指定的一个清单文件（照片、手写预览或单个录音分块），
 * 并在返回前核对清单长度和 SHA-256。它不下载同版本其他文件，也不把整版恢复伪装成
 * 按需读取。
 */
internal class CloudMaterialReader(
    private val api: ApiService,
    private val checkCurrent: () -> Unit = {},
    private val maxFileBytes: Long = MAX_FILE_BYTES,
) {
    data class ReadFile(
        val path: String,
        val sha256: String,
        val sizeBytes: Long,
        val bytes: ByteArray,
    )

    suspend fun read(version: NoteMaterialVersionDto, path: String): ReadFile {
        require(safeMaterialPath(path)) { "云端材料路径非法" }
        val manifest = NoteJson.decodeFromString<NoteMaterialManifest>(version.manifestJson)
        val input = NoteJson.decodeFromString<NoteMaterialInput>(version.inputJson)
        require(input.id == version.upload.versionId && input.document.id == version.upload.noteId &&
            manifest.versionId == version.upload.versionId && manifest.noteId == version.upload.noteId &&
            manifest.inputSha256 == materialDigest(version.inputJson)) {
            "云端版本正文与清单不一致"
        }
        val index = manifest.files.indexOfFirst { it.path == path }
        require(index >= 0) { "云端版本清单没有该材料：$path" }
        val descriptor = manifest.files[index]
        require(descriptor.sizeBytes in 0..maxFileBytes) { "云端材料超过单文件按需读取上限" }
        val response = api.downloadNoteMaterialFile(version.upload.versionId, index)
        checkCurrent()
        if (!response.isSuccessful) throw IOException("云端材料单文件下载失败 (${response.code()})")
        val bytes = response.body()?.bytes() ?: throw IOException("云端材料单文件内容为空")
        require(bytes.size.toLong() == descriptor.sizeBytes) { "云端材料单文件长度与清单不一致：$path" }
        require(materialDigest(bytes.inputStream()) == descriptor.sha256) {
            "云端材料单文件摘要与清单不一致：$path"
        }
        checkCurrent()
        return ReadFile(path, descriptor.sha256, descriptor.sizeBytes, bytes)
    }

    private fun safeMaterialPath(path: String) = path.isNotBlank() && !path.startsWith('/') &&
        !path.contains('\\') && path.split('/').all { it.isNotBlank() && it != "." && it != ".." }

    private companion object {
        const val MAX_FILE_BYTES = 64L * 1024 * 1024
    }
}
