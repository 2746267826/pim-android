package com.pim.app.notes

import android.graphics.Bitmap
import com.pim.app.recording.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

internal data class BlobCleanupResult(
    val failures: List<String> = emptyList(),
    val failedHashes: List<String> = emptyList(),
    val deletedHashes: List<String> = emptyList(),
    val deletedBytes: Long = 0,
)

internal sealed interface BlobReferenceScan {
    data class Known(val hashes: Set<String>) : BlobReferenceScan
    data class Indeterminate(val reason: String) : BlobReferenceScan
}

class NoteMaterialStore(
    private val root: File,
    private val notes: NoteFileStore,
    private val recordings: RecordingFileStore
) {
    private val blobs = NoteMaterialBlobs(File(root, "blobs"))

    fun hasVersion(id: String): Boolean = synchronized(diskLock) {
        require(validNoteId(id))
        materialFileExists(inputFile(id))
    }

    internal suspend fun recoverRetentionStaging(): NoteRetentionStaging.RecoveryReport =
        NoteRetentionStaging.recover(root)

    internal fun hasCommittedDeletionForCleanup(id: String): Boolean =
        NoteRetentionStaging.committedDeletion(root, id) != null

    fun stageVersionForCleanup(id: String): File? = synchronized(diskLock) {
        require(validNoteId(id))
        NoteRetentionStaging.stage(root, id)
    }

    internal fun discardStagedForCleanup(staged: File): NoteRetentionStaging.DiscardOutcome =
        NoteRetentionStaging.discard(staged)

    internal fun restoreStagedForCleanup(staged: File): NoteRetentionStaging.RestoreOutcome =
        NoteRetentionStaging.restore(root, staged)

    /**
     * 固定稿的 `note` 是打包后的契约形状。只有本机当前笔记仍逐字对应它时，
     * 删除本机正文才不会丢掉上传之后的新编辑。
     */
    fun matchesPackagedNote(id: String, local: NoteDocument): Boolean = synchronized(diskLock) {
        val input = read(id)
        input.document.id == local.id && input.document.revision == local.revision &&
            input.note == packagedSource(local)
    }

    /**
     * 逐项核对本机原件仍与已上传清单一致。任何缺失或摘要变化都返回原因，
     * 调用方必须保留原件而不是继续删除。
     */
    fun verifyLocalSources(id: String): List<String> = synchronized(diskLock) {
        val input = read(id)
        val committed = manifest(input)
        val note = notes.read(input.document.id)
        val problems = mutableListOf<String>()
        fun verify(path: String, file: File, expectedSha: String, expectedSize: Long) {
            if (!file.isFile) {
                problems += "$path 缺失"
                return
            }
            if (file.length() != expectedSize) {
                problems += "$path 长度已变化"
                return
            }
            val actual = file.inputStream().use { materialDigest(it) }
            if (actual != expectedSha) problems += "$path 摘要已变化"
        }
        committed.files.forEach { file ->
            when (file.kind) {
                NoteMaterialKind.Document -> {
                    val bytes = packagedSource(note).toString().toByteArray(Charsets.UTF_8)
                    if (bytes.size.toLong() != file.sizeBytes || materialDigest(bytes.inputStream()) != file.sha256) {
                        problems += "${file.path} 与当前正文不一致"
                    }
                }
                NoteMaterialKind.Markdown -> {
                    val bytes = notes.markdown(note).toByteArray(Charsets.UTF_8)
                    if (bytes.size.toLong() != file.sizeBytes || materialDigest(bytes.inputStream()) != file.sha256) {
                        problems += "${file.path} 与当前正文不一致"
                    }
                }
                NoteMaterialKind.Photo -> {
                    val block = note.blocks.firstOrNull { it.string("id") == file.blockId }
                    if (block == null) problems += "${file.path} 对应照片块缺失"
                    else verify(file.path, notes.materialFile(note.id, NoteFileStore.photoPath(block)), file.sha256, file.sizeBytes)
                }
                NoteMaterialKind.InkPreview -> {
                    val block = note.blocks.firstOrNull { it.string("id") == file.blockId }
                    if (block == null) problems += "${file.path} 对应手写块缺失"
                    else verify(file.path, notes.materialFile(note.id, NoteFileStore.inkPath(block)), file.sha256, file.sizeBytes)
                }
                NoteMaterialKind.RecordingManifest -> {
                    val session = input.recordings.firstOrNull { it.id == file.recordingId }
                    if (session == null) problems += "${file.path} 对应录音会话缺失"
                    else {
                        val bytes = NoteJson.encodeToString(session).toByteArray(Charsets.UTF_8)
                        if (bytes.size.toLong() != file.sizeBytes || materialDigest(bytes.inputStream()) != file.sha256) {
                            problems += "${file.path} 与录音清单不一致"
                        }
                    }
                }
                NoteMaterialKind.AudioChunk -> {
                    val session = input.recordings.firstOrNull { it.id == file.recordingId }
                    val chunk = session?.chunks?.firstOrNull {
                        it.segment == file.segment && it.index == file.chunkIndex
                    }
                    if (chunk == null) problems += "${file.path} 对应录音分块缺失"
                    else verify(file.path, recordings.audioFile(session!!.id, chunk), file.sha256, file.sizeBytes)
                }
            }
        }
        problems
    }

    /** 本机固定材料目录（含 Blob）的实际占用，用于设置页的当前设备占用。 */
    fun storeBytes(): Long = synchronized(diskLock) {
        if (!root.isDirectory) return@synchronized 0L
        root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun blobHashesReferencedElsewhere(excludedVersionId: String): Set<String> = synchronized(diskLock) {
        when (val scan = referencedBlobHashesLocked(excludedVersionId)) {
            is BlobReferenceScan.Known -> scan.hashes
            is BlobReferenceScan.Indeterminate -> throw IllegalStateException(scan.reason)
        }
    }

    /**
     * A fixed version is part of the shared-blob reference index as soon as either its
     * completeness manifest or its prepare journal exists. Any unreadable or malformed
     * index makes the whole scan indeterminate: callers must not treat missing references
     * as absent references.
     */
    private fun referencedBlobHashesLocked(excludedVersionId: String): BlobReferenceScan {
        val versionFolders = try {
            folders()
        } catch (error: Exception) {
            return BlobReferenceScan.Indeterminate(
                "共享材料引用索引暂时不可读：无法列出本机固定版本（${error.message ?: error.javaClass.simpleName}）",
            )
        }
        val hashes = mutableSetOf<String>()
        for (folder in versionFolders) {
            if (folder.name == excludedVersionId) continue
            val manifest = File(folder, "manifest.json")
            val journal = File(folder, "files.json")
            val manifestExists = materialFileExists(manifest)
            val journalExists = materialFileExists(journal)
            // A version directory with only input.json is still preparing and has not
            // pinned any shared blob yet. It is not part of the reference index.
            if (!manifestExists && !journalExists) continue
            if (manifestExists) {
                val parsed = try {
                    NoteJson.decodeFromString<NoteMaterialManifest>(readMaterialFile(manifest))
                } catch (error: Exception) {
                    return BlobReferenceScan.Indeterminate(
                        "共享材料引用索引暂时不可读：固定版本 ${folder.name} 的 manifest.json" +
                            "（${error.message ?: error.javaClass.simpleName}）",
                    )
                }
                hashes += parsed.files.map { it.sha256 }
            }
            if (journalExists) {
                val parsed = try {
                    NoteJson.decodeFromString<List<NoteMaterialFile>>(readMaterialFile(journal))
                } catch (error: Exception) {
                    return BlobReferenceScan.Indeterminate(
                        "共享材料引用索引暂时不可读：固定版本 ${folder.name} 的 files.json" +
                            "（${error.message ?: error.javaClass.simpleName}）",
                    )
                }
                hashes += parsed.map { it.sha256 }
            }
        }
        return BlobReferenceScan.Known(hashes)
    }

    fun recordingIdsReferencedElsewhere(excludedVersionId: String): Set<String> = synchronized(diskLock) {
        folders().filter { it.name != excludedVersionId }.flatMap { folder ->
            runCatching {
                NoteJson.decodeFromString<NoteMaterialInput>(readMaterialFile(File(folder, "input.json")))
                    .recordings.map { it.id }
            }.getOrDefault(emptyList())
        }.toSet()
    }

    /**
     * 引用复核与删除必须在同一临界区完成。准备任务会在 [prepare] 中复用同一 SHA-256 并把
     * 新引用写入 `files.json`/`manifest.json`；若先扫描后删除，旧候选会删掉新版仍需的 Blob。
     * 这里在删除前重新扫描所有其他固定版本，只回收仍无人引用且删除成功的文件。
     */
    internal fun deleteUnreferencedBlobsForVersion(
        excludedVersionId: String,
        candidates: Collection<String>,
        delete: (File) -> Boolean = { it.delete() },
    ): BlobCleanupResult = synchronized(diskLock) {
        val wanted = candidates.distinct().filter(::validMaterialDigest)
        val scan = referencedBlobHashesLocked(excludedVersionId)
        if (scan is BlobReferenceScan.Indeterminate) {
            // Fail closed: keep every candidate byte and path untouched and let the
            // existing retryable failure state ask for a complete scan again.
            return@synchronized if (wanted.isEmpty()) BlobCleanupResult()
            else BlobCleanupResult(failures = listOf(scan.reason), failedHashes = wanted)
        }
        val keep = (scan as BlobReferenceScan.Known).hashes
        val failures = mutableListOf<String>()
        val failedHashes = mutableListOf<String>()
        val deletedHashes = mutableListOf<String>()
        var deletedBytes = 0L
        wanted.forEach { hash ->
            if (hash in keep) return@forEach
            val file = blobs.file(hash)
            if (!file.isFile) return@forEach
            val size = file.length()
            if (delete(file)) {
                deletedHashes += hash
                deletedBytes += size
            } else {
                failures += "共享材料 $hash 暂未删除"
                failedHashes += hash
            }
        }
        BlobCleanupResult(failures, failedHashes, deletedHashes, deletedBytes)
    }

    fun hasUnreadySibling(noteId: String, excludedVersionId: String): Boolean = synchronized(diskLock) {
        entries().any { entry ->
            entry.noteId == noteId && entry.id != excludedVersionId && entry.phase != NoteMaterialPhase.Ready
        }
    }

    fun create(note: NoteDocument, sessions: List<RecordingSession>): NoteMaterialInput = synchronized(diskLock) {
        note.validate()
        val candidate = NoteMaterialInput(newNoteId(), System.currentTimeMillis(), packagedSource(note),
            sessions.sortedWith(compareBy({ it.createdAtMillis }, { it.id })))
        validate(candidate)
        // Duplicate taps/retries reuse a durable request, including its original recording set.
        val key = identity(candidate)
        for (folder in folders()) {
            val old = runCatching { read(folder.name) }.getOrNull() ?: continue
            if (identity(old) == key) return@synchronized old
        }
        writeMaterialFile(inputFile(candidate.id)) { it.write(NoteJson.encodeToString(candidate).toByteArray(Charsets.UTF_8)) }
        candidate
    }

    fun entries(): List<NoteMaterialEntry> = synchronized(diskLock) {
        folders().map { folder ->
            try {
                val input = read(folder.name)
                val manifest = if (materialFileExists(manifestFile(input.id))) manifest(input) else null
                val statusFile = File(folder, "status.json")
                val status = if (materialFileExists(statusFile)) NoteJson.decodeFromString<NoteMaterialStatus>(readMaterialFile(statusFile)) else null
                val phase = if (status?.phase == NoteMaterialPhase.Failed) NoteMaterialPhase.Failed
                    else if (manifest != null) NoteMaterialPhase.Ready else NoteMaterialPhase.Preparing
                NoteMaterialEntry(input.id, input.document.id, input.document.revision, input.createdAtMillis, phase, status?.problem,
                    manifest?.files?.size ?: 0, manifest?.files?.sumOf { it.sizeBytes } ?: 0,
                    input.recordings.size, input.recordings.sumOf { it.chunks.map { chunk -> chunk.segment }.distinct().size }, input.recordings)
            } catch (_: Exception) {
                NoteMaterialEntry(folder.name, null, null, null, NoteMaterialPhase.Failed, NoteMaterialProblem.Unreadable)
            }
        }.sortedByDescending { it.createdAtMillis ?: Long.MAX_VALUE }
    }

    fun read(id: String): NoteMaterialInput = synchronized(diskLock) {
        NoteJson.decodeFromString<NoteMaterialInput>(readMaterialFile(inputFile(id))).also {
            require(it.id == id); validate(it)
        }
    }

    fun uploadSnapshot(id: String): NoteUploadSnapshot = synchronized(diskLock) {
        val input = read(id)
        val ready = entries().single { it.id == id }
        require(ready.phase == NoteMaterialPhase.Ready) { "Material is not ready" }
        val committed = manifest(input)
        val inputJson = readMaterialFile(inputFile(id))
        require(materialDigest(inputJson) == committed.inputSha256) { "Pinned input bytes changed" }
        NoteUploadSnapshot(id, input.document.id, input.document.revision, inputJson,
            readMaterialFile(manifestFile(id)), committed.files, input.recordings)
    }

    /** Read one pinned file by its manifest path; used by F09 copy/merge without unpacking a whole version. */
    internal fun readMaterialBytes(id: String, path: String): ByteArray = synchronized(diskLock) {
        val input = read(id)
        val file = manifest(input).files.singleOrNull { it.path == path }
            ?: throw IllegalArgumentException("固定版本中没有该材料：$path")
        require(file.sizeBytes in 0..MAX_READABLE_MATERIAL_BYTES) { "固定材料超过单文件读取上限" }
        val bytes = blobs.file(file.sha256).readBytes()
        require(bytes.size.toLong() == file.sizeBytes &&
            materialDigest(bytes.inputStream()) == file.sha256) { "固定材料读取校验失败：$path" }
        bytes
    }

    fun uploadPart(id: String, fileIndex: Int, partIndex: Int, partSize: Int, checkActive: () -> Unit = {}): ByteArray = synchronized(diskLock) {
        require(partSize in 1..1_048_576 && partIndex >= 0)
        val snapshot = uploadSnapshot(id)
        val file = snapshot.files[fileIndex]
        blobs.verify(file, checkActive)
        val position = partIndex.toLong() * partSize
        require(position < file.sizeBytes)
        val bytes = ByteArray(minOf(partSize.toLong(), file.sizeBytes - position).toInt())
        java.io.RandomAccessFile(blobs.file(file.sha256), "r").use { stream ->
            stream.seek(position); stream.readFully(bytes)
        }
        checkActive(); bytes
    }

    fun prepare(id: String, checkActive: () -> Unit = {}): NoteMaterialManifest = synchronized(diskLock) {
        val input = read(id)
        if (materialFileExists(manifestFile(id))) {
            val committed = manifest(input)
            committed.files.forEach { blobs.verify(it, checkActive) }
            status(id, NoteMaterialStatus(NoteMaterialPhase.Ready))
            return@synchronized committed
        }
        val journalFile = File(directory(id), "files.json")
        val pinned = if (materialFileExists(journalFile)) NoteJson.decodeFromString<List<NoteMaterialFile>>(readMaterialFile(journalFile)).toMutableList()
            else mutableListOf()
        val sources = sources(input)
        require(pinned.map { it.path }.distinct().size == pinned.size)
        require(pinned.all { file -> sources.any { it.matches(file) } }) { "Unknown staged material" }
        for (source in sources) {
            checkActive()
            val existing = pinned.singleOrNull { it.path == source.path }
            if (existing != null) { blobs.verify(existing, checkActive); continue }
            val content = source.open()
            val size = content.size
            val hash = blobs.pin(size, source.expectedHash, checkActive, content.open)
            pinned += source.descriptor(hash, size)
            writeMaterialFile(journalFile) { it.write(NoteJson.encodeToString(pinned).toByteArray(Charsets.UTF_8)) }
        }
        val result = NoteMaterialManifest(id, input.document.id, input.document.revision,
            materialDigest(NoteJson.encodeToString(input)), sources.map { source -> pinned.single { it.path == source.path } })
        // This is the only completeness marker. Partial journals are never exported as complete.
        writeMaterialFile(manifestFile(id)) { it.write(NoteJson.encodeToString(result).toByteArray(Charsets.UTF_8)) }
        status(id, NoteMaterialStatus(NoteMaterialPhase.Ready))
        result
    }

    fun retry(id: String) = synchronized(diskLock) {
        read(id)
        status(id, NoteMaterialStatus(NoteMaterialPhase.Preparing))
    }

    fun fail(id: String, problem: NoteMaterialProblem) = synchronized(diskLock) {
        status(id, NoteMaterialStatus(NoteMaterialPhase.Failed, problem))
    }

    fun export(id: String, output: OutputStream, checkActive: () -> Unit = {}) = synchronized(diskLock) {
        val input = read(id)
        val committed = try {
            manifest(input).also { it.files.forEach { file -> blobs.verify(file, checkActive) } }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            // Source corruption invalidates readiness; a later destination failure must not.
            runCatching { status(id, NoteMaterialStatus(NoteMaterialPhase.Failed, NoteMaterialProblem.Incomplete)) }
            throw error
        }
        ZipOutputStream(output).use { zip ->
            fun entry(path: String, write: () -> Unit) { zip.putNextEntry(ZipEntry(path)); write(); zip.closeEntry() }
            entry("material-version.json") { zip.write(NoteJson.encodeToString(input).toByteArray(Charsets.UTF_8)) }
            entry("materials.json") { zip.write(NoteJson.encodeToString(committed).toByteArray(Charsets.UTF_8)) }
            committed.files.forEach { file ->
                checkActive()
                entry(file.path) {
                    blobs.file(file.sha256).inputStream().use { stream ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) { checkActive(); val count = stream.read(buffer); if (count < 0) break; zip.write(buffer, 0, count) }
                    }
                }
            }
        }
    }

    private fun manifest(input: NoteMaterialInput): NoteMaterialManifest {
        val result = NoteJson.decodeFromString<NoteMaterialManifest>(readMaterialFile(manifestFile(input.id)))
        require(result.schemaVersion == 1 && result.versionId == input.id && result.noteId == input.document.id && result.revision == input.document.revision)
        require(result.inputSha256 == materialDigest(NoteJson.encodeToString(input)))
        val sources = sources(input)
        require(result.files.size == sources.size && sources.zip(result.files).all { (source, file) -> source.matches(file) }) { "Incomplete material manifest" }
        return result
    }

    private fun validate(input: NoteMaterialInput) {
        require(input.schemaVersion == 1 && validNoteId(input.id))
        input.document.validate()
        require(input.recordings.map { it.id }.distinct().size == input.recordings.size)
        input.recordings.forEach { session ->
            require(session.schemaVersion == 1 && validNoteId(session.id) && session.noteId == input.document.id)
            require(!session.active && session.problem != RecordingProblem.Damaged && session.problem != RecordingProblem.Storage)
            require(session.samples > 0 && session.currentSegment > 0)
            require(session.chunks.all { it.samples >= 0 && it.segment in 1..session.currentSegment && it.index > 0 })
            require(session.chunks.map { it.fileName }.distinct().size == session.chunks.size)
        }
    }

    private fun sources(input: NoteMaterialInput): List<Source> {
        val note = input.document
        val result = mutableListOf(bytes("note.json", NoteMaterialKind.Document, note.source.toString()),
            bytes("document.md", NoteMaterialKind.Markdown, notes.markdown(note)))
        require(note.blocks.none { it.string("kind") == "legacyQuickNote" }) {
            "旧快速记录附件仅保留授权引用，不能作为完整材料上传或导出；原始记录仍保存在来源服务器。"
        }
        note.blocks.forEach { block -> when (block.string("kind")) {
            "markdown" -> Unit
            "photo" -> {
                val hash = block.string("sha256")
                require(validMaterialDigest(hash) && block.string("mimeType") in setOf("image/jpeg", "image/png", "image/webp"))
                result += Source(NoteFileStore.photoPath(block), NoteMaterialKind.Photo, blockId = block.string("id"), expectedHash = hash) {
                    val file = notes.photoFile(note.id, block.string("assetId"))
                    require(file.isFile) { "Missing photo" }
                    Content(file.length()) { file.inputStream() }
                }
            }
            "ink" -> result += Source(NoteFileStore.inkPath(block), NoteMaterialKind.InkPreview, blockId = block.string("id")) {
                // Render from the frozen vector, without rewriting the live document's preview cache.
                val output = ByteArrayOutputStream()
                val bitmap = InkRendering.bitmap(inkOf(block))
                try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { bitmap.recycle() }
                val data = output.toByteArray()
                Content(data.size.toLong()) { data.inputStream() }
            }
            else -> error("Unknown extension prevents complete material version")
        } }
        input.recordings.forEach { session ->
            val prefix = "recordings/${session.id}"
            result += bytes("$prefix/manifest.json", NoteMaterialKind.RecordingManifest, NoteJson.encodeToString(session), session.id)
            session.chunks.forEach { chunk ->
                result += Source("$prefix/${chunk.fileName}", NoteMaterialKind.AudioChunk, recordingId = session.id,
                    segment = chunk.segment, chunkIndex = chunk.index, samples = chunk.samples) {
                    val file = recordings.audioFile(session.id, chunk)
                    require(file.isFile) { "Missing recording chunk" }
                    PcmWavFile.validate(file, chunk.samples)
                    Content(file.length()) { file.inputStream() }
                }
            }
        }
        require(result.map { it.path }.distinct().size == result.size) { "Duplicate material paths" }
        return result
    }

    private fun identity(input: NoteMaterialInput) = noteMaterialIdentity(input.document, input.recordings)

    /**
     * 冻结稿的 `note` 是对外契约形状：本机可信编辑时钟以 `updatedAtMillis` 写出，未知时省略，
     * 且不再带出本机内部字段 `lastEditedAtMillis`。包内 `note.json`、`inputJson.note` 与清单
     * 摘要都取自同一份 [packagedSource]，因此三者一致；同版补传复用已冻结的原 JSON。
     */
    private fun packagedSource(note: NoteDocument): JsonObject {
        val base = note.source - "lastEditedAtMillis" - "updatedAtMillis" - NOTE_MATERIAL_SAVED_RECORDINGS
        val editedAt = note.lastEditedAtMillis ?: return JsonObject(base)
        return JsonObject(base + ("updatedAtMillis" to JsonPrimitive(editedAt)))
    }

    private fun bytes(path: String, kind: NoteMaterialKind, text: String, recordingId: String? = null) =
        Source(path, kind, recordingId = recordingId, expectedHash = materialDigest(text)) {
            val data = text.toByteArray(Charsets.UTF_8)
            Content(data.size.toLong()) { data.inputStream() }
        }

    private data class Content(val size: Long, val open: () -> InputStream)
    private data class Source(
        val path: String, val kind: NoteMaterialKind, val blockId: String? = null,
        val recordingId: String? = null, val segment: Int? = null, val chunkIndex: Int? = null,
        val samples: Long? = null, val expectedHash: String? = null, val open: () -> Content
    ) {
        fun descriptor(hash: String, size: Long) = NoteMaterialFile(path, kind, hash, size, blockId, recordingId, segment, chunkIndex, samples)
        fun matches(file: NoteMaterialFile) = validMaterialDigest(file.sha256) && file.sizeBytes >= 0 &&
            descriptor(file.sha256, file.sizeBytes) == file && (expectedHash == null || expectedHash == file.sha256)
    }

    private fun folders(): List<File> = if (!root.exists()) emptyList() else checkNotNull(root.listFiles()) { "Cannot list material versions" }
        .filter { it.isDirectory && validNoteId(it.name) }
    private fun directory(id: String): File { require(validNoteId(id)); return File(root, id) }
    private fun inputFile(id: String) = File(directory(id), "input.json")
    private fun manifestFile(id: String) = File(directory(id), "manifest.json")
    private fun status(id: String, value: NoteMaterialStatus) = writeMaterialFile(File(directory(id), "status.json")) {
        it.write(NoteJson.encodeToString(value).toByteArray(Charsets.UTF_8))
    }

    companion object {
        // Worker and editor stores share one disk transaction boundary in this single-process app.
        private val diskLock = Any()
        private const val MAX_READABLE_MATERIAL_BYTES = 64L * 1024 * 1024
        fun at(noBackupDirectory: File) = NoteMaterialStore(File(noBackupDirectory, "note-material-versions"),
            NoteFileStore(File(noBackupDirectory, "notes")), RecordingFileStore(File(noBackupDirectory, "recordings")))
    }
}
