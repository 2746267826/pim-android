package com.pim.app.notes

import android.content.Context
import android.util.AtomicFile
import com.pim.app.recording.RecordingSession
import com.pim.core.auth.TokenManager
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

data class CloudReadingUpdate(
    val target: CloudNoteTarget,
    val expectedRevision: Long,
    val versionId: String,
    val note: NoteDocument,
    val files: Map<String, ByteArray>,
    val recordings: Map<String, ByteArray>,
)

@Serializable
internal data class CloudReadingArchiveTransaction(
    val schemaVersion: Int = 2,
    val noteId: String,
    val newRevision: Long,
    val newSourceSha256: String,
    val newVersionId: String? = null,
    val bindingServer: String? = null,
    val bindingOwner: String? = null,
    val staging: String? = null,
    val backup: String,
    val removeExisting: Boolean = false,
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
    private val archiveLock = Any()
    private val activeArchiveTransactions = mutableMapOf<String, CloudReadingArchiveTransaction>()
    private val mutableState = MutableStateFlow(CloudNotesState())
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

    suspend fun restore(noteId: String): NoteDocument = withContext(Dispatchers.IO) {
        mutex.withLock {
            val target = target() ?: throw IOException("请登录后打开云端笔记")
            val entry = state.value.entries.firstOrNull { it.summary.noteId == noteId }
                ?: throw IOException("云端笔记已不在当前列表中，请刷新")
            val summary = entry.summary
            checkCurrent(target)
            val response = clients.noteUploadApiService(target.binding).getCurrentNativeNoteVersion(noteId)
            val current = requireData(response.code, response.data, response.message)
            require(current.upload.noteId == noteId && current.upload.versionId == summary.currentVersionId && current.upload.isCurrent) {
                "云端版本已变化，请刷新后重试"
            }
            val restored = restoreVersion(current, target, summary.lastModifiedAt)
            checkCurrent(target)
            // Opening a cloud note normally must never replace materials already on this
            // device. Only the bounded search-reading refresh may swap a proven clean copy.
            if (restored.third.isNotEmpty()) {
                require(!File(archiveRoot, noteId).exists()) {
                    "该笔记的录音归档已存在；不会覆盖本机原件"
                }
            }
            require(!File(context.noBackupFilesDir, "notes/$noteId").exists()) {
                "本机已存在这篇笔记；不会覆盖本机原件"
            }
            if (restored.third.isNotEmpty()) {
                installRecordingArchive(noteId, restored.third)
                try {
                    store.installCloudDocument(restored.first, restored.second, current.upload.versionId)
                } catch (error: Exception) {
                    File(archiveRoot, noteId).deleteRecursively()
                    throw error
                }
            } else {
                store.installCloudDocument(restored.first, restored.second, current.upload.versionId)
            }
            // The note body alone cannot prove its owner; record the restored revision so
            // offline search and pending-edit overlays can fail closed after an identity switch.
            runCatching {
                searchBindings?.bind(
                    restored.first.id,
                    target.binding,
                    restored.first.revision,
                    current.upload.versionId,
                )
            }
            restored.first
        }
    }

    fun hasReadOnlyRecordingArchive(noteId: String): Boolean = File(archiveRoot, noteId).isDirectory

    /** Re-runs archive recovery after the local note library has restored its own directories. */
    internal suspend fun recoverReadingArchives() = withContext(Dispatchers.IO) {
        synchronized(archiveLock) { recoverReadingArchiveTransactionsLocked(allowActiveCommitted = true) }
    }

    internal fun hasPendingReadingArchive(noteId: String): Boolean = synchronized(archiveLock) {
        validNoteId(noteId) && File(archiveRoot, ".transactions/$noteId.txn.json").isFile
    }

    /**
     * Stages the recording files returned with a newer `/current` package. The visible archive
     * stays untouched until [commitReadingArchive] is called after the note body is published.
     * A marker records the exact source digest and cloud version so startup can either finish
     * or drop the swap, including when another version carries the same body or a lower revision.
     */
    internal suspend fun stageReadingArchive(update: CloudReadingUpdate): CloudReadingArchiveTransaction? {
        var created: CloudReadingArchiveTransaction? = null
        try {
            return withContext(Dispatchers.IO) {
                synchronized(archiveLock) {
                    recoverReadingArchiveTransactionsLocked(allowActiveCommitted = true)
                    stageArchiveReplacementLocked(update).also { created = it }
                }
            }
        } catch (error: CancellationException) {
            created?.let { runCatching { discardReadingArchive(it) } }
            throw error
        }
    }

    private fun stageArchiveReplacementLocked(
        update: CloudReadingUpdate,
    ): CloudReadingArchiveTransaction? {
        val note = update.note
        val recordings = update.recordings
        val noteId = note.id
        check(!activeArchiveTransactions.containsKey(noteId)) { "该笔记已有录音归档事务在发布" }
        val target = File(archiveRoot, noteId)
        val sourceSha256 = sha256(note.source.toString())
        val binding = update.target.binding
        if (recordings.isEmpty()) {
            val transaction = CloudReadingArchiveTransaction(
                noteId = noteId,
                newRevision = note.revision,
                newSourceSha256 = sourceSha256,
                newVersionId = update.versionId,
                bindingServer = binding.serverIdentity,
                bindingOwner = binding.ownerId,
                backup = "$noteId-${newNoteId()}.backup",
                removeExisting = target.exists(),
            )
            atomicWriteArchiveTransaction(transaction)
            activeArchiveTransactions[noteId] = transaction
            return transaction
        }
        if (archiveMatches(target, recordings)) {
            val transaction = CloudReadingArchiveTransaction(
                noteId = noteId,
                newRevision = note.revision,
                newSourceSha256 = sourceSha256,
                newVersionId = update.versionId,
                bindingServer = binding.serverIdentity,
                bindingOwner = binding.ownerId,
                backup = "$noteId-${newNoteId()}.backup",
            )
            atomicWriteArchiveTransaction(transaction)
            activeArchiveTransactions[noteId] = transaction
            return transaction
        }
        val transactionRoot = archiveTransactionRoot()
        val token = newNoteId()
        val staging = File(transactionRoot, "$noteId-$token.staging")
        check(staging.mkdirs()) { "无法创建录音归档暂存目录" }
        try {
            recordings.forEach { (path, bytes) ->
                require(safeMaterialPath(path) && path.startsWith("recordings/"))
                val output = File(staging, path)
                check(output.parentFile!!.isDirectory || output.parentFile!!.mkdirs())
                output.writeBytes(bytes)
            }
            val transaction = CloudReadingArchiveTransaction(
                noteId = noteId,
                newRevision = note.revision,
                newSourceSha256 = sourceSha256,
                newVersionId = update.versionId,
                bindingServer = binding.serverIdentity,
                bindingOwner = binding.ownerId,
                staging = staging.name,
                backup = "$noteId-$token.backup",
            )
            atomicWriteArchiveTransaction(transaction)
            activeArchiveTransactions[noteId] = transaction
            return transaction
        } catch (error: Exception) {
            staging.deleteRecursively()
            throw error
        }
    }

    internal fun commitReadingArchive(transaction: CloudReadingArchiveTransaction) {
        synchronized(archiveLock) {
            if (activeArchiveTransactions[transaction.noteId] !== transaction) return
            try {
                if (!readingBodyCommitted(transaction)) return
                recoverReadingBindingLocked(transaction)
                recoverReadingArchiveTransactionsLocked()
                val transactionRoot = File(archiveRoot, ".transactions")
                val backup = File(transactionRoot, transaction.backup)
                val marker = archiveTransactionMarker(transaction.noteId)
                val target = File(archiveRoot, transaction.noteId)
                if (transaction.removeExisting) {
                    if (target.exists()) {
                        check(target.renameTo(backup)) { "无法撤下旧录音归档" }
                    }
                    backup.deleteRecursively()
                    marker.delete()
                    return
                }
                val stagingName = transaction.staging
                if (stagingName == null) {
                    marker.delete()
                    return
                }
                val staging = File(transactionRoot, stagingName)
                if (!staging.isDirectory) {
                    marker.delete()
                    return
                }
                if (target.exists()) {
                    check(target.renameTo(backup)) { "无法保留旧录音归档" }
                }
                if (!staging.renameTo(target)) {
                    if (!target.exists() && backup.exists()) backup.renameTo(target)
                    throw IOException("无法发布新录音归档")
                }
                backup.deleteRecursively()
                marker.delete()
            } finally {
                if (activeArchiveTransactions[transaction.noteId] === transaction) {
                    activeArchiveTransactions.remove(transaction.noteId)
                }
            }
        }
    }

    /**
     * Returns true only when the visible note directory carries the exact cloud version and
     * source digest returned for this read. A same digest from another version is not enough.
     */
    internal fun readingCommitMatches(update: CloudReadingUpdate): Boolean =
        store.cloudCommitMatches(
            update.note.id,
            update.versionId,
            sha256(update.note.source.toString()),
        )

    internal fun discardReadingArchive(transaction: CloudReadingArchiveTransaction) {
        synchronized(archiveLock) {
            if (activeArchiveTransactions[transaction.noteId] !== transaction) return
            try {
                transaction.staging?.let { File(File(archiveRoot, ".transactions"), it).deleteRecursively() }
                archiveTransactionMarker(transaction.noteId).delete()
            } finally {
                if (activeArchiveTransactions[transaction.noteId] === transaction) {
                    activeArchiveTransactions.remove(transaction.noteId)
                }
            }
        }
    }

    /**
     * Reads `/current` for one already-restored clean cloud copy. The caller must still hold
     * the exact binding and local revision that was opened from search. All files are verified
     * before anything is returned; a partial download or identity change leaves the readable
     * original untouched. A newer response is still rechecked by the caller before publishing.
     */
    suspend fun fetchReadingUpdate(
        noteId: String,
        expectedRevision: Long,
        expected: CloudNoteTarget,
    ): CloudReadingUpdate? = withContext(Dispatchers.IO) {
        mutex.withLock {
            checkCurrent(expected)
            val marker = searchBindings?.readRecord(noteId) ?: return@withLock null
            require(marker.binding == expected.binding && marker.syncedRevision == expectedRevision) {
                "本机副本不是该账号的干净云端修订"
            }
            require(store.read(noteId).revision == expectedRevision) { "本机正文已变化，未读取云端更新" }
            val response = clients.noteUploadApiService(expected.binding).getCurrentNativeNoteVersion(noteId)
            checkCurrent(expected)
            val current = requireData(response.code, response.data, response.message)
            require(
                current.upload.noteId == noteId &&
                    current.upload.isCurrent &&
                    !current.upload.hasConflict &&
                    current.upload.phase == "Uploaded",
            ) { "当前云端版本不可安全读取" }
            val manifestJson = current.manifestJson
            val manifest = Json.parseToJsonElement(manifestJson).jsonObject
            require(manifest.getValue("noteId").jsonPrimitive.content == noteId) { "云端版本不属于当前笔记" }
            // `/current` is authoritative by versionId. Another device can publish or promote
            // a version whose document revision is equal or even lower than the local one. A
            // legacy marker has no versionId yet: adopt `/current` once and record its identity.
            if (marker.syncedVersionId == current.upload.versionId) return@withLock null
            val summary = state.value.entries.firstOrNull { it.summary.noteId == noteId }?.summary
                ?.takeIf { it.currentVersionId == current.upload.versionId }
            val restored = restoreVersion(current, expected, summary?.lastModifiedAt)
            checkCurrent(expected)
            require(store.read(noteId).revision == expectedRevision) { "本机正文已变化，未发布云端更新" }
            CloudReadingUpdate(
                target = expected,
                expectedRevision = expectedRevision,
                versionId = current.upload.versionId,
                note = restored.first,
                files = restored.second,
                recordings = restored.third,
            )
        }
    }

    private suspend fun restoreVersion(
        version: NoteMaterialVersionDto,
        target: CloudNoteTarget,
        lastModifiedAt: String?,
    ): Triple<NoteDocument, Map<String, ByteArray>, Map<String, ByteArray>> {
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
        require(descriptors.any { it.path == "note.json" } && descriptors.any { it.path == "document.md" })
        require(descriptors.all { file ->
            safeMaterialPath(file.path) && when (file.kind) {
                NoteMaterialKind.Document -> file.path == "note.json"
                NoteMaterialKind.Markdown -> file.path == "document.md"
                NoteMaterialKind.Photo -> file.path in expectedPaths && file.path.startsWith("assets/")
                NoteMaterialKind.InkPreview -> file.path in expectedPaths && file.path.startsWith("assets/")
                NoteMaterialKind.RecordingManifest -> file.path.matches(Regex("recordings/[0-9a-f-]{36}/manifest\\.json"))
                NoteMaterialKind.AudioChunk -> file.path.matches(Regex("recordings/[0-9a-f-]{36}/s[0-9]{4,}-c[0-9]{6,}\\.wav"))
            }
        }) { "云端材料类型与路径不一致" }
        require(descriptors.filter { it.kind in setOf(NoteMaterialKind.Photo, NoteMaterialKind.InkPreview) }
            .map { it.path }.toSet() == expectedPaths)
        val localFiles = linkedMapOf<String, ByteArray>()
        val recordings = linkedMapOf<String, ByteArray>()
        val api = clients.noteUploadApiService(target.binding)
        for ((index, descriptor) in descriptors.withIndex()) {
            require(safeMaterialPath(descriptor.path)) { "云端材料路径非法" }
            val body = api.downloadNoteMaterialFile(version.upload.versionId, uploadFiles[index].index)
            checkCurrent(target)
            if (!body.isSuccessful) throw IOException("云端材料下载失败 (${body.code()})")
            val bytes = body.body()?.byteStream()?.use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(32 * 1024)
                var size = 0L
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    size += count
                    require(size <= descriptor.sizeBytes && size <= MAX_FILE_BYTES) { "云端文件大小超出清单" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } ?: throw IOException("云端文件内容为空")
            require(bytes.size.toLong() == descriptor.sizeBytes && sha256(bytes) == descriptor.sha256) { "云端材料哈希或大小校验失败" }
            when {
                descriptor.path == "note.json" -> require(NoteDocument.decode(bytes.toString(Charsets.UTF_8)).source == note.source)
                descriptor.path.startsWith("recordings/") -> recordings[descriptor.path] = bytes
                descriptor.path in expectedPaths -> localFiles[descriptor.path] = bytes
                descriptor.path == "document.md" -> Unit
                else -> throw IllegalArgumentException("云端材料路径与笔记正文不匹配")
            }
        }
        require(localFiles.keys == expectedPaths) { "云端照片或笔迹材料不完整" }
        require(sha256(version.inputJson) == manifest.inputSha256)
        validateRecordings(json, input.getValue("recordings") as JsonArray, note.id, descriptors, recordings)
        val packagedAt = (input["createdAtMillis"] as? JsonPrimitive)?.longOrNull
        return Triple(note.toLocalCloudDocument(lastModifiedAt, packagedAt), localFiles, recordings)
    }

    private fun validateRecordings(json: kotlinx.serialization.json.Json, elements: JsonArray, noteId: String,
        files: List<NoteMaterialFile>, downloaded: Map<String, ByteArray>) {
        val sessions = json.decodeFromJsonElement<List<RecordingSession>>(elements)
        val expected = mutableSetOf<String>()
        sessions.forEach { session ->
            require(session.noteId == noteId && session.schemaVersion == 1 && !session.active &&
                session.problem != com.pim.app.recording.RecordingProblem.Damaged && session.chunks.isNotEmpty())
            val manifestPath = "recordings/${session.id}/manifest.json"
            expected += manifestPath
            val manifestBytes = downloaded[manifestPath]
            val manifestFile = files.singleOrNull { it.path == manifestPath && it.kind == NoteMaterialKind.RecordingManifest }
            require(manifestBytes != null && manifestFile != null && sha256(manifestBytes) == manifestFile.sha256 &&
                json.decodeFromString<RecordingSession>(manifestBytes.toString(Charsets.UTF_8)) == session) {
                "云端录音清单与录音不匹配"
            }
            require(!session.active && session.chunks.isNotEmpty() && session.chunks.all { chunk ->
                val path = "recordings/${session.id}/${chunk.fileName}"
                expected += path
                val descriptor = files.singleOrNull { it.path == path && it.kind == NoteMaterialKind.AudioChunk }
                val bytes = downloaded[path]
                descriptor != null && bytes != null && bytes.size.toLong() == descriptor.sizeBytes && sha256(bytes) == descriptor.sha256 &&
                    runCatching {
                        val temp = File.createTempFile("cloud-audio", ".wav", context.cacheDir)
                        try { temp.writeBytes(bytes); com.pim.app.recording.PcmWavFile.validate(temp, chunk.samples) }
                        finally { temp.delete() }
                        true
                    }.getOrDefault(false)
            }) { "录音材料不完整或损坏，原件未发布" }
        }
        require(downloaded.keys == expected && files.filter { it.path.startsWith("recordings/") }.map { it.path }.toSet() == expected) {
            "云端录音清单不完整"
        }
    }

    private fun archiveTransactionRoot(): File = File(archiveRoot, ".transactions").apply {
        check(isDirectory || mkdirs()) { "无法创建录音归档事务目录" }
    }

    private fun archiveTransactionMarker(noteId: String): File {
        require(validNoteId(noteId))
        return File(archiveTransactionRoot(), "$noteId.txn.json")
    }

    private fun atomicWriteArchiveTransaction(transaction: CloudReadingArchiveTransaction) {
        val atomic = AtomicFile(archiveTransactionMarker(transaction.noteId))
        val stream = atomic.startWrite()
        try {
            stream.write(NoteJson.encodeToString(transaction).toByteArray(Charsets.UTF_8))
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
    }

    private fun archiveMatches(target: File, files: Map<String, ByteArray>): Boolean {
        if (!target.isDirectory) return false
        val actual = target.walkTopDown().filter { it.isFile }.mapNotNull { file ->
            runCatching { file.relativeTo(target).invariantSeparatorsPath }.getOrNull()
        }.toSet()
        if (actual != files.keys) return false
        return files.all { (path, bytes) ->
            runCatching {
                val file = File(target, path)
                file.length() == bytes.size.toLong() && sha256(file) == sha256(bytes)
            }.getOrDefault(false)
        }
    }

    /**
     * A body publish is the commit point for its recording archive. If the process died after
     * the body became current, finish staging the archive; otherwise drop the unused stage and
     * keep the previous archive intact.
     */
    private fun recoverReadingArchiveTransactionsLocked(allowActiveCommitted: Boolean = false) {
        val transactionRoot = File(archiveRoot, ".transactions")
        if (!transactionRoot.isDirectory) return
        transactionRoot.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".txn.json") }
            .forEach { marker ->
                runCatching {
                    val transaction = NoteJson.decodeFromString<CloudReadingArchiveTransaction>(
                        AtomicFile(marker).readFully().toString(Charsets.UTF_8),
                    )
                    if (transaction.schemaVersion != 2 || !validNoteId(transaction.noteId) ||
                        !transaction.newSourceSha256.matches(Regex("[0-9a-f]{64}")) ||
                        (transaction.newVersionId != null && !validNoteId(transaction.newVersionId)) ||
                        (transaction.bindingOwner != null && !validNoteId(transaction.bindingOwner))
                    ) return@runCatching
                    val active = activeArchiveTransactions[transaction.noteId]
                    if (active != null &&
                        (!allowActiveCommitted || active != transaction || !readingBodyCommitted(transaction))
                    ) return@runCatching
                    val backup = File(transactionRoot, transaction.backup)
                    if (backup.parentFile != transactionRoot ||
                        !backup.name.startsWith("${transaction.noteId}-")
                    ) return@runCatching
                    val staging = transaction.staging?.let { name ->
                        File(transactionRoot, name).takeIf {
                            it.parentFile == transactionRoot && it.name.startsWith("${transaction.noteId}-")
                        } ?: return@runCatching
                    }
                    val target = File(archiveRoot, transaction.noteId)
                    // The exact cloud version identity, not a monotonic revision or a matching
                    // body digest alone, proves that this archive transaction was committed.
                    val bodyIsNew = readingBodyCommitted(transaction)
                    if (bodyIsNew) {
                        if (transaction.removeExisting) {
                            if (target.exists()) {
                                if (!target.renameTo(backup)) return@runCatching
                            }
                            backup.deleteRecursively()
                        } else if (staging != null && staging.isDirectory) {
                            val displaced = if (backup.exists()) {
                                File(transactionRoot, "${transaction.noteId}-${newNoteId()}.backup")
                            } else {
                                backup
                            }
                            if (target.exists() && !target.renameTo(displaced)) return@runCatching
                            if (!staging.renameTo(target)) {
                                if (!target.exists() && displaced.exists()) displaced.renameTo(target)
                                return@runCatching
                            }
                            displaced.deleteRecursively()
                        }
                        backup.deleteRecursively()
                        recoverReadingBindingLocked(transaction)
                        marker.delete()
                        if (active != null && activeArchiveTransactions[transaction.noteId] === active) {
                            activeArchiveTransactions.remove(transaction.noteId)
                        }
                    } else {
                        if (!target.exists() && backup.exists()) backup.renameTo(target)
                        if (target.exists()) backup.deleteRecursively()
                        staging?.deleteRecursively()
                        marker.delete()
                    }
                }
            }
    }

    /**
     * The body publish and the search-binding write cannot be one filesystem rename, so the
     * archive transaction also carries the exact opening identity. Startup completes the
     * binding only when the note on disk is the same body that was committed.
     */
    private fun recoverReadingBindingLocked(transaction: CloudReadingArchiveTransaction) {
        val versionId = transaction.newVersionId ?: return
        val server = transaction.bindingServer ?: return
        val owner = transaction.bindingOwner ?: return
        if (!validNoteId(versionId) || !validNoteId(owner)) return
        val binding = runCatching { BoundUploadSession(server, owner) }.getOrNull() ?: return
        val bindings = searchBindings ?: return
        val existing = bindings.readRecord(transaction.noteId) ?: return
        if (existing.binding != binding) return
        runCatching {
            bindings.markSynced(transaction.noteId, binding, transaction.newRevision, versionId)
        }
    }

    private fun readingBodyCommitted(transaction: CloudReadingArchiveTransaction): Boolean {
        val versionId = transaction.newVersionId ?: return false
        return store.cloudCommitMatches(transaction.noteId, versionId, transaction.newSourceSha256)
    }

    private fun installRecordingArchive(noteId: String, files: Map<String, ByteArray>) {
        val target = File(archiveRoot, noteId)
        require(!target.exists()) { "该笔记的录音归档已存在；不会覆盖本机原件" }
        val staging = File(archiveRoot, ".$noteId-${System.nanoTime()}")
        check(staging.mkdirs())
        try {
            files.forEach { (path, bytes) ->
                require(safeMaterialPath(path) && path.startsWith("recordings/"))
                val output = File(staging, path)
                check(output.parentFile!!.isDirectory || output.parentFile!!.mkdirs())
                output.writeBytes(bytes)
            }
            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
            check(staging.renameTo(target))
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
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
    private fun sha256(file: File) = MessageDigest.getInstance("SHA-256").let { digest ->
        file.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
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
