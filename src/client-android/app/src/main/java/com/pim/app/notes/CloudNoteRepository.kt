package com.pim.app.notes

import android.content.Context
import com.pim.app.recording.RecordingSession
import com.pim.core.auth.TokenManager
import com.pim.core.contract.NativeNoteDirectoryItemDto
import com.pim.core.contract.NativeNoteSummaryDto
import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import com.pim.core.settings.ServerSessionCommitResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

data class CloudNoteEntry(val summary: NativeNoteSummaryDto, val problem: String? = null)
data class CloudNotesState(
    val loaded: Boolean = false,
    val entries: List<CloudNoteEntry> = emptyList(),
    val loading: Boolean = false,
    val unsupported: Boolean = false,
    val problem: String? = null,
)

data class CloudNoteTarget(val binding: BoundUploadSession, val generation: Long)

internal fun isCloudRecordingChunkPath(path: String): Boolean =
    path.matches(Regex("recordings/[0-9a-f-]{36}/s[0-9]{4,}-c[0-9]{6,}\\.(?:ogg|opus|wav)"))

@Serializable
private data class DeferredCloudPhotoIndex(
    val noteId: String,
    val versionId: String,
    val serverIdentity: String,
    val ownerId: String,
    val files: List<DeferredCloudPhoto>,
)

@Serializable
internal data class DeferredCloudPhoto(
    val assetId: String,
    val path: String,
    val fileIndex: Int,
    val sha256: String,
    val sizeBytes: Long,
)

internal fun selectDeferredCloudPhoto(
    files: List<DeferredCloudPhoto>,
    assetId: String,
    expectedSha256: String,
): DeferredCloudPhoto? = files.singleOrNull {
    it.assetId == assetId && it.sha256 == expectedSha256
}

private data class RestoredCloudNote(
    val note: NoteDocument,
    val deferredPhotos: DeferredCloudPhotoIndex,
)

@Singleton
class CloudNoteRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clients: ApiClientProvider,
    private val sessions: TokenManager,
    private val settings: ServerSettingsStore,
    private val searchBindings: NoteSearchBindingStore? = null,
) {
    private val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
    private val archiveRoot = File(context.noBackupFilesDir, "cloud-recording-archives")
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(CloudNotesState())
    private var loadedBinding: BoundUploadSession? = null
    val state = mutableState.asStateFlow()

    fun target(): CloudNoteTarget? = runCatching {
        val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
        var result: CloudNoteTarget? = null
        settings.commitSessionIfCurrentServer(origin) {
            val before = sessions.sessionIdentityGeneration()
            val session = sessions.snapshot()
            val after = sessions.sessionIdentityGeneration()
            val ownerId = session.ownerId
            if (before != after || session.tokens == null || session.serverIdentity != origin || ownerId == null) false
            else {
                result = CloudNoteTarget(BoundUploadSession(origin, ownerId), after)
                true
            }
        }
        result
    }.getOrNull()

    suspend fun refresh() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val target = target()
            if (target == null) {
                loadedBinding = null
                mutableState.value = CloudNotesState(loaded = true, problem = "登录后可查看云端笔记")
                return@withLock
            }
            mutableState.value = state.value.copy(loading = true, problem = null, unsupported = false)
            try {
                val api = clients.noteUploadApiService(target.binding)
                val collected = mutableListOf<CloudNoteEntry>()
                var offset = 0
                var total: Int
                do {
                    checkCurrent(target)
                    val page = api.listNativeNotes(offset, PAGE_SIZE)
                    val data = page.data
                    if (page.code != 0 || data == null) throw IOException(page.message)
                    total = data.total
                    collected += data.items.map(::CloudNoteEntry)
                    offset += data.items.size
                    require(data.items.size <= PAGE_SIZE && offset <= total && offset < MAX_NOTES)
                } while (offset < total && collected.size < MAX_NOTES)
                checkCurrent(target)
                loadedBinding = target.binding
                mutableState.value = CloudNotesState(loaded = true, entries = collected)
            } catch (error: CancellationException) { throw error }
            catch (error: retrofit2.HttpException) {
                if (error.code() == 404) mutableState.value = CloudNotesState(
                    loaded = true, unsupported = true, problem = "当前服务器暂不支持同步，仍可本机记录"
                ) else mutableState.value = state.value.copy(loaded = true, loading = false, problem = "云端笔记暂时无法读取")
            } catch (_: Exception) {
                if (target() == target) mutableState.value = state.value.copy(loaded = true, loading = false, problem = "云端笔记暂时无法读取")
            }
        }
    }

    fun applyMarkers(
        expectedBinding: BoundUploadSession,
        noteId: String,
        isPinned: Boolean,
        isFavorite: Boolean,
    ) {
        if (target()?.binding != expectedBinding || loadedBinding != expectedBinding) return
        mutableState.value = mutableState.value.copy(
            entries = mutableState.value.entries.map { entry ->
                if (entry.summary.noteId != noteId) entry else entry.copy(
                    summary = entry.summary.copy(isPinned = isPinned, isFavorite = isFavorite),
                )
            },
        )
    }

    suspend fun restore(noteId: String): NoteDocument = withContext(Dispatchers.IO) {
        mutex.withLock {
            val target = target() ?: throw IOException("请登录后打开云端笔记")
            val entry = state.value.entries.firstOrNull { it.summary.noteId == noteId }
                ?: throw IOException("云端笔记已不在当前列表中，请刷新")
            val summary = entry.summary
            restoreCurrentVersion(noteId, summary.currentVersionId, summary.lastModifiedAt, target)
        }
    }

    /** Opens a directory row using the server version captured by that row. */
    suspend fun restoreDirectoryItem(item: NativeNoteDirectoryItemDto): NoteDocument = withContext(Dispatchers.IO) {
        mutex.withLock {
            val target = target() ?: throw IOException("请登录后打开云端笔记")
            restoreCurrentVersion(item.noteId, item.currentVersionId, item.lastModifiedAt, target)
        }
    }

    private suspend fun restoreCurrentVersion(
        noteId: String,
        expectedVersionId: String,
        lastModifiedAt: String?,
        target: CloudNoteTarget,
    ): NoteDocument {
        store.ensureCloudDocumentCanBeInstalled(noteId)
        val bindingStore = searchBindings ?: throw IOException("无法保存云端笔记归属，未安装本机副本")
        bindingStore.ensureCanBind(noteId, target.binding)
        ensureCloudIndexBelongsToTarget(noteId, target)
        checkCurrent(target)
        val response = clients.noteUploadApiService(target.binding).getCurrentNativeNoteVersion(noteId)
        val current = requireData(response.code, response.data, response.message)
        require(current.upload.noteId == noteId && current.upload.versionId == expectedVersionId && current.upload.isCurrent) {
            "云端版本已变化，请刷新后重试"
        }
        val restored = restoreVersion(current, target, lastModifiedAt)
        checkCurrent(target)
        store.ensureCloudDocumentCanBeInstalled(restored.note.id)
        bindingStore.ensureCanBind(restored.note.id, target.binding)
        checkCurrent(target)
        bindingStore.bind(restored.note.id, target.binding)
        store.writeCloudOnlyIndex(
            restored.note,
            serverVersionId = current.upload.versionId,
            cloudMaterialIndex = NoteJson.encodeToString(restored.deferredPhotos).toByteArray(Charsets.UTF_8),
        )
        return restored.note
    }

    fun hasReadOnlyRecordingArchive(noteId: String): Boolean = File(archiveRoot, noteId).isDirectory

    suspend fun loadPhotoFile(noteId: String, assetId: String, expectedSha256: String): File? = withContext(Dispatchers.IO) {
        require(validMaterialDigest(expectedSha256)) { "笔记照片缺少有效的固定材料身份" }
        val cloudTarget = target() ?: throw IOException("请登录后读取云端照片")
        val indexBytes = store.readCloudMaterialIndex(noteId) ?: return@withContext null
        val index = NoteJson.decodeFromString<DeferredCloudPhotoIndex>(indexBytes)
        validateDeferredPhotoIndex(index, noteId)
        check(index.serverIdentity == cloudTarget.binding.serverIdentity && index.ownerId == cloudTarget.binding.ownerId) {
            "账号或服务器已切换，云端照片保持隔离"
        }
        val file = selectDeferredCloudPhoto(index.files, assetId, expectedSha256)
            ?: throw IOException("云端照片索引与当前笔记块的 SHA-256 不一致")
        require(file.fileIndex >= 0 && file.sizeBytes in 0..MAX_FILE_BYTES && validMaterialDigest(file.sha256))
        check(index.noteId == noteId) { "云端照片索引与笔记不匹配" }
        val bindingDirectory = sha256(cloudTarget.binding.serverIdentity + "|" + cloudTarget.binding.ownerId)
        val cacheDirectory = File(context.cacheDir, "cloud-note-materials/$bindingDirectory")
        val cached = File(cacheDirectory, file.sha256 + ".bin")
        if (cached.isFile && cached.length() == file.sizeBytes && cached.inputStream().use(::sha256) == file.sha256) {
            return@withContext cached
        }
        cached.delete()
        val response = clients.noteUploadApiService(cloudTarget.binding)
            .downloadNoteMaterialFile(index.versionId, file.fileIndex)
        checkCurrent(cloudTarget)
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            throw IOException("云端照片下载失败 (${response.code()})")
        }
        val bytes = (response.body() ?: throw IOException("云端照片内容为空")).use { body ->
            require(body.contentLength() == -1L || body.contentLength() == file.sizeBytes) { "云端照片大小与清单不匹配" }
            body.byteStream().use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(32 * 1024)
                var countTotal = 0L
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    countTotal += count
                    require(countTotal <= file.sizeBytes && countTotal <= MAX_FILE_BYTES) { "云端照片大小超出清单" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }
        require(bytes.size.toLong() == file.sizeBytes && sha256(bytes) == file.sha256) { "云端照片哈希或大小校验失败" }
        check(target() == cloudTarget) { "账号或服务器已切换，已取消云端照片读取" }
        check(cacheDirectory.isDirectory || cacheDirectory.mkdirs()) { "无法创建云端照片缓存" }
        val staging = File.createTempFile("cloud-photo-", ".tmp", cacheDirectory)
        try {
            staging.writeBytes(bytes)
            check(staging.renameTo(cached)) { "无法保存云端照片缓存" }
        } finally {
            if (staging.exists()) staging.delete()
        }
        cached
    }

    private suspend fun restoreVersion(
        version: NoteMaterialVersionDto,
        target: CloudNoteTarget,
        lastModifiedAt: String?,
    ): RestoredCloudNote {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = false }
        val input = json.parseToJsonElement(version.inputJson).jsonObject
        require(input.keys.containsAll(setOf("note", "recordings"))) { "云端笔记缺少正文或材料清单" }
        val note = NoteDocument(input.getValue("note").jsonObject).also { it.validate() }
        require(note.id == version.upload.noteId && note.blocks.all { it.string("kind") in setOf("markdown", "photo", "ink") }) {
            "云端正文包含不支持的内容，材料已隔离，未安装空白笔记"
        }
        val manifest = json.decodeFromString<NoteMaterialManifest>(version.manifestJson)
        require(manifest.noteId == note.id && manifest.versionId == version.upload.versionId &&
            manifest.revision == note.revision && manifest.inputSha256 == sha256(version.inputJson)) { "云端材料清单与正文不匹配" }
        val descriptors = manifest.files
        require(descriptors.isNotEmpty() && descriptors.size <= MAX_FILES &&
            descriptors.map { it.path }.distinct().size == descriptors.size)
        val uploadFiles = version.upload.files.sortedBy { it.index }
        require(uploadFiles.size == descriptors.size && uploadFiles.indices.all { index ->
            val remote = uploadFiles[index]; val file = descriptors[index]
            remote.index == index && remote.path == file.path && remote.kind == file.kind.name &&
                remote.sha256 == file.sha256 && remote.sizeBytes == file.sizeBytes
        }) { "云端文件索引与清单不一致" }
        val totalBytes = descriptors.sumOf { it.sizeBytes }
        require(totalBytes in 1..MAX_VERSION_BYTES && descriptors.all { it.sizeBytes in 0..MAX_FILE_BYTES && validMaterialDigest(it.sha256) }) {
            "云端材料超过本机安全预算或哈希无效"
        }
        val expectedPaths = note.blocks.mapNotNull { block -> when (block.string("kind")) {
            "photo" -> NoteFileStore.photoPath(block)
            "ink" -> NoteFileStore.inkPath(block)
            else -> null
        } }.toSet()
        val expectedPhotoHashes = note.blocks.filter { it.string("kind") == "photo" }.associate { block ->
            NoteFileStore.photoPath(block) to block.string("sha256").also { hash ->
                require(validMaterialDigest(hash)) { "云端笔记照片缺少固定 SHA-256" }
            }
        }
        require(descriptors.any { it.path == "note.json" } && descriptors.any { it.path == "document.md" })
        require(descriptors.all { file ->
            safeMaterialPath(file.path) && when (file.kind) {
                NoteMaterialKind.Document -> file.path == "note.json"
                NoteMaterialKind.Markdown -> file.path == "document.md"
                NoteMaterialKind.Photo -> file.path in expectedPaths && file.path.startsWith("assets/")
                NoteMaterialKind.InkPreview -> file.path in expectedPaths && file.path.startsWith("assets/")
                NoteMaterialKind.RecordingManifest -> file.path.matches(Regex("recordings/[0-9a-f-]{36}/manifest\\.json"))
                NoteMaterialKind.AudioChunk -> isCloudRecordingChunkPath(file.path)
            }
        }) { "云端材料类型与路径不一致" }
        require(descriptors.filter { it.kind in setOf(NoteMaterialKind.Photo, NoteMaterialKind.InkPreview) }
            .map { it.path }.toSet() == expectedPaths)
        require(descriptors.filter { it.kind == NoteMaterialKind.Photo }
            .associate { it.path to it.sha256 } == expectedPhotoHashes) {
            "云端照片清单与笔记块的 SHA-256 不一致"
        }
        val documentIndex = descriptors.indexOfFirst { it.path == "note.json" }
        val documentDescriptor = descriptors[documentIndex]
        val documentResponse = clients.noteUploadApiService(target.binding)
            .downloadNoteMaterialFile(version.upload.versionId, uploadFiles[documentIndex].index)
        checkCurrent(target)
        if (!documentResponse.isSuccessful) throw IOException("云端笔记正文下载失败 (${documentResponse.code()})")
        val documentBody = documentResponse.body() ?: throw IOException("云端笔记正文为空")
        val documentBytes = documentBody.byteStream().use { stream -> readBounded(stream, documentDescriptor.sizeBytes) }
        require(documentBytes.size.toLong() == documentDescriptor.sizeBytes &&
            sha256(documentBytes) == documentDescriptor.sha256 &&
            NoteDocument.decode(documentBytes.toString(Charsets.UTF_8)).source == note.source) {
            "云端笔记正文哈希、大小或内容校验失败"
        }
        require(sha256(version.inputJson) == manifest.inputSha256)
        validateRecordingDescriptors(json, input.getValue("recordings") as JsonArray, note.id, descriptors)
        val packagedAt = (input["createdAtMillis"] as? JsonPrimitive)?.longOrNull
        val deferredPhotos = DeferredCloudPhotoIndex(
            noteId = note.id,
            versionId = version.upload.versionId,
            serverIdentity = target.binding.serverIdentity,
            ownerId = target.binding.ownerId,
            files = descriptors.mapIndexedNotNull { index, file ->
                if (file.kind != NoteMaterialKind.Photo) null else DeferredCloudPhoto(
                    assetId = file.path.removePrefix("assets/").substringBefore('.'),
                    path = file.path,
                    fileIndex = uploadFiles[index].index,
                    sha256 = file.sha256,
                    sizeBytes = file.sizeBytes,
                )
            },
        )
        return RestoredCloudNote(note.toLocalCloudDocument(lastModifiedAt, packagedAt), deferredPhotos)
    }

    private fun validateRecordingDescriptors(
        json: kotlinx.serialization.json.Json,
        elements: JsonArray,
        noteId: String,
        files: List<NoteMaterialFile>,
    ) {
        val sessions = json.decodeFromJsonElement<List<RecordingSession>>(elements)
        val expected = mutableSetOf<String>()
        sessions.forEachIndexed { index, session ->
            require(session.noteId == noteId && session.schemaVersion == 1 && !session.active &&
                session.problem != com.pim.app.recording.RecordingProblem.Damaged &&
                session.recoveryPcmSamples == 0L && session.recoveryPcmSegment == null && session.chunks.isNotEmpty())
            val manifestPath = "recordings/${session.id}/manifest.json"
            expected += manifestPath
            val manifestFile = files.singleOrNull { it.path == manifestPath && it.kind == NoteMaterialKind.RecordingManifest }
            // The recording object in inputJson is the frozen representation that the upload
            // described. Re-encoding a decoded session can add fields introduced by a newer app
            // version and would change the historical manifest hash.
            val manifestBytes = elements[index].toString().toByteArray(Charsets.UTF_8)
            require(manifestFile != null && manifestBytes.size.toLong() == manifestFile.sizeBytes &&
                sha256(manifestBytes) == manifestFile.sha256) {
                "云端录音清单与录音不匹配"
            }
            require(!session.active && session.chunks.isNotEmpty() && session.chunks.all { chunk ->
                val path = "recordings/${session.id}/${chunk.fileName}"
                expected += path
                val descriptor = files.singleOrNull { it.path == path && it.kind == NoteMaterialKind.AudioChunk }
                descriptor != null && descriptor.sizeBytes in 0..MAX_FILE_BYTES &&
                    descriptor.recordingId == session.id && descriptor.segment == chunk.segment &&
                    descriptor.chunkIndex == chunk.index && descriptor.samples == chunk.samples
            }) { "录音材料不完整或损坏，原件未发布" }
        }
        require(files.filter { it.path.startsWith("recordings/") }.map { it.path }.toSet() == expected) {
            "云端录音清单不完整"
        }
    }

    private fun validateDeferredPhotoIndex(index: DeferredCloudPhotoIndex, noteId: String) {
        require(index.noteId == noteId && validNoteId(index.versionId) &&
            index.serverIdentity.isNotBlank() && index.serverIdentity.length <= 2_048 && validNoteId(index.ownerId) &&
            index.files.map { it.path }.distinct().size == index.files.size &&
            index.files.map { it.assetId }.distinct().size == index.files.size &&
            index.files.all { validNoteId(it.assetId) && it.path.startsWith("assets/${it.assetId}.") &&
                safeMaterialPath(it.path) &&
                it.fileIndex >= 0 && it.sizeBytes in 0..MAX_FILE_BYTES && validMaterialDigest(it.sha256) }) {
            "云端照片索引身份无效"
        }
    }

    private fun ensureCloudIndexBelongsToTarget(noteId: String, target: CloudNoteTarget) {
        val stored = store.readCloudMaterialIndex(noteId) ?: return
        val index = NoteJson.decodeFromString<DeferredCloudPhotoIndex>(stored)
        validateDeferredPhotoIndex(index, noteId)
        check(index.serverIdentity == target.binding.serverIdentity && index.ownerId == target.binding.ownerId) {
            "本机云端索引属于其他账号或服务器，未替换原件"
        }
    }

    private fun readBounded(stream: java.io.InputStream, expectedSize: Long): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        var size = 0L
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            size += count
            require(size <= expectedSize && size <= MAX_FILE_BYTES) { "云端文件大小超出清单" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun checkCurrent(expected: CloudNoteTarget) {
        check(target() == expected) { "账号或服务器已切换，已取消云端操作" }
    }

    private fun <T> requireData(code: Int, data: T?, message: String): T {
        if (code != 0 || data == null) throw IOException(message)
        return data
    }

    private fun safeMaterialPath(path: String) = path.isNotBlank() && !path.startsWith('/') && !path.contains('\\') &&
        path.split('/').all { it.isNotBlank() && it != "." && it != ".." }

    private fun sha256(value: String) = sha256(value.toByteArray(Charsets.UTF_8))
    private fun sha256(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
    private fun sha256(stream: java.io.InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val PAGE_SIZE = 50
        private const val MAX_NOTES = 5000
        private const val MAX_FILES = 2048
        private const val MAX_FILE_BYTES = 32L * 1024 * 1024
        private const val MAX_VERSION_BYTES = NoteFileStore.MAX_CLOUD_RESTORE_BYTES
    }
}

internal fun NoteDocument.toLocalCloudDocument(lastModifiedAt: String?, packagedAt: Long?): NoteDocument {
    val local = copy(source = JsonObject(source - "updatedAtMillis" - "lastEditedAtMillis"))
    val createdAt = createdAtMillis ?: return local
    val serverClock = lastModifiedAt?.let { value ->
        runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
    }?.takeIf { it >= createdAt } ?: return local

    // Older servers reported the package clock as lastModifiedAt.
    val oldServerClock = packagedAt?.coerceAtLeast(createdAt)
    val packageEdit = (source["updatedAtMillis"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
    val editedAt = if (serverClock == oldServerClock && serverClock != packageEdit) lastEditedAtMillis else serverClock
    return editedAt?.takeIf { it >= createdAt }?.let(local::withLastEditedAt) ?: local
}
