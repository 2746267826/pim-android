package com.pim.app.notes

import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.contract.NoteMaterialVersionDtoApiResponse
import com.pim.core.network.ApiService
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudMaterialReaderTest {
    @Test fun downloadsOnlyTheRequestedManifestIndexAndVerifiesSha256() = runBlocking {
        val fixture = fixture()
        val reader = CloudMaterialReader(fixture.api)

        val read = reader.read(fixture.version, fixture.photoPath)

        assertArrayEquals(fixture.photoBytes, read.bytes)
        assertEquals(fixture.photoPath, read.path)
        assertEquals(materialDigest(fixture.photoBytes.inputStream()), read.sha256)
        assertEquals(mapOf(fixture.photoIndex to 1), fixture.downloads)
        assertTrue("未请求正文或其他文件", fixture.downloads.keys == setOf(fixture.photoIndex))
    }

    @Test fun corruptSingleFileIsRejectedBeforeItCanBeInstalled() = runBlocking {
        val fixture = fixture(corruptPhoto = true)
        val reader = CloudMaterialReader(fixture.api)
        var failed = false
        try {
            reader.read(fixture.version, fixture.photoPath)
        } catch (error: IllegalArgumentException) {
            failed = true
            assertTrue(error.message.orEmpty().contains("摘要"))
        }
        assertTrue("损坏的单文件必须被拒绝", failed)
    }

    @Test fun accountOrServerSwitchDuringDownloadCancelsTheResult() = runBlocking {
        var generation = 0
        val fixture = fixture(onDownload = { generation = 1 })
        val reader = CloudMaterialReader(fixture.api, checkCurrent = {
            check(generation == 0) { "账号或服务器已切换" }
        })
        var failed = false
        try {
            reader.read(fixture.version, fixture.photoPath)
        } catch (error: IllegalStateException) {
            failed = true
            assertTrue(error.message.orEmpty().contains("已切换"))
        }
        assertTrue("切换账号后不得返回材料", failed)
    }

    @Test fun missingManifestPathIsNotFetched() = runBlocking {
        val fixture = fixture()
        var failed = false
        try {
            CloudMaterialReader(fixture.api).read(fixture.version, "assets/not-in-manifest.png")
        } catch (error: IllegalArgumentException) {
            failed = true
            assertTrue(error.message.orEmpty().contains("没有该材料"))
        }
        assertTrue(failed)
        assertTrue(fixture.downloads.isEmpty())
    }

    private data class Fixture(
        val version: NoteMaterialVersionDto,
        val api: ApiService,
        val photoPath: String,
        val photoIndex: Int,
        val photoBytes: ByteArray,
        val downloads: MutableMap<Int, Int>,
    )

    private fun fixture(corruptPhoto: Boolean = false, onDownload: () -> Unit = {}): Fixture {
        val note = NoteDocument.create().withBlocks(
            listOf(
                buildJsonObject {
                    put("id", "11111111-1111-4111-8111-111111111111")
                    put("kind", "markdown")
                    put("text", "按需读取测试")
                },
                buildJsonObject {
                    put("id", "22222222-2222-4222-8222-222222222222")
                    put("kind", "photo")
                    put("assetId", "33333333-3333-4333-8333-333333333333")
                    put("mimeType", "image/png")
                    put("sha256", materialDigest(photoBytes().inputStream()))
                },
            ),
        )
        val input = NoteMaterialInput(
            id = "44444444-4444-4444-8444-444444444444",
            createdAtMillis = 1_700_000_000_000,
            note = note.source,
            recordings = emptyList(),
        )
        val inputJson = NoteJson.encodeToString(input)
        val photoPath = "assets/33333333-3333-4333-8333-333333333333.png"
        val noteBytes = note.source.toString().toByteArray(Charsets.UTF_8)
        val markdownBytes = "按需读取测试".toByteArray(Charsets.UTF_8)
        val photoBytes = photoBytes()
        val files = listOf(
            NoteMaterialFile("note.json", NoteMaterialKind.Document, materialDigest(noteBytes.inputStream()),
                noteBytes.size.toLong()),
            NoteMaterialFile("document.md", NoteMaterialKind.Markdown, materialDigest(markdownBytes.inputStream()),
                markdownBytes.size.toLong()),
            NoteMaterialFile(photoPath, NoteMaterialKind.Photo, materialDigest(photoBytes.inputStream()),
                photoBytes.size.toLong(), blockId = "22222222-2222-4222-8222-222222222222"),
        )
        val manifest = NoteMaterialManifest(
            versionId = input.id,
            noteId = note.id,
            revision = note.revision,
            inputSha256 = materialDigest(inputJson),
            files = files,
        )
        val manifestJson = NoteJson.encodeToString(manifest)
        val limits = NoteMaterialUploadLimitsDto(
            maxFiles = 10,
            maxMetadataCharacters = 10_000,
            maxPendingVersions = 10,
            maxUserReservedBytes = Long.MAX_VALUE,
            maxVersionBytes = 64L * 1024 * 1024,
            maxVersionsPerUser = 10,
            partSizeBytes = 1024,
            uploadExpiryHours = 24,
        )
        val uploadFiles = files.mapIndexed { index, file ->
            NoteMaterialUploadFileDto(
                index = index,
                kind = file.kind.name,
                partCount = 1,
                path = file.path,
                sha256 = file.sha256,
                sizeBytes = file.sizeBytes,
                uploadedParts = listOf(0),
            )
        }
        val upload = NoteMaterialUploadDto(
            baseVersionId = null,
            createdAt = "2026-12-02T00:00:00Z",
            currentVersionId = input.id,
            expiresAt = "2026-12-03T00:00:00Z",
            files = uploadFiles,
            hasConflict = false,
            isCurrent = true,
            limits = limits,
            noteId = note.id,
            phase = "Uploaded",
            versionId = input.id,
        )
        val version = NoteMaterialVersionDto(inputJson, manifestJson, upload)
        val downloads = mutableMapOf<Int, Int>()
        val api = Proxy.newProxyInstance(
            ApiService::class.java.classLoader,
            arrayOf(ApiService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "downloadNoteMaterialFile" -> {
                    val versionId = args!![0] as String
                    val index = args[1] as Int
                    require(versionId == input.id)
                    downloads[index] = (downloads[index] ?: 0) + 1
                    onDownload()
                    val bytes = when (index) {
                        2 -> if (corruptPhoto) photoBytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
                        else photoBytes
                        else -> files[index].let { file ->
                            when (file.path) {
                                "note.json" -> noteBytes
                                "document.md" -> markdownBytes
                                else -> error("unexpected path")
                            }
                        }
                    }
                    retrofit2.Response.success(bytes.toResponseBody("application/octet-stream".toMediaType()))
                }
                "getNoteMaterialVersion" -> NoteMaterialVersionDtoApiResponse(
                    0, version, "ok", "2026-12-02T00:00:00Z",
                )
                else -> error("Unexpected operation ${method.name}")
            }
        } as ApiService
        return Fixture(version, api, photoPath, 2, photoBytes, downloads)
    }

    private fun photoBytes() = byteArrayOf(1, 2, 3, 4, 5, 6, 7)
}
