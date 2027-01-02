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

class NoteMaterialStore(
    private val root: File,
    private val notes: NoteFileStore,
    private val recordings: RecordingFileStore
) {
    private val blobs = NoteMaterialBlobs(File(root, "blobs"))

    /** Test-only deletion seam. Production leaves it null so each material remains independently retryable. */
    internal var deleteMaterialBlockedForTest: ((NoteMaterialFile) -> Unit)? = null
    internal var deleteBlobBlockedForTest: ((String) -> Unit)? = null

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
            readMaterialFile(manifestFile(id)), committed.files)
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

    internal fun currentNoteMaterialMatches(input: NoteMaterialInput): Boolean =
        notes.localMaterialBelongsTo(input.document)

    internal fun cleanupPinnedFiles(input: NoteMaterialInput): List<NoteMaterialFile> =
        synchronized(diskLock) { manifest(input).files }

    /** Returns every pinned hash outside [versionId]. An unreadable version fails closed. */
    fun referencedBlobHashes(versionId: String): Set<String> = synchronized(diskLock) {
        folders().filter { it.name != versionId }.flatMap { folder ->
            val input = read(folder.name)
            if (materialFileExists(manifestFile(input.id))) {
                val committed = NoteJson.decodeFromString<NoteMaterialManifest>(readMaterialFile(manifestFile(input.id)))
                require(committed.schemaVersion == 1 && committed.versionId == input.id &&
                    committed.noteId == input.document.id && committed.files.all { validMaterialDigest(it.sha256) })
                committed.files.map { it.sha256 }
            } else {
                val journal = File(folder, "files.json")
                if (materialFileExists(journal)) {
                    NoteJson.decodeFromString<List<NoteMaterialFile>>(readMaterialFile(journal)).map { it.sha256 }
                } else emptyList()
            }
        }.toSet()
    }

    /** Deletes only durable version metadata. The note index and server binding live elsewhere. */
    fun deleteVersionMetadata(id: String, noteId: String, serverVersionId: String? = null): Long = synchronized(diskLock) {
        val folder = directory(id)
        require(validNoteId(noteId))
        val attributes = fileAttributesIfPresent(folder)
        var input: NoteMaterialInput? = null
        if (attributes != null) {
            require(attributes.isDirectory) { "Material version is not a directory" }
            input = read(id)
            require(input.document.id == noteId) { "Material version note identity changed" }
        }
        var releasedBytes = 0L
        var metadataBytesBefore = 0L
        try {
            input?.let { materialInput ->
                serverVersionId?.let { confirmedServerVersionId ->
                    releasedBytes += notes.deleteEditHistoryAfterCompletedUpload(
                        materialInput.document,
                        confirmedServerVersionId,
                    )
                }
            }
            if (attributes != null) {
                metadataBytesBefore = directoryBytes(folder)
                check(folder.deleteRecursively()) { "Cannot delete material version metadata" }
                check(fileAttributesIfPresent(folder) == null) { "Cannot confirm material version metadata deletion" }
                releasedBytes += metadataBytesBefore
            }
            releasedBytes
        } catch (error: Exception) {
            val deletionFailure = error as? NoteMaterialDeletionException
            val remainingMetadataBytes = if (attributes != null) {
                runCatching { directoryBytes(folder) }.getOrDefault(metadataBytesBefore)
            } else {
                0L
            }
            val metadataBytesReleased = (metadataBytesBefore - remainingMetadataBytes).coerceAtLeast(0L)
            val cause = deletionFailure?.cause as? Exception ?: error
            throw NoteMaterialDeletionException(
                cause,
                releasedBytes + (deletionFailure?.releasedBytes ?: 0L) + metadataBytesReleased,
            )
        }
    }

    fun deleteBlob(hash: String): Long = synchronized(diskLock) {
        val file = blobs.file(hash)
        val attributes = fileAttributesIfPresent(file) ?: return@synchronized 0L
        if (!attributes.isRegularFile) throw NoteMaterialIdentityMismatchException()
        val size = attributes.size()
        deleteBlobBlockedForTest?.invoke(hash)
        check(file.delete()) { "Cannot delete pinned material blob" }
        check(fileAttributesIfPresent(file) == null) { "Cannot confirm pinned material blob deletion" }
        size
    }

    /** Rechecks references under the same disk lock as deletion. */
    fun deleteBlobIfUnreferenced(versionId: String, hash: String): Long = synchronized(diskLock) {
        if (hash in referencedBlobHashes(versionId)) {
            throw IllegalStateException("共享材料仍被其他本机版本引用")
        }
        deleteBlob(hash)
    }

    /**
     * Deletes both the content-addressed copy and the source file for one fixed-version record.
     * The reference check and both deletions share the same disk lock. A failed second deletion is
     * safe to retry because the first deletion is idempotent and the ledger keeps the record.
     */
    fun deleteLocalMaterialIfUnreferenced(
        versionId: String,
        input: NoteMaterialInput,
        file: NoteMaterialFile,
        serverVersionId: String?,
    ): Long = synchronized(diskLock) {
        val committed = manifest(input)
        val pinnedFile = committed.files.singleOrNull { it.path == file.path }
            ?: throw NoteMaterialIdentityMismatchException()
        if (pinnedFile.sha256 != file.sha256 || pinnedFile.sizeBytes != file.sizeBytes) {
            throw NoteMaterialIdentityMismatchException()
        }
        val blob = blobs.file(pinnedFile.sha256)
        val blobAttributes = fileAttributesIfPresent(blob)
        if (blobAttributes != null) {
            if (!blobAttributes.isRegularFile) throw NoteMaterialIdentityMismatchException()
            blobs.verify(pinnedFile)
        }
        // A retry may find both copies gone after interruption between deletion and ledger update.
        // The source store still verifies any copy that remains before removing it.
        if (pinnedFile.sha256 in referencedBlobHashes(versionId)) {
            throw IllegalStateException("共享材料仍被其他本机版本引用")
        }
        val recordingParts = if (pinnedFile.path.startsWith("recordings/")) {
            pinnedFile.path.split('/').also {
                require(it.size == 3 && validNoteId(it[1])) { "Invalid recording material path" }
            }
        } else {
            null
        }
        val sourceFiles = when {
            pinnedFile.path == "note.json" || pinnedFile.path == "document.md" || pinnedFile.path.startsWith("assets/") ->
                notes.filesForMaterialCleanup(input.document.id, pinnedFile.path)
            recordingParts != null -> recordings.filesForMaterialCleanup(recordingParts[1], recordingParts[2])
            else -> throw IllegalArgumentException("Unsupported local material path: " + pinnedFile.path)
        }
        val recordingSession = recordingParts?.let { parts ->
            input.recordings.singleOrNull { it.id == parts[1] }
                ?: throw IllegalArgumentException("Recording material is not in the frozen version")
        }
        val recordingChunk = recordingParts?.let { parts ->
            if (parts[2] == "manifest.json") null else recordingSession?.chunks?.singleOrNull {
                it.fileName == parts[2]
            } ?: throw IllegalArgumentException("Recording chunk is not in the frozen version")
        }
        val pinnedRecordingManifest = recordingParts?.let { parts ->
            committed.files.singleOrNull { it.path == "recordings/" + parts[1] + "/manifest.json" }
                ?: throw NoteMaterialIdentityMismatchException()
        }
        val sourceBytesBefore = existingMaterialBytes(sourceFiles)
        val blobBytesBefore = existingMaterialBytes(listOf(blob))
        try {
            deleteMaterialBlockedForTest?.invoke(pinnedFile)
            var released = if (recordingParts == null) {
                notes.deletePersistedMaterial(
                    input.document, pinnedFile.path, serverVersionId, pinnedFile.sha256, pinnedFile.sizeBytes,
                )
            } else {
                try {
                    recordings.deleteMaterialPath(
                        recordingParts[1],
                        recordingParts[2],
                        recordingChunk,
                        expectedSha256 = pinnedFile.sha256,
                        expectedSizeBytes = pinnedFile.sizeBytes,
                        expectedManifestSha256 = pinnedRecordingManifest?.sha256,
                        expectedManifestSizeBytes = pinnedRecordingManifest?.sizeBytes,
                    )
                } catch (_: RecordingMaterialIdentityMismatchException) {
                    throw NoteMaterialIdentityMismatchException()
                }
            }
            if (fileAttributesIfPresent(blob) != null) {
                released += deleteBlob(pinnedFile.sha256)
            }
            released
        } catch (error: Exception) {
            val releasedBytes = runCatching {
                val sourceBytesAfter = existingMaterialBytes(sourceFiles)
                val blobBytesAfter = existingMaterialBytes(listOf(blob))
                (sourceBytesBefore - sourceBytesAfter).coerceAtLeast(0L) +
                    (blobBytesBefore - blobBytesAfter).coerceAtLeast(0L)
            }.getOrDefault(0L)
            throw NoteMaterialDeletionException(error, releasedBytes)
        }
    }

    private fun existingMaterialBytes(files: List<File>): Long = files.fold(0L) { total, file ->
        val attributes = fileAttributesIfPresent(file) ?: return@fold total
        if (!attributes.isRegularFile) throw NoteMaterialIdentityMismatchException()
        Math.addExact(total, attributes.size())
    }

    private fun directoryBytes(directory: File): Long = directory.walkTopDown().fold(0L) { total, file ->
        val attributes = fileAttributesIfPresent(file)
            ?: throw IllegalStateException("Material metadata changed during cleanup")
        when {
            attributes.isRegularFile -> Math.addExact(total, attributes.size())
            attributes.isDirectory -> total
            else -> throw NoteMaterialIdentityMismatchException()
        }
    }

    private fun fileAttributesIfPresent(file: File): java.nio.file.attribute.BasicFileAttributes? = try {
        java.nio.file.Files.readAttributes(
            file.toPath(),
            java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
    } catch (_: java.nio.file.NoSuchFileException) {
        null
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
            require(session.materializable)
            require(session.recoveryPcmSamples == 0L && session.recoveryPcmSegment == null)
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
                    validateRecordingAudio(file, chunk)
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
        fun at(noBackupDirectory: File) = NoteMaterialStore(File(noBackupDirectory, "note-material-versions"),
            NoteFileStore(File(noBackupDirectory, "notes")), RecordingFileStore(File(noBackupDirectory, "recordings")))
    }
}
