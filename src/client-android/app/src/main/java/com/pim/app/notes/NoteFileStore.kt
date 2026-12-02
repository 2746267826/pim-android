package com.pim.app.notes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.AtomicFile
import androidx.exifinterface.media.ExifInterface
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.concurrent.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

data class NoteEntry(
    val id: String,
    val title: String,
    val damaged: Boolean = false,
    /** Specific, user-facing reason when this row could not be decoded; null for readable rows. */
    val readProblem: String? = null,
    /** The note remains readable, but at least one ink card can only be preserved or repaired. */
    val degraded: Boolean = false,
)

data class NoteImportQuarantineSummary(
    val retainedCount: Int = 0,
    val retainedBytes: Long = 0,
)

class NoteFileStore(private val root: File) {
    private val importLock = Any()
    internal var noteManifestWriteHookForTest: (() -> Unit)? = null
    internal var noteManifestAfterFsyncHookForTest: (() -> Unit)? = null
    internal var noteManifestAfterFinishHookForTest: (() -> Unit)? = null

    fun saveInsertion(anchor: NoteInsertion): String {
        anchor.validate()
        val token = newNoteId()
        atomicWrite(insertionFile(token)) { it.write(NoteJson.encodeToString(anchor).toByteArray(Charsets.UTF_8)) }
        return token
    }

    fun readInsertion(token: String): NoteInsertion = NoteJson.decodeFromString<NoteInsertion>(
        committedBytes(insertionFile(token)).toString(Charsets.UTF_8)
    ).also { it.validate() }

    fun removeInsertion(token: String) {
        val file = insertionFile(token)
        locksFor(file).writer.withLock { AtomicFile(file).delete() }
    }

    private fun insertionFile(token: String): File {
        require(validNoteId(token))
        return File(root, ".insertions/$token.json")
    }

    fun entries(): List<NoteEntry> = dedupeNoteEntries(
        readableFolders().filter { it.isDirectory && validNoteId(it.name) }
            .sortedByDescending { it.lastModified() }.map { folder ->
                runCatching {
                    readRecoverable(folder.name).let { note ->
                        NoteEntry(
                            note.id,
                            note.title,
                            degraded = note.blocks.any { block ->
                                block.string("kind") == "ink" && runCatching { inkOf(block) }.isFailure
                            },
                        )
                    }
                }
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

    fun read(id: String) = NoteDocument.decode(committedBytes(File(directory(id), "note.json")).toString(Charsets.UTF_8))
        .also { require(it.id == id) }

    /** Reads every intact block even when one ink payload is damaged; that card degrades alone. */
    fun readRecoverable(id: String) = NoteDocument.decodeRecoverable(
        committedBytes(File(directory(id), "note.json")).toString(Charsets.UTF_8),
    ).also { require(it.id == id) }

    @Synchronized
    fun installCloudDocument(note: NoteDocument, files: Map<String, ByteArray>) {
        note.validate()
        val manifest = File(directory(note.id), "note.json")
        val locks = locksFor(manifest)
        locks.writer.withLock {
            locks.commit.writeLock().withLock {
                installCloudDocumentLocked(note, files)
            }
        }
    }

    private fun installCloudDocumentLocked(note: NoteDocument, files: Map<String, ByteArray>) {
        val folder = directory(note.id)
        require(!folder.exists()) { "Local note already exists; refusing to replace it" }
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
            check(folder.parentFile!!.isDirectory || folder.parentFile!!.mkdirs())
            check(staging.renameTo(folder)) { "Cannot atomically publish restored cloud note" }
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    /** Returns null only when the entire stable-ID directory is definitely absent. */
    fun readForCreate(id: String): NoteDocument? {
        val folder = directory(id)
        val manifest = File(folder, "note.json")
        val backup = File(folder, "note.json.bak")
        return locksFor(manifest).commit.readLock().withLock {
            val folderAttributes = try {
                Files.readAttributes(folder.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return@withLock null
            }
            require(folderAttributes.isDirectory) { "Stable note target exists but is not a readable note directory" }
            require(existsDefinitely(manifest) || existsDefinitely(backup)) {
                "Stable note target already contains local material without a readable note manifest; refusing overwrite"
            }
            read(id)
        }
    }

    private fun existsDefinitely(file: File): Boolean = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        true
    } catch (_: NoSuchFileException) {
        false
    }

    @Synchronized fun save(note: NoteDocument) {
        note.validateForSave()
        val folder = directory(note.id).apply { check(isDirectory || mkdirs()) }
        val manifestFile = File(folder, "note.json")
        locksFor(manifestFile).writer.withLock {
            if (manifestFile.exists() || File(folder, "note.json.bak").exists()) {
                val existing = readRecoverable(note.id)
                require(existing.revision < note.revision || existing.source == note.source) {
                    "Refusing stale document write"
                }
            }
            prepareInk(note)
            noteManifestWriteHookForTest?.let { hook ->
                noteManifestWriteHookForTest = null
                hook()
            }
            val afterFsync = noteManifestAfterFsyncHookForTest
            noteManifestAfterFsyncHookForTest = null
            val afterFinish = noteManifestAfterFinishHookForTest
            noteManifestAfterFinishHookForTest = null
            // The editable source is authoritative; previews are regenerable, version-specific projections.
            atomicWrite(manifestFile, afterFsync, afterFinish) {
                it.write(note.source.toString().toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun prepareInk(note: NoteDocument, regenerate: Boolean = false) {
        val folder = directory(note.id)
        note.blocks.filter { it.string("kind") == "ink" }.forEach { block ->
            // A damaged source card is preserved byte-for-byte. Its preview is a useful old
            // projection, not a reason to rewrite either the source or the preview.
            val ink = runCatching { inkOf(block) }.getOrNull() ?: return@forEach
            val target = File(folder, inkPath(block))
            if (regenerate || !target.exists() || !isPngPreview(target)) atomicWrite(target) { stream ->
                val bitmap = InkRendering.bitmap(ink)
                try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) } finally { bitmap.recycle() }
            }
        }
    }

    fun inspectInkMaterials(note: NoteDocument): Map<String, InkMaterialHealth> {
        val savedById = runCatching { readRecoverable(note.id) }.getOrNull()
            ?.blocks?.associateBy { it.string("id") }.orEmpty()
        return note.blocks.filter { it.string("kind") == "ink" }.associate { block ->
            block.string("id") to inspectInkMaterial(note.id, block, savedById[block.string("id")])
        }
    }

    /**
     * Classifies one card and repairs only the derived preview when the editable source is
     * trustworthy. A same-card preview with a different source digest is never treated as current.
     */
    fun inspectInkMaterial(noteId: String, block: JsonObject): InkMaterialHealth {
        val saved = runCatching { readRecoverable(noteId) }.getOrNull()
            ?.blocks?.firstOrNull { it.string("id") == block.string("id") }
        return inspectInkMaterial(noteId, block, saved)
    }

    private fun inspectInkMaterial(noteId: String, block: JsonObject, savedBlock: JsonObject?): InkMaterialHealth {
        require(block.string("kind") == "ink") { "Not an ink block" }
        val id = block.string("id")
        val folder = directory(noteId)
        val source = runCatching { inkOf(block) }.getOrNull()
        val geometry = inkCardGeometry(block)
        val expectedHash = runCatching { hash(block.getValue("ink").toString()) }.getOrNull()
        val expected = expectedHash?.let { File(folder, inkPreviewPath(id, it)) }
        val expectedUsable = expected != null && isUsablePreview(expected)
        val recovered = readableCardPreviews(folder, id)
            .filter { it.absolutePath != expected?.absolutePath }
            .maxByOrNull { it.lastModified() }
        val recoveredHash = recovered?.let(::previewHash)

        if (source != null) {
            if (expectedUsable) return InkMaterialHealth.healthy(id, expected, expectedHash, geometry)
            if (savedBlock != block) {
                // The card changed in memory but has not reached note.json yet. The older
                // preview belongs to the previous source revision, not to a corrupt pair.
                return InkMaterialHealth(
                    blockId = id,
                    problem = InkCardProblem.PreviewDamaged,
                    sourceAvailable = true,
                    canEdit = true,
                    previewFile = recovered,
                    expectedHash = expectedHash,
                    geometry = geometry,
                    message = "这张手写卡的新预览尚未生成，当前从有效原稿显示并继续编辑；保存或重试会重建预览。",
                )
            }
            if (recovered != null) {
                return InkMaterialHealth(
                    blockId = id,
                    problem = InkCardProblem.PairMismatch,
                    sourceAvailable = true,
                    canEdit = false,
                    previewFile = recovered,
                    expectedHash = expectedHash,
                    recoveredHash = recoveredHash,
                    geometry = geometry,
                    message = "这张手写卡的原稿与现有旧图摘要不一致；当前只读显示同卡已核验旧图。" +
                        "请核对卡片身份、来源和摘要后重建预览。",
                )
            }
            val rebuilt = runCatching { rebuildInkPreview(noteId, block) }.getOrNull()
            if (rebuilt != null && isUsablePreview(rebuilt)) {
                return InkMaterialHealth.healthy(id, rebuilt, expectedHash, geometry)
            }
            return InkMaterialHealth(
                blockId = id,
                problem = InkCardProblem.PreviewDamaged,
                sourceAvailable = true,
                canEdit = true,
                expectedHash = expectedHash,
                geometry = geometry,
                message = "这张手写卡的预览缺失或损坏，当前从有效原稿显示并继续编辑；预览重建失败时可重试。",
            )
        }

        val oldImage = if (expectedUsable) expected else recovered
        val oldHash = if (expectedUsable) expectedHash else recoveredHash
        val oldGeometry = geometry ?: previewGeometry(oldImage)
        if (oldImage != null) {
            return InkMaterialHealth(
                blockId = id,
                problem = InkCardProblem.SourceDamaged,
                sourceAvailable = false,
                canEdit = false,
                previewFile = oldImage,
                expectedHash = expectedHash,
                recoveredHash = oldHash,
                geometry = oldGeometry,
                message = "这张手写卡的原稿无法读取；已原位只读显示同卡可靠旧图。" +
                    "仅暂停这张卡写入，其他正文和正常卡片仍可编辑。",
            )
        }
        return InkMaterialHealth(
            blockId = id,
            problem = InkCardProblem.Unavailable,
            sourceAvailable = false,
            canEdit = false,
            expectedHash = expectedHash,
            geometry = geometry,
            message = "这张手写卡的原稿和旧图都不可用；原位占位并暂停这张卡写入，其他正文仍可编辑。修复原稿后可重试。",
        )
    }

    /** Rebuilds only the derived preview for the same card id and keeps older previews intact. */
    @Synchronized
    fun rebuildInkPreview(noteId: String, block: JsonObject): File {
        require(block.string("kind") == "ink") { "Not an ink block" }
        val ink = inkOf(block)
        val target = File(directory(noteId), inkPath(block))
        atomicWrite(target) { stream ->
            val bitmap = InkRendering.bitmap(ink)
            try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) } finally { bitmap.recycle() }
        }
        return target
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

    fun inkPreviewFile(noteId: String, blockId: String, hash: String?): File? {
        require(validNoteId(noteId) && validNoteId(blockId))
        if (hash == null || !hash.matches(Regex("[0-9a-f]{64}"))) return null
        return File(directory(noteId), inkPreviewPath(blockId, hash))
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
                zip.write(JsonObject(note.source - NOTE_MATERIAL_SAVED_RECORDINGS).toString().toByteArray(Charsets.UTF_8))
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

    /**
     * Android 14 AtomicFile.finishWrite() only logs a failed final rename, while API 26-29
     * writes the base file directly and only logs a failed .bak deletion. This writer uses a
     * private .new staging file on every API level, verifies the exact committed bytes, and
     * refuses to report success while a legacy .bak could roll the next read back.
     * Readers bypass AtomicFile.openRead(), which promotes .bak over a confirmed base file.
     */
    private fun atomicWrite(
        file: File,
        afterFsync: (() -> Unit)? = null,
        afterFinish: (() -> Unit)? = null,
        write: (OutputStream) -> Unit,
    ) {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val locks = locksFor(file)
        locks.writer.withLock {
            val legacy = File(file.path + ".bak")
            retireLegacyBackup(file, legacy, locks)
            val staged = File(file.path + ".new")
            if (staged.isFile && !staged.delete()) {
                throw IOException("Cannot remove stale atomic staging file: ${staged.name}")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var stream: FileOutputStream? = null
            try {
                val opened = FileOutputStream(staged)
                stream = opened
                val output = DigestOutputStream(opened, digest)
                write(output)
                output.flush()
                opened.fd.sync()
                opened.close()
                stream = null
                afterFsync?.invoke()
                locks.commit.writeLock().withLock {
                    if (!staged.renameTo(file)) {
                        throw IOException("Atomic write was not confirmed on disk: ${file.name}")
                    }
                }
            } catch (error: Exception) {
                stream?.let { runCatching { it.close() } }
                if (staged.isFile) runCatching { staged.delete() }
                throw error
            }
            afterFinish?.invoke()
            val actual = runCatching {
                locks.commit.readLock().withLock {
                    file.inputStream().use { input ->
                        val actualDigest = MessageDigest.getInstance("SHA-256")
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            actualDigest.update(buffer, 0, count)
                        }
                        actualDigest.digest()
                    }
                }
            }.getOrNull()
            if (actual == null || !MessageDigest.isEqual(digest.digest(), actual)) {
                throw IOException("Atomic write was not confirmed on disk: ${file.name}")
            }
            // A backup that survives the final replacement is a recoverable older revision to
            // AtomicFile.openRead(). Never report this state as a durable save; the retry path
            // retires it first and verifies the deletion.
            if (legacy.exists()) {
                throw IOException("Atomic write left a stale backup: ${legacy.name}")
            }
        }
    }

    /**
     * Runs with the writer lock held, so an in-flight .new file is never touched. A legacy
     * .bak is recovered only when the base file is absent; otherwise it is retired only after
     * a verified delete. This prevents API 26-29's surviving .bak from rolling back a base
     * file that was already confirmed as the new revision.
     */
    private fun retireLegacyBackup(file: File, legacy: File, locks: AtomicFileLocks) {
        if (!legacy.exists()) return
        locks.commit.writeLock().withLock {
            if (!legacy.exists()) return@withLock
            if (!file.exists()) {
                check(legacy.renameTo(file)) { "Cannot recover legacy atomic file ${file.name}" }
            } else {
                check(legacy.delete() && !legacy.exists()) {
                    "Cannot retire stale atomic backup ${legacy.name}"
                }
            }
        }
    }

    private fun committedBytes(file: File): ByteArray =
        locksFor(file).commit.readLock().withLock {
            if (!file.isFile) {
                val legacy = File(file.path + ".bak")
                if (legacy.isFile) return@withLock legacy.readBytes()
            }
            file.readBytes()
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
        private val atomicFileLocks = ConcurrentHashMap<String, AtomicFileLocks>()

        private class AtomicFileLocks {
            val writer = ReentrantLock()
            val commit = ReentrantReadWriteLock()
        }

        private fun locksFor(file: File): AtomicFileLocks {
            val key = runCatching { file.canonicalPath }.getOrElse { file.absoluteFile.normalize().path }
            return atomicFileLocks.computeIfAbsent(key) { AtomicFileLocks() }
        }

        const val MAX_PHOTO_BYTES = 32 * 1024 * 1024L
        const val MAX_CLOUD_RESTORE_BYTES = 192L * 1024 * 1024
        const val MAX_QUARANTINE_ENTRIES = 2
        const val MAX_QUARANTINE_BYTES = 224L * 1024 * 1024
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
        internal fun inkPath(block: JsonObject): String =
            inkPreviewPath(block.string("id"), hash(block.getValue("ink").toString()))
        internal fun inkPreviewPath(blockId: String, hash: String): String = "assets/$blockId-$hash.png"
        private fun isPngPreview(file: File): Boolean {
            if (!file.isFile || file.length() < PNG_SIGNATURE.size) return false
            val header = ByteArray(PNG_SIGNATURE.size)
            val count = file.inputStream().use { input ->
                var total = 0
                while (total < header.size) {
                    val read = input.read(header, total, header.size - total)
                    if (read < 0) break
                    total += read
                }
                total
            }
            return count == header.size && header.contentEquals(PNG_SIGNATURE)
        }
        private fun isUsablePreview(file: File): Boolean {
            if (!isPngPreview(file)) return false
            return runCatching {
                val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return@runCatching false
                bitmap.recycle()
                true
            }.getOrDefault(false)
        }
        private fun previewGeometry(file: File?): InkCardGeometry? {
            if (file == null) return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, options)
            val width = options.outWidth
            val height = options.outHeight
            if (width <= 0 || height <= 0) return null
            return InkCardGeometry(width.toFloat(), height.toFloat())
        }
        private fun readableCardPreviews(folder: File, blockId: String): List<File> {
            val assets = File(folder, "assets")
            if (!assets.isDirectory) return emptyList()
            val pattern = Regex("^${Regex.escape(blockId)}-[0-9a-f]{64}\\.png$")
            return assets.listFiles().orEmpty()
                .filter { it.isFile && pattern.matches(it.name) && isUsablePreview(it) }
                .sortedBy { it.lastModified() }
        }
        private fun previewHash(file: File): String =
            file.name.removeSuffix(".png").substringAfterLast('-')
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
        private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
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
