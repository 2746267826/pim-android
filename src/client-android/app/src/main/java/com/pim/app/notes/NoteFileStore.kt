package com.pim.app.notes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.AtomicFile
import androidx.exifinterface.media.ExifInterface
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

data class NoteEntry(
    val id: String,
    val title: String,
    val damaged: Boolean = false,
    /** Specific, user-facing reason when this row could not be decoded; null for readable rows. */
    val readProblem: String? = null,
)

data class NoteImportQuarantineSummary(
    val retainedCount: Int = 0,
    val retainedBytes: Long = 0,
)

@Serializable
internal data class CloudStagingTransaction(
    val schemaVersion: Int = 1,
    val noteId: String,
    val staging: String,
    val backup: String,
)

@Serializable
internal data class CloudCommitRecord(
    val schemaVersion: Int = 1,
    val noteId: String,
    val versionId: String,
    val sourceSha256: String,
)

class NoteFileStore(private val root: File) {
    private val importLock = Any()

    fun saveInsertion(anchor: NoteInsertion): String {
        anchor.validate()
        val token = newNoteId()
        atomicWrite(insertionFile(token)) { it.write(NoteJson.encodeToString(anchor).toByteArray(Charsets.UTF_8)) }
        return token
    }

    fun readInsertion(token: String): NoteInsertion = NoteJson.decodeFromString<NoteInsertion>(
        AtomicFile(insertionFile(token)).readFully().toString(Charsets.UTF_8)
    ).also { it.validate() }

    fun removeInsertion(token: String) { AtomicFile(insertionFile(token)).delete() }

    private fun insertionFile(token: String): File {
        require(validNoteId(token))
        return File(root, ".insertions/$token.json")
    }

    fun entries(): List<NoteEntry> = dedupeNoteEntries(
        readableFolders().filter { it.isDirectory && validNoteId(it.name) }
            .sortedByDescending { it.lastModified() }.map { folder ->
                runCatching { read(folder.name).let { note -> NoteEntry(note.id, note.title) } }
                    .getOrElse { error ->
                        NoteEntry(
                            id = folder.name,
                            title = "无法读取的记录（原材料保留）",
                            damaged = true,
                            readProblem = noteRowReadProblemText(error),
                        )
                    }
            }
    )

    /**
     * A missing root is a legitimate empty library (first launch). A root that exists but cannot
     * be listed is a real read failure: returning an empty list here would show the first-launch
     * empty state and hide a permission/storage problem (A10 "首次读取失败与成功空集合是两种状态").
     */
    private fun readableFolders(): Array<File> {
        if (!root.exists()) return emptyArray()
        if (!root.isDirectory) throw IOException("Notes root is not a directory")
        if (!root.canRead()) throw SecurityException("Notes root is not readable")
        return root.listFiles() ?: throw IOException("Notes root cannot be listed")
    }

    fun read(id: String) = NoteDocument.decode(AtomicFile(File(directory(id), "note.json")).readFully().toString(Charsets.UTF_8))
        .also { require(it.id == id) }

    @Synchronized
    fun installCloudDocument(note: NoteDocument, files: Map<String, ByteArray>, cloudVersionId: String? = null) {
        val folder = directory(note.id)
        require(!folder.exists()) { "Local note already exists; refusing to replace it" }
        val staging = stageCloudDocument(note, files, cloudVersionId)
        try {
            check(folder.parentFile!!.isDirectory || folder.parentFile!!.mkdirs())
            check(staging.renameTo(folder)) { "Cannot atomically publish restored cloud note" }
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    /**
     * Writes a complete, validated cloud material set into a staging directory without
     * touching the visible note. A caller that later proves the local revision is still
     * clean can publish it with [publishStagedCloudDocument].
     */
    internal fun stageCloudDocument(
        note: NoteDocument,
        files: Map<String, ByteArray>,
        cloudVersionId: String? = null,
    ): File {
        note.validate()
        val expected = note.blocks.mapNotNull { block -> when (block.string("kind")) {
            "photo" -> photoPath(block)
            "ink" -> inkPath(block)
            else -> null
        } }.toSet()
        require(files.keys == expected && files.keys.all { it.startsWith("assets/") }) {
            "Cloud material set is incomplete or contains unknown files"
        }
        require(files.values.sumOf { it.size.toLong() } <= MAX_CLOUD_RESTORE_BYTES &&
            files.values.all { it.size <= MAX_PHOTO_BYTES }) { "Cloud material exceeds the local restore budget" }
        val staging = File(root, ".cloud-staging/${note.id}-${newNoteId()}")
        check(staging.mkdirs()) { "Cannot create cloud restore staging directory" }
        try {
            files.forEach { (path, bytes) ->
                require(path.startsWith("assets/") && path.split('/').size == 2 && !path.contains(".."))
                val output = File(staging, path)
                check(output.parentFile!!.isDirectory || output.parentFile!!.mkdirs())
                output.writeBytes(bytes)
            }
            note.blocks.filter { it.string("kind") == "photo" }.forEach { block ->
                val path = photoPath(block)
                val photo = File(staging, path)
                require(photo.isFile && photo.length() <= MAX_PHOTO_BYTES)
                require(validMaterialDigest(block.string("sha256")))
                require(photo.inputStream().use(::hashStream) == block.string("sha256")) { "Cloud photo integrity check failed" }
                require(block.string("mimeType") in setOf("image/jpeg", "image/png", "image/webp"))
                val preview = photoPreview(photo)
                require(preview != null) { "Cloud photo cannot be decoded" }
                preview.recycle()
            }
            note.blocks.filter { it.string("kind") == "ink" }.forEach { block ->
                val preview = File(staging, inkPath(block))
                require(preview.isFile && preview.length() <= MAX_INK_PREVIEW_BYTES)
                require(preview.inputStream().use { it.readNBytesCompat(8) }.contentEquals(PNG_SIGNATURE)) {
                    "Cloud ink preview is invalid"
                }
            }
            atomicWrite(File(staging, "note.json")) { it.write(note.source.toString().toByteArray(Charsets.UTF_8)) }
            if (cloudVersionId != null) {
                require(validNoteId(cloudVersionId)) { "Invalid cloud version identity" }
                val record = CloudCommitRecord(
                    noteId = note.id,
                    versionId = cloudVersionId,
                    sourceSha256 = hash(note.source.toString()),
                )
                atomicWrite(File(staging, CLOUD_COMMIT_FILE)) {
                    it.write(NoteJson.encodeToString(record).toByteArray(Charsets.UTF_8))
                }
            }
            return staging
        } catch (error: Exception) {
            staging.deleteRecursively()
            throw error
        }
    }

    /** Replaces an existing clean cloud copy after the old directory has been kept as a rollback. */
    @Synchronized
    internal fun publishStagedCloudDocument(staging: File, noteId: String) {
        require(staging.parentFile == File(root, ".cloud-staging") && staging.name.startsWith("$noteId-")) {
            "Cloud staging directory does not belong to this note"
        }
        val folder = directory(noteId)
        require(folder.isDirectory) { "Local cloud note is missing; refusing to publish a replacement" }
        val transaction = prepareCloudPublish(staging, noteId)
        val backup = File(root, ".cloud-staging/${transaction.backup}")
        val marker = cloudStagingMarker(noteId)
        try {
            check(folder.renameTo(backup)) { "Cannot keep the previous local cloud note before replacement" }
        } catch (error: Exception) {
            marker.delete()
            throw error
        }
        try {
            check(staging.renameTo(folder)) { "Cannot atomically publish the updated cloud note" }
        } catch (error: Exception) {
            if (!folder.exists() && backup.exists() && backup.renameTo(folder)) {
                marker.delete()
            }
            throw error
        }
        backup.deleteRecursively()
        marker.delete()
    }

    /** Writes the point-in-time transaction record for a directory swap without moving anything. */
    internal fun prepareCloudPublish(staging: File, noteId: String): CloudStagingTransaction {
        require(staging.parentFile == File(root, ".cloud-staging") && staging.name.startsWith("$noteId-")) {
            "Cloud staging directory does not belong to this note"
        }
        return CloudStagingTransaction(
            noteId = noteId,
            staging = staging.name,
            backup = "${noteId}-backup-${newNoteId()}",
        ).also { transaction ->
            writeCloudStagingTransaction(transaction)
        }
    }

    /**
     * Completes a directory swap interrupted by process death. The visible note is never
     * deleted without a verified complete copy: if the new staging is intact it is published,
     * otherwise the previous verified backup is restored. Both are validated as full note
     * packages (body plus every referenced photo/ink file) before use.
     */
    @Synchronized
    internal fun recoverCloudStaging() {
        val stagingRoot = File(root, ".cloud-staging")
        if (!stagingRoot.isDirectory) return
        stagingRoot.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".txn.json") }
            .forEach { marker -> runCatching { recoverCloudTransaction(stagingRoot, marker) } }
    }

    /**
     * Proves that the visible directory was atomically published from one exact cloud version.
     * The recorded digest is checked against note.json as well as the caller's expected digest,
     * so a concurrent directory swap cannot make an old record validate a different body.
     */
    internal fun cloudCommitMatches(noteId: String, versionId: String, sourceSha256: String): Boolean =
        runCatching {
            require(validNoteId(noteId) && validNoteId(versionId) && sourceSha256.matches(Regex("[0-9a-f]{64}")))
            val folder = directory(noteId)
            val record = NoteJson.decodeFromString<CloudCommitRecord>(
                AtomicFile(File(folder, CLOUD_COMMIT_FILE)).readFully().toString(Charsets.UTF_8),
            )
            val visibleSource = AtomicFile(File(folder, "note.json")).readFully()
            record.schemaVersion == 1 &&
                record.noteId == noteId &&
                record.versionId == versionId &&
                record.sourceSha256 == sourceSha256 &&
                hash(visibleSource) == sourceSha256
        }.getOrDefault(false)

    private fun recoverCloudTransaction(stagingRoot: File, marker: File) {
        val transaction = runCatching {
            NoteJson.decodeFromString<CloudStagingTransaction>(
                AtomicFile(marker).readFully().toString(Charsets.UTF_8),
            )
        }.getOrNull() ?: return
        if (transaction.schemaVersion != 1 || !validNoteId(transaction.noteId)) return
        if (marker.name != "${transaction.noteId}.txn.json") return
        val staging = File(stagingRoot, transaction.staging)
        val backup = File(stagingRoot, transaction.backup)
        if (staging.parentFile != stagingRoot || backup.parentFile != stagingRoot) return
        if (!transaction.staging.startsWith("${transaction.noteId}-") ||
            !transaction.backup.startsWith("${transaction.noteId}-backup-")
        ) return
        val folder = directory(transaction.noteId)
        if (validateCloudCopy(folder, transaction.noteId) != null) {
            staging.deleteRecursively()
            backup.deleteRecursively()
            marker.delete()
            return
        }
        val staged = validateCloudCopy(staging, transaction.noteId)
        val saved = validateCloudCopy(backup, transaction.noteId)
        when {
            staged != null -> {
                if (folder.exists()) {
                    val invalid = File(stagingRoot, "${transaction.noteId}-invalid-${newNoteId()}")
                    if (!folder.renameTo(invalid)) return
                }
                if (!staging.renameTo(folder)) return
                backup.deleteRecursively()
                marker.delete()
            }
            saved != null -> {
                if (folder.exists()) {
                    val invalid = File(stagingRoot, "${transaction.noteId}-invalid-${newNoteId()}")
                    if (!folder.renameTo(invalid)) return
                }
                if (!backup.renameTo(folder)) return
                staging.deleteRecursively()
                marker.delete()
            }
        }
    }

    /** Verifies a complete local cloud package without publishing anything. */
    private fun validateCloudCopy(folder: File, noteId: String): NoteDocument? = runCatching {
        require(folder.isDirectory)
        val note = NoteDocument.decode(
            AtomicFile(File(folder, "note.json")).readFully().toString(Charsets.UTF_8),
        )
        require(note.id == noteId)
        note.validate()
        note.blocks.filter { it.string("kind") == "photo" }.forEach { block ->
            val photo = File(folder, photoPath(block))
            require(photo.isFile && photo.length() > 0 && photo.length() <= MAX_PHOTO_BYTES)
            require(validMaterialDigest(block.string("sha256")))
            require(photo.inputStream().use(::hashStream) == block.string("sha256"))
            require(block.string("mimeType") in setOf("image/jpeg", "image/png", "image/webp"))
        }
        note.blocks.filter { it.string("kind") == "ink" }.forEach { block ->
            val preview = File(folder, inkPath(block))
            require(preview.isFile && preview.length() <= MAX_INK_PREVIEW_BYTES)
            require(preview.inputStream().use { it.readNBytesCompat(8) }.contentEquals(PNG_SIGNATURE))
        }
        val noteBytes = AtomicFile(File(folder, "note.json")).readFully()
        val commit = File(folder, CLOUD_COMMIT_FILE).takeIf { it.isFile }?.let { file ->
            NoteJson.decodeFromString<CloudCommitRecord>(AtomicFile(file).readFully().toString(Charsets.UTF_8))
        }
        if (commit != null) {
            require(commit.schemaVersion == 1 && commit.noteId == noteId && validNoteId(commit.versionId))
            require(commit.sourceSha256 == hash(noteBytes))
        }
        note
    }.getOrNull()

    private fun writeCloudStagingTransaction(transaction: CloudStagingTransaction) {
        val stagingRoot = File(root, ".cloud-staging")
        check(stagingRoot.isDirectory || stagingRoot.mkdirs())
        atomicWrite(cloudStagingMarker(transaction.noteId)) {
            it.write(NoteJson.encodeToString(transaction).toByteArray(Charsets.UTF_8))
        }
    }

    private fun cloudStagingMarker(noteId: String): File {
        require(validNoteId(noteId))
        return File(root, ".cloud-staging/$noteId.txn.json")
    }

    /** Returns null only when the entire stable-ID directory is definitely absent. */
    fun readForCreate(id: String): NoteDocument? {
        val folder = directory(id)
        val folderAttributes = try {
            Files.readAttributes(folder.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        }
        require(folderAttributes.isDirectory) { "Stable note target exists but is not a readable note directory" }
        val manifest = File(folder, "note.json")
        val backup = File(folder, "note.json.bak")
        require(existsDefinitely(manifest) || existsDefinitely(backup)) {
            "Stable note target already contains local material without a readable note manifest; refusing overwrite"
        }
        return read(id)
    }

    private fun existsDefinitely(file: File): Boolean = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        true
    } catch (_: NoSuchFileException) {
        false
    }

    @Synchronized fun save(note: NoteDocument) {
        note.validate()
        val folder = directory(note.id).apply { check(isDirectory || mkdirs()) }
        val manifest = AtomicFile(File(folder, "note.json"))
        val previous = if (manifest.baseFile.exists() || File(folder, "note.json.bak").exists()) {
            read(note.id)
        } else {
            null
        }
        if (previous != null) {
            require(previous.revision < note.revision || previous.source == note.source) { "Refusing stale document write" }
        }
        prepareInk(note)
        // The editable source is authoritative; previews are regenerable, version-specific projections.
        atomicWrite(File(folder, "note.json")) { it.write(note.source.toString().toByteArray(Charsets.UTF_8)) }
        if (previous != null && previous.source != note.source) {
            File(folder, CLOUD_COMMIT_FILE).delete()
        }
    }

    private fun prepareInk(note: NoteDocument, regenerate: Boolean = false) {
        val folder = directory(note.id)
        note.blocks.filter { it.string("kind") == "ink" }.forEach { block ->
            val target = File(folder, inkPath(block))
            if (regenerate || !target.exists()) atomicWrite(target) { stream ->
                val bitmap = InkRendering.bitmap(inkOf(block))
                try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) } finally { bitmap.recycle() }
            }
        }
    }

    fun importPhoto(id: String, input: InputStream): JsonObject {
        val asset = newNoteId()
        val file = File(directory(id), "assets/$asset.pending")
        atomicWrite(file) { output ->
            val bytes = ByteArray(32 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                total += count
                require(total <= MAX_PHOTO_BYTES) { "Photo exceeds local import limit" }
                output.write(bytes, 0, count)
            }
            require(total > 0)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outMimeType in setOf("image/jpeg", "image/png", "image/webp")) {
            "Unsupported or invalid photo; original staging material retained"
        }
        val decoded = photoPreview(file)
        require(decoded != null) { "Image header exists but pixels cannot be decoded" }
        decoded.recycle()
        val target = File(directory(id), "assets/$asset.${photoExtension(bounds.outMimeType)}")
        check(!target.exists() && file.renameTo(target)) { "Cannot finalize private photo" }
        return buildJsonObject {
            put("id", newNoteId()); put("kind", "photo"); put("assetId", asset)
            put("mimeType", bounds.outMimeType); put("sha256", target.inputStream().use { hashStream(it) })
        }
    }

    fun photoFile(id: String, asset: String): File {
        require(validNoteId(asset))
        return listOf("jpg", "png", "webp").map { File(directory(id), "assets/$asset.$it") }.firstOrNull { it.isFile }
            ?: File(directory(id), "assets/$asset.jpg")
    }

    @Synchronized fun exportDocument(note: NoteDocument, output: OutputStream) {
        note.validate()
        prepareInk(note, regenerate = true)
        val folder = directory(note.id)
        val materials = note.blocks.mapNotNull { block -> when (block.string("kind")) {
            "photo" -> photoPath(block)
            "ink" -> inkPath(block)
            else -> null
        } }.distinct()
        require(materials.all { File(folder, it).isFile }) { "Missing document material" }
        note.blocks.filter { it.string("kind") == "photo" }.forEach { block ->
            val actual = File(folder, photoPath(block)).inputStream().use { hashStream(it) }
            require(block["sha256"]?.jsonPrimitive?.content == actual) { "Photo integrity check failed" }
        }
        // Unknown extensions cannot be safely packaged unless their material semantics are known.
        require(note.blocks.all { it.string("kind") in setOf("markdown", "photo", "ink") }) { "Unknown extension prevents complete export" }
        ZipOutputStream(output).use { zip ->
            fun entry(name: String, write: () -> Unit) {
                zip.putNextEntry(ZipEntry(name)); write(); zip.closeEntry()
            }
            entry("note.json") {
                val exported = JsonObject(note.source - NOTE_MATERIAL_SAVED_RECORDINGS -
                    NOTE_MATERIAL_SAVED_SAMPLES)
                zip.write(exported.toString().toByteArray(Charsets.UTF_8))
            }
            entry("document.md") { zip.write(markdown(note).toByteArray(Charsets.UTF_8)) }
            materials.forEach { path -> entry(path) { File(folder, path).inputStream().use { it.copyTo(zip) } } }
        }
    }

    fun importDocument(input: InputStream): NoteDocument = synchronized(importLock) {
        importDocumentLocked(input)
    }

    private fun importDocumentLocked(input: InputStream): NoteDocument {
        val id = newNoteId()
        val importRoot = File(root, ".import-failures")
        val stagingRoot = File(root, ".import-staging")
        check(stagingRoot.isDirectory || stagingRoot.mkdirs()) { "Cannot create import staging directory" }
        recoverAbandonedImports()
        check(abandonedImportEntries().isEmpty()) {
            "An earlier interrupted import is still preserved; resolve its recovery data before retrying"
        }
        check(stagingRoot.usableSpace >= MIN_IMPORT_SPACE_BYTES) { "Insufficient space to import the document package" }
        val staging = File(stagingRoot, id)
        check(staging.mkdirs()) { "Cannot create import staging folder" }
        try {
            val entries = mutableSetOf<String>()
            var manifest: ByteArray? = null
            var markdownProjection: ByteArray? = null
            val stagedAssets = mutableSetOf<String>()
            var entryCount = 0
            var expandedBytes = 0L
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount++
                    require(entryCount <= MAX_ARCHIVE_ENTRIES) { "Document package has too many entries" }
                    require(validArchivePath(entry.name)) { "Unsafe document package path" }
                    require(entries.add(entry.name)) { "Duplicate document package path" }
                    require(!entry.isDirectory) { "Document package directories are not artifacts" }
                    val bytes = when {
                        entry.name == "note.json" -> readEntry(zip, MAX_MANIFEST_BYTES)
                        entry.name == "document.md" -> readEntry(zip, MAX_MARKDOWN_BYTES)
                        PHOTO_ENTRY.matches(entry.name) -> readEntry(zip, MAX_PHOTO_BYTES.toInt())
                        INK_ENTRY.matches(entry.name) -> readEntry(zip, MAX_INK_PREVIEW_BYTES)
                        else -> throw IllegalArgumentException("Unknown document package entry")
                    }
                    expandedBytes += bytes.size
                    require(expandedBytes <= MAX_EXPANDED_BYTES) { "Document package expands beyond the local budget" }
                    when {
                        entry.name == "note.json" -> manifest = bytes
                        entry.name == "document.md" -> markdownProjection = bytes
                        entry.name.startsWith("assets/") -> {
                            val target = File(staging, entry.name)
                            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
                            target.writeBytes(bytes)
                            stagedAssets += entry.name
                        }
                    }
                }
            }
            val exported = NoteDocument.decode(requireNotNull(manifest).toString(Charsets.UTF_8))
            requireNotNull(markdownProjection) { "Missing document.md projection" }
            require(exported.blocks.all { it.string("kind") in setOf("markdown", "photo", "ink") }) {
                "Package contains extensions with unknown material semantics"
            }
            exported.blocks.filter { it.string("kind") == "photo" }.forEach { block ->
                require(block.string("mimeType") in setOf("image/jpeg", "image/png", "image/webp"))
                val photo = File(staging, photoPath(block))
                require(photo.isFile && photo.length() <= MAX_PHOTO_BYTES)
                require(validMaterialDigest(block.string("sha256")))
                require(photo.inputStream().use(::hashStream) == block.string("sha256")) { "Photo integrity check failed" }
            }
            exported.blocks.filter { it.string("kind") == "ink" }.forEach { block ->
                val preview = File(staging, inkPath(block))
                require(preview.isFile) { "Missing editable ink preview" }
                require(preview.inputStream().use { it.readNBytesCompat(8) }.contentEquals(PNG_SIGNATURE)) {
                    "Editable ink preview is not a PNG"
                }
            }
            val imported = exported.copy(source = JsonObject(exported.source + mapOf(
                "id" to JsonPrimitive(id),
                "revision" to JsonPrimitive(0),
            )))
            imported.validate()
            require(markdownProjection!!.toString(Charsets.UTF_8) == markdown(imported)) {
                "document.md does not match the editable source"
            }
            val expectedAssets = imported.blocks.mapNotNull { block ->
                when (block.string("kind")) {
                    "photo" -> photoPath(block)
                    "ink" -> inkPath(block)
                    else -> null
                }
            }.toSet()
            require(stagedAssets == expectedAssets && expectedAssets.size == stagedAssets.size) {
                "Document package does not contain exactly the referenced materials"
            }
            atomicWrite(File(staging, "note.json")) {
                it.write(imported.source.toString().toByteArray(Charsets.UTF_8))
            }
            val target = directory(id)
            check(!target.exists() && staging.renameTo(target)) { "Cannot finalize imported document" }
            val visible = read(id)
            require(visible.id == imported.id && visible.blocks == imported.blocks)
            return visible
        } catch (error: Exception) {
            // Keep the exact received entries for manual recovery instead of publishing a partial note.
            // Published notes are never cleanup candidates. If quarantine is full, keep this one
            // bounded package in staging and block another import rather than discard user input.
            val retained = staging.exists() && !File(root, id).exists() &&
                retainImportFailure(staging, importRoot, id)
            val preserved = retained || staging.exists()
            val detail = error.message?.take(180) ?: error.javaClass.simpleName
            val recovery = if (preserved) {
                if (retained) "失败导入包已隔离保留，不会替换已有笔记"
                else "失败导入包仍在受限恢复区，未删除；请先处理恢复包再重试"
            } else {
                "失败导入包未能写入恢复区；既有隔离材料未删除，请检查本机空间"
            }
            if (error is CancellationException) throw error
            throw IllegalArgumentException("$detail；$recovery", error)
        }
    }

    fun recoverAbandonedImports(): NoteImportQuarantineSummary = synchronized(importLock) {
        val importRoot = File(root, ".import-failures")
        abandonedImportEntries().forEach { (directory, _) ->
            retainImportFailure(directory, importRoot, directory.name)
        }
        importQuarantineSummary()
    }

    fun importQuarantineSummary(): NoteImportQuarantineSummary = synchronized(importLock) {
        val entries = importFailureEntries() + abandonedImportEntries()
        NoteImportQuarantineSummary(
            retainedCount = entries.size,
            retainedBytes = entries.sumOf { it.second },
        )
    }

    fun markdown(note: NoteDocument): String = note.blocks.joinToString("\n\n") { block -> when (block.string("kind")) {
        "markdown" -> block.string("text")
        "photo" -> "![照片](${photoPath(block)})"
        "ink" -> "![手写卡片](${inkPath(block)})\n<!-- 可编辑笔迹、身份和尺寸保存在同包 note.json 中 -->"
        else -> "<!-- 未知扩展保留在 note.json 中，不可视为已完整导出 -->"
    } }

    private fun directory(id: String): File { require(validNoteId(id)); return File(root, id) }

    private fun atomicWrite(file: File, write: (OutputStream) -> Unit) {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try { write(stream); stream.fd.sync(); atomic.finishWrite(stream) }
        catch (error: Exception) { atomic.failWrite(stream); throw error }
    }

    private fun retainImportFailure(staging: File, importRoot: File, id: String): Boolean {
        if (!importRoot.isDirectory && !importRoot.mkdirs()) return false
        val incomingBytes = directoryBytes(staging)
        if (incomingBytes > MAX_QUARANTINE_BYTES) return false
        val target = File(importRoot, id)
        if (!staging.renameTo(target)) return false
        val retained = importFailureEntries().toMutableList()
        var retainedBytes = retained.sumOf { it.second }
        while (retained.size > MAX_QUARANTINE_ENTRIES || retainedBytes > MAX_QUARANTINE_BYTES) {
            // Never recycle the package that just arrived before it has a durable home.
            val oldest = retained.firstOrNull { it.first != target } ?: break
            if (!oldest.first.deleteRecursively()) {
                target.renameTo(staging)
                return false
            }
            retained.remove(oldest)
            retainedBytes -= oldest.second
        }
        return retained.size <= MAX_QUARANTINE_ENTRIES && retainedBytes <= MAX_QUARANTINE_BYTES
    }

    private fun importFailureEntries(): List<Pair<File, Long>> {
        val failureRoot = File(root, ".import-failures")
        if (!failureRoot.isDirectory) return emptyList()
        return failureRoot.listFiles().orEmpty()
            .filter { it.isDirectory && isImportFailureDirectory(it.name) }
            .map { it to directoryBytes(it) }
            .sortedBy { it.first.lastModified() }
    }

    private fun abandonedImportEntries(): List<Pair<File, Long>> {
        val stagingRoot = File(root, ".import-staging")
        if (!stagingRoot.isDirectory) return emptyList()
        return stagingRoot.listFiles().orEmpty()
            .filter { it.isDirectory && validNoteId(it.name) }
            .map { it to directoryBytes(it) }
            .sortedBy { it.first.lastModified() }
    }

    private fun isImportFailureDirectory(name: String): Boolean =
        validNoteId(name.removeSuffix("-failed"))

    private fun directoryBytes(directory: File): Long = directory.walkTopDown()
        .filter { it.isFile }
        .sumOf { it.length() }

    companion object {
        const val MAX_PHOTO_BYTES = 32 * 1024 * 1024L
        const val MAX_CLOUD_RESTORE_BYTES = 192L * 1024 * 1024
        const val MAX_QUARANTINE_ENTRIES = 2
        const val MAX_QUARANTINE_BYTES = 224L * 1024 * 1024
        internal const val CLOUD_COMMIT_FILE = ".cloud-commit.json"
        private const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
        private const val MAX_MARKDOWN_BYTES = 16 * 1024 * 1024
        private const val MAX_INK_PREVIEW_BYTES = 16 * 1024 * 1024
        private const val MAX_EXPANDED_BYTES = 192L * 1024 * 1024
        private const val MAX_ARCHIVE_ENTRIES = 2048
        private const val MIN_IMPORT_SPACE_BYTES = 64L * 1024 * 1024
        private val PHOTO_ENTRY = Regex("""assets/[0-9a-f-]{36}\.(?:jpg|png|webp)""")
        private val INK_ENTRY = Regex("""assets/[0-9a-f-]{36}-[0-9a-f]{64}\.png""")
        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        private fun photoExtension(mime: String?): String = when (mime) { "image/png" -> "png"; "image/webp" -> "webp"; else -> "jpg" }
        internal fun photoPath(block: JsonObject): String = "assets/${block.string("assetId")}.${photoExtension(block["mimeType"]?.jsonPrimitive?.content)}"
        internal fun inkPath(block: JsonObject): String = "assets/${block.string("id")}-${hash(block.getValue("ink").toString())}.png"
        private fun validArchivePath(path: String): Boolean =
            path == path.trim() && !path.startsWith('/') && !path.contains('\\') &&
                path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
        private fun readEntry(zip: ZipInputStream, limit: Int): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val count = zip.read(buffer)
                if (count < 0) break
                total += count
                require(total <= limit) { "Document package entry exceeds the local budget" }
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
        private fun InputStream.readNBytesCompat(count: Int): ByteArray {
            val output = ByteArrayOutputStream(count)
            val buffer = ByteArray(count)
            var total = 0
            while (total < count) {
                val read = read(buffer, 0, count - total)
                if (read < 0) break
                output.write(buffer, 0, read); total += read
            }
            return output.toByteArray()
        }
        private fun hash(text: String) = hash(text.toByteArray(Charsets.UTF_8))
        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        private fun hashStream(input: InputStream): String {
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(32 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; hash.update(buffer, 0, count) }
            return hash.digest().joinToString("") { "%02x".format(it) }
        }

        fun photoPreview(file: File, maxSize: Int = 1200): Bitmap? {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) return null
            options.inSampleSize = 1
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > maxSize) options.inSampleSize *= 2
            options.inJustDecodeBounds = false
            val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return null
            val matrix = Matrix()
            runCatching {
                val exif = ExifInterface(file)
                matrix.postRotate(exif.rotationDegrees.toFloat())
                if (exif.isFlipped) matrix.postScale(-1f, 1f)
            }
            if (matrix.isIdentity) return bitmap
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also { if (it !== bitmap) bitmap.recycle() }
        }
    }
}
