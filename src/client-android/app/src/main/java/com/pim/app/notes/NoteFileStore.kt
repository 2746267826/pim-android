package com.pim.app.notes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.AtomicFile
import androidx.exifinterface.media.ExifInterface
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.concurrent.withLock

data class NoteEntry(
    val id: String,
    val title: String,
    val damaged: Boolean = false,
    /** The body and assets were safely evicted after a complete server receipt. */
    val cloudOnly: Boolean = false,
    /** Specific, user-facing reason when this row could not be decoded; null for readable rows. */
    val readProblem: String? = null,
)

@Serializable
private data class NoteLocalIndex(
    val schemaVersion: Int = 1,
    val noteId: String,
    val title: String,
    val revision: Long,
    val sourceSha256: String,
    val serverVersionId: String? = null,
)

data class NoteImportQuarantineSummary(
    val retainedCount: Int = 0,
    val retainedBytes: Long = 0,
)

class NoteFileStore(private val root: File) {
    private val importLock = Any()
    private val fileLock = fileLockFor(root)

    /**
     * Test-only hook invoked after the manifest bytes have been synced and before AtomicFile's
     * final rename. Production leaves it null; the API 34 regression uses it to hold the exact
     * replacement window reviewed by QA.
     */
    @Volatile
    internal var afterFsyncBeforeFinishWriteForTest: ((File) -> Unit)? = null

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

    fun entries(): List<NoteEntry> = withFileLock {
        recoverInterruptedCloudInstalls()
        dedupeNoteEntries(
            readableFolders().filter { it.isDirectory && validNoteId(it.name) }
                .sortedByDescending { it.lastModified() }.map { folder ->
                    runCatching {
                        if (File(folder, "note.json").isFile || File(folder, "note.json.bak").isFile) {
                            read(folder.name).let { note -> NoteEntry(note.id, note.title) }
                        } else {
                            readLocalIndex(folder.name).let { index ->
                                NoteEntry(index.noteId, index.title, cloudOnly = true)
                            }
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
    }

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

    fun read(id: String) = withFileLock {
        recoverInterruptedCloudInstall(id)
        NoteDocument.decode(AtomicFile(File(directory(id), "note.json")).readFully().toString(Charsets.UTF_8))
            .also { require(it.id == id) }
    }

    internal fun filesForMaterialCleanup(noteId: String, path: String): List<File> = withFileLock {
        require(validNoteId(noteId))
        require(safeMaterialPath(path)) { "Invalid local note material path" }
        val folder = directory(noteId)
        when {
            path == "note.json" -> {
                val manifest = File(folder, path)
                listOf(manifest, File(manifest.path + ".bak"))
            }
            path == "document.md" -> emptyList()
            path.startsWith("assets/") && path.split('/').size == 2 -> listOf(File(folder, path))
            else -> throw IllegalArgumentException("Unsupported local note material path: $path")
        }
    }

    /**
     * Removes the note body or one referenced asset while retaining a small local index. The
     * index is enough to keep the library row and stable identity visible until the cloud copy is
     * opened and restored.
     */
    @Synchronized
    fun deletePersistedMaterial(
        note: NoteDocument,
        path: String,
        serverVersionId: String?,
        expectedSha256: String? = null,
        expectedSizeBytes: Long? = null,
    ): Long =
        withFileLock {
            note.validate()
            val materialFiles = filesForMaterialCleanup(note.id, path)
            val target = when {
                path == "note.json" -> File(directory(note.id), "note.json")
                path.startsWith("assets/") -> materialFiles.single()
                path == "document.md" -> null
                else -> throw IllegalArgumentException("Unsupported local note material path: $path")
            }
            val primaryManifest = target?.takeIf { path == "note.json" }
            val backupManifest = primaryManifest?.let { materialFiles[1] }
            val primaryManifestExists = primaryManifest?.let(::existsDefinitely) ?: false
            val backupManifestExists = backupManifest?.let(::existsDefinitely) ?: false
            if (primaryManifest != null) {
                val primary = primaryManifest
                val backup = requireNotNull(backupManifest)
                val primaryExists = primaryManifestExists
                val backupExists = backupManifestExists
                if ((primaryExists && !isRegularFileDefinitely(primary)) ||
                    (backupExists && !isRegularFileDefinitely(backup))
                ) {
                    throw NoteMaterialIdentityMismatchException()
                }
                if (primaryExists) {
                    verifyPinnedMaterial(primary, expectedSha256, expectedSizeBytes)
                }
                if (backupExists) {
                    verifyPinnedMaterial(backup, expectedSha256, expectedSizeBytes)
                }
            }
            val committedManifestMatchesNote = primaryManifest != null &&
                (primaryManifestExists || backupManifestExists) && expectedSha256 != null && expectedSizeBytes != null &&
                note.source.toString().toByteArray(Charsets.UTF_8).let { bytes ->
                    bytes.size.toLong() == expectedSizeBytes &&
                        bytes.inputStream().use { materialDigest(it) } == expectedSha256
                }
            if (!committedManifestMatchesNote) {
                require(localMaterialBelongsTo(note)) { "本机笔记已产生新版本，已保存材料的原件会保留" }
            }
            if (path == "note.json") {
                writeLocalIndex(note, serverVersionId)
                val primary = requireNotNull(primaryManifest)
                val backup = requireNotNull(backupManifest)
                val size = listOf(primary, backup).filter(::existsDefinitely).sumOf { it.length() }
                AtomicFile(primary).delete()
                check(!existsDefinitely(primary) && !existsDefinitely(backup)) {
                    "Cannot confirm local note manifest and backup deletion"
                }
                return@withFileLock size
            }
            target?.let {
                if (!existsDefinitely(it)) {
                    removeEmptyAssetsDirectory(it, path)
                    return@withFileLock 0L
                }
                if (!isRegularFileDefinitely(it)) throw NoteMaterialIdentityMismatchException()
                verifyPinnedMaterial(it, expectedSha256, expectedSizeBytes)
                val size = it.length()
                check(it.delete()) { "Cannot delete local note material: $path" }
                check(!existsDefinitely(it)) { "Cannot confirm local note material deletion: $path" }
                removeEmptyAssetsDirectory(it, path)
                size
            } ?: 0L
        }

    private fun verifyPinnedMaterial(file: File, expectedSha256: String?, expectedSizeBytes: Long?) {
        if (expectedSha256 == null && expectedSizeBytes == null) return
        if (expectedSha256 == null || expectedSizeBytes == null || !isRegularFileDefinitely(file) ||
            file.length() != expectedSizeBytes ||
            file.inputStream().use { materialDigest(it) } != expectedSha256) {
            throw NoteMaterialIdentityMismatchException()
        }
    }

    private fun safeMaterialPath(path: String): Boolean =
        path.isNotBlank() && !path.startsWith('/') && !path.contains('\\') &&
            path.split('/').all { it.isNotBlank() && it != "." && it != ".." }

    fun isCloudOnly(id: String): Boolean = withFileLock {
        isCloudOnlyDirectory(directory(id), id)
    }

    private fun isCloudOnlyDirectory(folder: File, id: String): Boolean {
        val folderAttributes = try {
            Files.readAttributes(folder.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return false
        }
        if (!folderAttributes.isDirectory) return false
        val manifest = File(folder, "note.json")
        val manifestBackup = File(folder, "note.json.bak")
        if (existsDefinitely(manifest) || existsDefinitely(manifestBackup)) return false
        if (!runCatching { readLocalIndex(folder, id) }.isSuccess) return false

        val cloudOnlyFiles = setOf(
            "local-index.json",
            "local-index.json.bak",
            "cloud-material-index.json",
            "cloud-material-index.json.bak",
        )
        val children = folder.listFiles() ?: return false
        return children.all { child -> child.name in cloudOnlyFiles && isRegularFileDefinitely(child) }
    }

    internal fun readCloudMaterialIndex(id: String): String? = withFileLock {
        val file = File(directory(id), "cloud-material-index.json")
        readAtomicFileCopies(file, MAX_MANIFEST_BYTES)?.toString(Charsets.UTF_8)
    }

    /** Stores only the cloud lookup index, leaving the downloaded note body in memory. */
    internal fun writeCloudOnlyIndex(
        note: NoteDocument,
        serverVersionId: String,
        cloudMaterialIndex: ByteArray,
    ) = withFileLock {
        note.validate()
        require(validNoteId(serverVersionId)) { "Invalid server note version identity" }
        require(cloudMaterialIndex.size <= MAX_MANIFEST_BYTES) {
            "Cloud material index exceeds the local restore budget"
        }
        recoverInterruptedCloudInstall(note.id)
        ensureCloudDocumentCanBeInstalled(note.id)
        val folder = directory(note.id)
        check(folder.isDirectory || folder.mkdirs()) { "Cannot create cloud note index directory" }
        writeLocalIndex(note, serverVersionId)
        atomicWrite(File(folder, "cloud-material-index.json")) { it.write(cloudMaterialIndex) }
    }

    internal fun ensureCloudDocumentCanBeInstalled(noteId: String) = withFileLock {
        recoverInterruptedCloudInstall(noteId)
        val folder = directory(noteId)
        val folderExists = existsDefinitely(folder)
        if (!folderExists) return@withFileLock
        val attributes = Files.readAttributes(
            folder.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        require(attributes.isDirectory &&
            (isCloudOnly(noteId) || isPendingCloudRestore(folder, noteId))
        ) {
            "本机笔记已存在，拒绝覆盖本机原件"
        }
    }

    @Synchronized
    fun installCloudDocument(
        note: NoteDocument,
        files: Map<String, ByteArray>,
        allowDeferredAssets: Boolean = false,
        cloudMaterialIndex: ByteArray? = null,
        onCloudDocumentInstalled: () -> Unit = {},
    ) = withFileLock {
        note.validate()
        require(cloudMaterialIndex == null || cloudMaterialIndex.size <= MAX_MANIFEST_BYTES) {
            "Cloud material index exceeds the local restore budget"
        }
        recoverInterruptedCloudInstall(note.id)
        ensureCloudDocumentCanBeInstalled(note.id)
        val folder = directory(note.id)
        val expected = note.blocks.mapNotNull { block -> when (block.string("kind")) {
            "photo" -> photoPath(block)
            "ink" -> inkPath(block)
            else -> null
        } }.toSet()
        require((if (allowDeferredAssets) files.keys.all { it in expected } else files.keys == expected) &&
            files.keys.all { it.startsWith("assets/") }) {
            "Cloud material set is incomplete or contains unknown files"
        }
        require(files.values.sumOf { it.size.toLong() } <= MAX_CLOUD_RESTORE_BYTES &&
            files.values.all { it.size <= MAX_PHOTO_BYTES }) { "Cloud material exceeds the local restore budget" }
        val stagingRoot = File(root, ".cloud-staging")
        check(stagingRoot.isDirectory || stagingRoot.mkdirs()) { "Cannot create cloud restore staging directory" }
        val staging = File(stagingRoot, "${note.id}-${newNoteId()}")
        val backup = File(stagingRoot, "${note.id}.previous")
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
                if (photo.isFile) {
                    require(photo.length() <= MAX_PHOTO_BYTES)
                    require(validMaterialDigest(block.string("sha256")))
                    require(photo.inputStream().use(::hashStream) == block.string("sha256")) { "Cloud photo integrity check failed" }
                    require(block.string("mimeType") in setOf("image/jpeg", "image/png", "image/webp"))
                    val preview = photoPreview(photo)
                    require(preview != null) { "Cloud photo cannot be decoded" }
                    preview.recycle()
                } else {
                    require(allowDeferredAssets) { "Cloud photo is missing" }
                }
            }
            note.blocks.filter { it.string("kind") == "ink" }.forEach { block ->
                val preview = File(staging, inkPath(block))
                if (preview.isFile) {
                    require(preview.length() <= MAX_INK_PREVIEW_BYTES)
                    require(preview.inputStream().use { it.readNBytesCompat(8) }.contentEquals(PNG_SIGNATURE)) {
                        "Cloud ink preview is invalid"
                    }
                } else {
                    require(allowDeferredAssets) { "Cloud ink preview is missing" }
                }
            }
            atomicWrite(File(staging, "note.json")) { it.write(note.source.toString().toByteArray(Charsets.UTF_8)) }
            cloudMaterialIndex?.let { bytes ->
                atomicWrite(File(staging, "cloud-material-index.json")) { it.write(bytes) }
            }
            atomicWrite(File(staging, PENDING_CLOUD_RESTORE_MARKER)) {
                it.write(cloudRestoreMarker(note).toByteArray(Charsets.UTF_8))
            }
            val previousExists = existsDefinitely(folder)
            if (previousExists) {
                check(!existsDefinitely(backup)) { "A previous cloud restore still needs recovery" }
                check(folder.renameTo(backup)) { "Cannot preserve the previous cloud note index" }
            }
            try {
                check(staging.renameTo(folder)) { "Cannot atomically publish restored cloud note" }
                onCloudDocumentInstalled()
            } catch (error: Exception) {
                try {
                    if (existsDefinitely(folder)) {
                        check(folder.deleteRecursively()) { "Cannot roll back the failed cloud note install" }
                    }
                    if (previousExists) {
                        check(backup.renameTo(folder)) { "Cannot restore the previous cloud note index" }
                    }
                } catch (rollbackError: Exception) {
                    rollbackError.addSuppressed(error)
                    throw IOException("云端笔记安装失败，旧副本仍保留在恢复目录，可重试", rollbackError)
                }
                throw error
            }
            if (!previousExists || backup.deleteRecursively()) {
                File(folder, PENDING_CLOUD_RESTORE_MARKER).delete()
            }
            Unit
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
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

    private fun isRegularFileDefinitely(file: File): Boolean = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isRegularFile
    } catch (_: NoSuchFileException) {
        false
    }

    private fun recoverInterruptedCloudInstalls() = withFileLock {
        val stagingRoot = File(root, ".cloud-staging")
        if (!existsDefinitely(stagingRoot)) return@withFileLock
        val backups = stagingRoot.listFiles() ?: throw IOException("Cloud restore recovery directory cannot be listed")
        backups.filter { it.name.endsWith(CLOUD_RESTORE_BACKUP_SUFFIX) }.forEach { backup ->
            val noteId = backup.name.removeSuffix(CLOUD_RESTORE_BACKUP_SUFFIX)
            if (validNoteId(noteId)) recoverInterruptedCloudInstall(noteId)
        }
    }

    private fun recoverInterruptedCloudInstall(noteId: String) = withFileLock {
        val folder = directory(noteId)
        val backup = cloudRestoreBackup(noteId)
        val folderExists = existsDefinitely(folder)
        val backupExists = existsDefinitely(backup)
        if (backupExists && !folderExists) {
            check((isCloudOnlyDirectory(backup, noteId) || isPendingCloudRestore(backup, noteId)) &&
                backup.renameTo(folder)) {
                "Cannot recover the previous cloud note copy; its files remain preserved"
            }
            return@withFileLock
        }
        if (backupExists && folderExists) {
            val backupIsRecoverable = isCloudOnlyDirectory(backup, noteId) ||
                isPendingCloudRestore(backup, noteId)
            if (!backupIsRecoverable || !isPendingCloudRestore(folder, noteId)) {
                throw IOException("云端笔记恢复状态无法确认，旧副本与当前材料都已保留")
            }
            backup.deleteRecursively()
        }
        Unit
    }

    private fun isPendingCloudRestore(folder: File, expectedNoteId: String): Boolean {
        val marker = File(folder, PENDING_CLOUD_RESTORE_MARKER)
        if (!existsDefinitely(marker)) return false
        val manifest = File(folder, "note.json")
        if (!isRegularFileDefinitely(marker) || !isRegularFileDefinitely(manifest)) return false
        val note = NoteDocument.decode(AtomicFile(manifest).readFully().toString(Charsets.UTF_8))
        return note.id == expectedNoteId && folder.name == expectedNoteId &&
            marker.readText(Charsets.UTF_8) == cloudRestoreMarker(note)
    }

    private fun cloudRestoreBackup(noteId: String): File =
        File(File(root, ".cloud-staging"), "$noteId$CLOUD_RESTORE_BACKUP_SUFFIX")

    private fun cloudRestoreMarker(note: NoteDocument): String =
        "${note.id}:${materialDigest(note.source.toString())}"

    @Synchronized fun save(note: NoteDocument) = withFileLock {
        note.validate()
        val folder = directory(note.id).apply { check(isDirectory || mkdirs()) }
        val manifest = AtomicFile(File(folder, "note.json"))
        if (manifest.baseFile.exists() || File(folder, "note.json.bak").exists()) {
            val previous = read(note.id)
            require(previous.revision < note.revision || previous.source == note.source) { "Refusing stale document write" }
        }
        prepareInk(note)
        // The editable source is authoritative; previews are regenerable, version-specific projections.
        atomicWrite(File(folder, "note.json")) { it.write(note.source.toString().toByteArray(Charsets.UTF_8)) }
        // AtomicFile.finishWrite() logs a failed final rename instead of throwing. A reader that
        // raced this write could therefore make the checkpoint publish a revision that never
        // replaced note.json. Only a read-back of the exact source may count as committed.
        val committed = read(note.id)
        if (committed.revision != note.revision || committed.source != note.source) {
            throw IOException(
                "Note manifest replacement was not committed " +
                    "(disk revision ${committed.revision}, expected ${note.revision})",
            )
        }
    }

    /** Confirms an already acknowledged note revision is still the exact manifest on disk. */
    @Synchronized fun verify(note: NoteDocument) = withFileLock {
        note.validate()
        val committed = read(note.id)
        if (committed.revision != note.revision || committed.source != note.source) {
            throw IOException(
                "Note manifest on disk does not match the acknowledged revision " +
                    "(disk revision ${committed.revision}, expected ${note.revision})",
            )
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
                zip.write(JsonObject(note.source - NOTE_MATERIAL_SAVED_RECORDINGS).toString().toByteArray(Charsets.UTF_8))
            }
            entry("document.md") { zip.write(markdown(note).toByteArray(Charsets.UTF_8)) }
            materials.forEach { path -> entry(path) { File(folder, path).inputStream().use { it.copyTo(zip) } } }
        }
    }

    /**
     * Writes exactly one regenerated hand-written PNG to the caller-selected stream. The stable
     * note snapshot is the source, so a later edit cannot change the file selected for export.
     */
    @Synchronized fun exportInkPng(note: NoteDocument, blockId: String, output: OutputStream) {
        note.validate()
        val block = note.blocks.firstOrNull {
            it.string("id") == blockId && it.string("kind") == "ink"
        } ?: throw IllegalArgumentException("The selected hand-written block no longer exists")
        val bitmap = InkRendering.bitmap(inkOf(block))
        try {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                "Hand-written PNG could not be encoded"
            }
        } finally {
            bitmap.recycle()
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

    private fun readLocalIndex(id: String): NoteLocalIndex = readLocalIndex(directory(id), id)

    private fun readLocalIndex(folder: File, id: String): NoteLocalIndex = withFileLock {
        val indexFile = File(folder, "local-index.json")
        val bytes = readAtomicFileCopies(indexFile, MAX_MANIFEST_BYTES)
            ?: throw FileNotFoundException(indexFile.path)
        NoteJson.decodeFromString<NoteLocalIndex>(bytes.toString(Charsets.UTF_8)).also {
            require(it.schemaVersion == 1 && it.noteId == id && it.revision >= 0)
        }
    }

    /** Reads every AtomicFile generation independently before trusting either copy. */
    private fun readAtomicFileCopies(file: File, maximumBytes: Int): ByteArray? {
        val copies = listOf(file, File(file.path + ".bak")).filter(::existsDefinitely)
        if (copies.isEmpty()) return null
        val contents = copies.map { copy ->
            val attributes = Files.readAttributes(
                copy.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            if (!attributes.isRegularFile || attributes.size() > maximumBytes.toLong()) {
                throw IOException("AtomicFile copy is not a bounded regular file: ${copy.name}")
            }
            copy.inputStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > maximumBytes.toLong()) {
                        throw IOException("AtomicFile copy grew beyond its bound: ${copy.name}")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }
        if (contents.drop(1).any { !it.contentEquals(contents.first()) }) {
            throw IOException("AtomicFile primary and backup copies have different identities: ${file.name}")
        }
        return contents.first()
    }

    private fun writeLocalIndex(note: NoteDocument, serverVersionId: String?) {
        val index = NoteLocalIndex(
            noteId = note.id,
            title = note.title,
            revision = note.revision,
            sourceSha256 = materialDigest(note.source.toString()),
            serverVersionId = serverVersionId,
        )
        writeMaterialFile(File(directory(note.id), "local-index.json")) {
            it.write(NoteJson.encodeToString(index).toByteArray(Charsets.UTF_8))
        }
    }

    internal fun localMaterialBelongsTo(note: NoteDocument): Boolean {
        val manifest = File(directory(note.id), "note.json")
        val backup = File(manifest.path + ".bak")
        if (existsDefinitely(manifest) || existsDefinitely(backup)) {
            val bytes = try {
                readAtomicFileCopies(manifest, MAX_MANIFEST_BYTES)
            } catch (error: IOException) {
                if (error.message.orEmpty().contains("different identities")) {
                    throw NoteMaterialIdentityMismatchException()
                }
                throw error
            } ?: return false
            return NoteDocument.decode(bytes.toString(Charsets.UTF_8)) == note
        }
        return runCatching {
            val index = readLocalIndex(note.id)
            index.revision == note.revision && index.sourceSha256 == materialDigest(note.source.toString())
        }.getOrDefault(false)
    }

    internal fun deleteEditHistoryAfterCompletedUpload(
        uploadedNote: NoteDocument,
        serverVersionId: String,
    ): Long = withFileLock {
        uploadedNote.validate()
        require(validNoteId(serverVersionId)) { "Invalid uploaded server version identity" }
        val index = readLocalIndex(uploadedNote.id)
        val uploadedSourceHash = materialDigest(uploadedNote.source.toString())
        if (index.serverVersionId != serverVersionId || index.revision != uploadedNote.revision ||
            index.sourceSha256 != uploadedSourceHash
        ) {
            return@withFileLock 0L
        }

        val folder = directory(uploadedNote.id)
        val manifest = File(folder, "note.json")
        val backup = File(folder, "note.json.bak")
        if (existsDefinitely(manifest) || existsDefinitely(backup)) {
            val current = read(uploadedNote.id)
            if (current.revision != uploadedNote.revision || current.source != uploadedNote.source) {
                return@withFileLock 0L
            }
        }

        val historyStore = NoteEditHistoryStore(File(root, ".edit-history"))
        val history = historyStore.read(uploadedNote.id) ?: return@withFileLock 0L
        if (history.revision > uploadedNote.revision ||
            (history.revision == uploadedNote.revision && !history.matches(uploadedNote))
        ) {
            return@withFileLock 0L
        }
        historyStore.deleteAfterCompletedUpload(uploadedNote.id)
    }

    private fun removeEmptyAssetsDirectory(file: File, path: String) {
        if (!path.startsWith("assets/")) return
        val assets = file.parentFile ?: return
        if (!assets.exists()) return
        if (!assets.isDirectory) throw IOException("Local note assets path is not a directory")
        val remaining = assets.listFiles() ?: throw IOException("Local note assets directory cannot be listed")
        if (remaining.isEmpty()) {
            check(assets.delete()) { "Cannot remove empty local note assets directory" }
        }
    }

    private fun atomicWrite(file: File, write: (OutputStream) -> Unit) {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            write(stream)
            stream.fd.sync()
            afterFsyncBeforeFinishWriteForTest?.invoke(file)
            atomic.finishWrite(stream)
        }
        catch (error: Exception) { atomic.failWrite(stream); throw error }
    }

    private inline fun <T> withFileLock(block: () -> T): T = fileLock.withLock(block)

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
        private const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
        private const val MAX_MARKDOWN_BYTES = 16 * 1024 * 1024
        private const val MAX_INK_PREVIEW_BYTES = 16 * 1024 * 1024
        private const val MAX_EXPANDED_BYTES = 192L * 1024 * 1024
        private const val MAX_ARCHIVE_ENTRIES = 2048
        private const val MIN_IMPORT_SPACE_BYTES = 64L * 1024 * 1024
        private const val PENDING_CLOUD_RESTORE_MARKER = ".cloud-restore-pending"
        private const val CLOUD_RESTORE_BACKUP_SUFFIX = ".previous"
        private val FILE_LOCKS = ConcurrentHashMap<String, ReentrantLock>()
        private fun fileLockFor(root: File): ReentrantLock =
            FILE_LOCKS.computeIfAbsent(root.absoluteFile.normalize().path) { ReentrantLock() }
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
