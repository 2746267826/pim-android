package com.pim.app.recording

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class RecordingMaterialIdentityMismatchException : IOException(
    "材料身份与已固定版本不一致，原件保留",
)

class RecordingFileStore(
    private val root: File,
    private val endSignals: RecordingEndSignalStore = RecordingEndSignalStore.None,
) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val ownerFailureRoot = File(root.parentFile ?: root, FINAL_SAVE_FAILURE_OWNER_DIR)
    private val manifestSequences = ConcurrentHashMap<String, Long>()

    /**
     * Test-only seam replacing AtomicFile's final replacement step. Production leaves it null;
     * regression tests use it to reproduce a final manifest save that does not become durable.
     */
    @Volatile
    internal var commitManifestForTest: ((AtomicFile, FileOutputStream) -> Unit)? = null

    /**
     * Test-only seam blocking a marker path while leaving an older marker readable. Production
     * leaves it null; regressions use it to prove that a newer fallback marker wins.
     */
    @Volatile
    internal var markerWriteBlockedForTest: ((File) -> Boolean)? = null

    @Volatile
    internal var manifestReadBlockedForTest: ((File) -> Boolean)? = null

    @Volatile
    internal var wavAttributeResultForTest: ((File) -> PcmWavAttributeResult?)? = null

    fun create(now: Long, noteId: String? = null): RecordingSession {
        val session = RecordingSession(UUID.randomUUID().toString(), now, noteId = noteId)
        check(directory(session.id).mkdirs()) { "Cannot create recording directory" }
        save(session)
        return session
    }

    internal fun markEndRequested(id: String) {
        require(validId(id)) { "Invalid recording identity" }
        endSignals.mark(id)
    }

    fun save(session: RecordingSession) {
        validate(session)
        val sequence = nextManifestSequence(session)
        val durable = when {
            session.phase == RecordingPhase.Completed ->
                session.copy(finalSavePending = false, manifestSequence = sequence)
            session.phase == RecordingPhase.Interrupted && session.problem == RecordingProblem.Storage ->
                session.copy(finalSavePending = true, manifestSequence = sequence)
            else -> session.copy(manifestSequence = sequence)
        }
        val bytes = json.encodeToString(durable).toByteArray(Charsets.UTF_8)
        val atomic = AtomicFile(File(directory(session.id), "manifest.json"))
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
        // AtomicFile.finishWrite() logs and deletes the replacement when its final rename fails;
        // it does not throw. Read the durable manifest back so a lost commit is a storage failure
        // rather than a saved recording that only exists in memory.
        commitManifestForTest?.invoke(atomic, stream) ?: atomic.finishWrite(stream)
        val committed = try {
            atomic.readFully()
        } catch (error: Exception) {
            throw IOException("Recording manifest was not committed", error)
        }
        if (!committed.contentEquals(bytes)) {
            throw IOException("Recording manifest replacement was not committed")
        }
        manifestSequences[session.id] = sequence
        val problem = durable.problem
        if (durable.phase == RecordingPhase.Completed) {
            clearFinalSaveFailure(session.id)
            // The committed manifest is authoritative. A failed clear only leaves a stale signal
            // that the next archive read ignores and retries.
            runCatching { endSignals.clear(session.id) }
        } else if (durable.problem == RecordingProblem.Empty || durable.problem == RecordingProblem.Damaged) {
            // Neither an empty nor a damaged archive can be retried into a Completed manifest, so
            // its end signal would otherwise occupy a system signal slot forever.
            runCatching { endSignals.clear(session.id) }
        } else if (durable.phase == RecordingPhase.Interrupted && problem != null && durable.finalSavePending) {
            // A retry can interrupt again with Input, Silenced, ProcessEnded or a new storage
            // error. The original lost final commit is still unresolved until a later Completed
            // save is committed, so keep the pending identity and refresh the latest reason.
            runCatching { markFinalSaveFailure(session.id, problem) }
        }
    }

    /**
     * Persist a final-save failure next to the recording so a fresh store can still
     * recover the same session as Interrupted + Storage after the manifest replacement
     * was lost. The marker is removed only after a later terminal save succeeds.
     * If the canonical sidecar path is blocked, the same durable identity is written to
     * a recovery sidecar in the session folder and finally beside the recordings root.
     * Success is returned only after the chosen marker is read back, so a fresh store
     * always sees a persisted failure instead of a stale Paused manifest.
     */
    internal fun markFinalSaveFailure(id: String, problem: RecordingProblem) {
        val sequence = nextFinalSaveFailureSequence(id)
        val bytes = "${problem.name}\n$sequence\n".toByteArray(Charsets.UTF_8)
        var firstFailure: Exception? = null
        for (marker in finalSaveFailureMarkers(id)) {
            try {
                if (markerWriteBlockedForTest?.invoke(marker) == true) {
                    throw IOException("Recording final-save failure marker write was blocked")
                }
                val parent = marker.parentFile
                if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    throw IOException("Recording final-save failure marker directory was not created")
                }
                FileOutputStream(marker, false).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                val committed = parseFinalSaveFailure(
                    runCatching { marker.readText(Charsets.UTF_8) }.getOrNull(),
                )
                if (committed.first != problem || committed.second != sequence) {
                    throw IOException("Recording final-save failure marker was not committed")
                }
                return
            } catch (error: Exception) {
                if (firstFailure == null) firstFailure = error else firstFailure.addSuppressed(error)
            }
        }
        throw IOException("Recording final-save failure marker could not be committed", firstFailure)
    }

    /**
     * Persist the explicit final-save intent before the final manifest replacement starts.
     * An ordinary pause never writes this marker, so a cold start can keep ProcessEnded
     * semantics for a normal process loss while a failed final save remains fail-closed even
     * when the final manifest and every failure marker cannot be created.
     */
    internal fun markFinalizationIntent(id: String) {
        val bytes = FINALIZATION_INTENT_CONTENT.toByteArray(Charsets.UTF_8)
        var firstFailure: Exception? = null
        for (marker in finalizationIntentMarkers(id)) {
            try {
                val parent = marker.parentFile
                if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    throw IOException("Recording finalization intent directory was not created")
                }
                FileOutputStream(marker, false).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                val committed = runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull()
                if (committed != FINALIZATION_INTENT_CONTENT) {
                    throw IOException("Recording finalization intent was not committed")
                }
                return
            } catch (error: Exception) {
                if (firstFailure == null) firstFailure = error else firstFailure.addSuppressed(error)
            }
        }
        throw IOException("Recording finalization intent could not be committed", firstFailure)
    }

    internal fun hasFinalizationIntentForRecovery(id: String): Boolean = hasFinalizationIntent(id)

    fun audioFile(id: String, chunk: RecordingChunk): File {
        require(chunk.segment > 0 && chunk.index > 0)
        return File(directory(id), chunk.fileName)
    }

    internal fun opusCheckpointFile(id: String, chunk: RecordingChunk): File {
        require(chunk.format == RecordingFormat.Opus)
        return File(directory(id), chunk.fileName + ".checkpoint.json")
    }

    internal fun opusRecoveryPadFile(id: String, chunk: RecordingChunk): File {
        require(chunk.format == RecordingFormat.Opus)
        return File(directory(id), chunk.fileName + ".pcm.pad")
    }

    internal fun hasUnresolvedOpusRecovery(id: String): Boolean {
        val listing = directory(id).listFiles()
            ?: throw IOException("Recording recovery directory is not currently readable")
        return listing.any { file ->
            file.name.endsWith(".opus.partial") ||
                file.name.endsWith(".opus.pcm.pad")
        }
    }

    internal fun hasUnsealedOpusPartial(id: String): Boolean {
        val listing = directory(id).listFiles()
            ?: throw IOException("Recording recovery directory is not currently readable")
        return listing.any { it.name.endsWith(".opus.partial") }
    }

    internal fun uncheckpointedOpusPartials(id: String): List<RecordingChunk> {
        val listing = directory(id).listFiles()
            ?: throw IOException("Recording recovery directory is not currently readable")
        return listing.asSequence()
            .filter { it.name.endsWith(".opus.partial") }
            .map { partial ->
                val chunk = RecordingChunk.fromFileName(partial.name.removeSuffix(".partial"))
                    ?: throw IOException("Invalid Opus recovery partial name")
                require(chunk.format == RecordingFormat.Opus)
                chunk
            }
            .filter { chunk ->
                C12OggCheckpointJournal(opusCheckpointFile(id, chunk)).readOrNull() == null
            }
            .toList()
    }

    /**
     * An Ogg partial without a checkpoint has no durable encoded boundary. The PCM pad is the
     * source of truth for that window. For a duplicate replay target, first remove its manifest
     * entry and pad, then discard the partial so another process death can safely retry cleanup.
     */
    internal fun discardUncheckpointedOpusPartial(
        id: String,
        chunk: RecordingChunk,
        discardRecoveryPad: Boolean = false,
    ): Boolean {
        val partial = File(directory(id), chunk.fileName + ".partial")
        if (!partial.isFile) return false
        if (C12OggCheckpointJournal(opusCheckpointFile(id, chunk)).readOrNull() != null) return false
        if (discardRecoveryPad) {
            val folder = directory(id)
            val current = when (val read = readManifest(folder)) {
                is ManifestRead.Ok -> read.session
                ManifestRead.Corrupt -> throw IOException("Cannot read Opus recovery manifest")
                ManifestRead.Unreadable -> throw IOException("Opus recovery manifest is not currently readable")
                ManifestRead.Missing -> throw IOException("Opus recovery manifest is missing")
            }
            if (current.chunks.any { it.fileName == chunk.fileName }) {
                save(current.copy(chunks = current.chunks.filterNot { it.fileName == chunk.fileName }))
            }
            val pad = opusRecoveryPadFile(id, chunk)
            if (pad.exists() && !pad.delete()) {
                throw IOException("Cannot discard uncheckpointed Opus recovery PCM pad")
            }
        }
        if (!partial.delete()) throw IOException("Cannot discard uncheckpointed Opus partial")
        return true
    }

    internal fun discardOpusOutputArtifacts(id: String, chunk: RecordingChunk) {
        listOf(
            audioFile(id, chunk),
            File(directory(id), chunk.fileName + ".partial"),
            opusCheckpointFile(id, chunk),
        ).forEach { file ->
            if (file.exists() && !file.delete()) {
                throw IOException("Cannot discard Opus recovery output artifact")
            }
        }
    }

    /** Deletes one sealed recording material path and its recovery sidecars. */
    fun deleteMaterialPath(id: String, relativePath: String): Long =
        deleteMaterialPath(id, relativePath, expectedChunk = null)

    internal fun filesForMaterialCleanup(id: String, relativePath: String): List<File> {
        require(validId(id))
        require(relativePath == "manifest.json" ||
            relativePath.matches(Regex("""s[0-9]{4,}-c[0-9]{6,}\.(?:wav|opus)"""))) {
            "Invalid recording material path"
        }
        val target = File(directory(id), relativePath)
        return if (relativePath == "manifest.json") {
            listOf(target, File(target.path + ".bak"))
        } else {
            listOf(
                target,
                File(target.path + ".checkpoint.json"),
                File(target.path + ".pcm.pad"),
                File(target.path + ".partial"),
            )
        }
    }

    internal fun deleteMaterialPath(
        id: String,
        relativePath: String,
        expectedChunk: RecordingChunk?,
        expectedSha256: String? = null,
        expectedSizeBytes: Long? = null,
        expectedManifestSha256: String? = null,
        expectedManifestSizeBytes: Long? = null,
    ): Long {
        require(validId(id))
        require(relativePath == "manifest.json" ||
            relativePath.matches(Regex("""s[0-9]{4,}-c[0-9]{6,}\.(?:wav|opus)"""))) {
            "Invalid recording material path"
        }
        val folder = directory(id)
        val folderAttributes = attributesIfPresent(folder) ?: return 0L
        if (!folderAttributes.isDirectory) throw RecordingMaterialIdentityMismatchException()
        val target = File(folder, relativePath)
        if (relativePath == "manifest.json") {
            val backup = File(target.path + ".bak")
            val manifestExists = existsDefinitely(target)
            val backupExists = existsDefinitely(backup)
            if (!manifestExists && !backupExists) return 0L
            if ((manifestExists && attributesIfPresent(target)?.isRegularFile != true) ||
                (backupExists && attributesIfPresent(backup)?.isRegularFile != true)
            ) throw RecordingMaterialIdentityMismatchException()
            if (manifestExists) verifyPinnedMaterial(target, expectedSha256, expectedSizeBytes)
            if (backupExists) verifyPinnedMaterial(backup, expectedSha256, expectedSizeBytes)
        } else {
            if (existsDefinitely(target)) {
                if (attributesIfPresent(target)?.isRegularFile != true) throw RecordingMaterialIdentityMismatchException()
                verifyPinnedMaterial(target, expectedSha256, expectedSizeBytes)
            }
            val manifest = File(folder, "manifest.json")
            val backup = File(manifest.path + ".bak")
            if (expectedManifestSha256 != null || expectedManifestSizeBytes != null) {
                if (existsDefinitely(manifest)) {
                    verifyPinnedMaterial(manifest, expectedManifestSha256, expectedManifestSizeBytes)
                }
                if (existsDefinitely(backup)) {
                    verifyPinnedMaterial(backup, expectedManifestSha256, expectedManifestSizeBytes)
                }
            }
        }
        var released = 0L
        fun remove(file: File) {
            if (!existsDefinitely(file)) return
            val attributes = attributesIfPresent(file)
            if (attributes?.isRegularFile != true) throw RecordingMaterialIdentityMismatchException()
            released = Math.addExact(released, attributes.size())
            check(file.delete()) { "Cannot delete recording material: $relativePath" }
            check(!existsDefinitely(file)) { "Cannot confirm recording material deletion: $relativePath" }
        }
        if (relativePath == "manifest.json") {
            val backup = File(target.path + ".bak")
            val size = (if (existsDefinitely(target)) target.length() else 0L) +
                (if (existsDefinitely(backup)) backup.length() else 0L)
            when (val manifest = readManifest(folder)) {
                is ManifestRead.Ok -> validateSessionForMaterialCleanup(
                    manifest.session,
                    allowMissingSealedChunks =
                        expectedManifestSha256 != null && expectedManifestSizeBytes != null,
                )
                ManifestRead.Corrupt -> throw IOException("Recording manifest is not valid for material cleanup")
                ManifestRead.Unreadable -> throw IOException("Recording manifest is not currently readable")
                ManifestRead.Missing -> throw IOException("Recording manifest is missing")
            }
            AtomicFile(target).delete()
            check(!existsDefinitely(target) && !existsDefinitely(backup)) { "Cannot confirm recording manifest deletion" }
            released += size
        } else {
            val parsedChunk = RecordingChunk.fromFileName(relativePath)
                ?: throw IllegalArgumentException("Invalid recording material path")
            val chunk = expectedChunk ?: if (parsedChunk.format == RecordingFormat.Opus) {
                val session = when (val manifest = readManifest(folder)) {
                    is ManifestRead.Ok -> manifest.session
                    ManifestRead.Corrupt -> throw IOException("Recording manifest is not valid for material cleanup")
                    ManifestRead.Unreadable -> throw IOException("Recording manifest is not currently readable")
                    ManifestRead.Missing -> throw IOException("Recording manifest is missing")
                }
                session.chunks.singleOrNull { it.fileName == relativePath }
                    ?: throw IOException("Opus chunk is not present in the recording manifest")
            } else {
                parsedChunk
            }
            require(chunk.fileName == relativePath) { "Recording chunk does not match its material path" }
            if (chunk.format == RecordingFormat.Opus) {
                if (hasUnresolvedOpusRecovery(id)) {
                    throw IOException("Unsealed Opus checkpoint or recovery PCM must be retained")
                }
                if (target.isFile) validateSealedOpusChunkForMaterialCleanup(id, chunk, target)
            } else {
                val unexpectedSidecar = listOf(
                    File(target.path + ".checkpoint.json"),
                    File(target.path + ".pcm.pad"),
                    File(target.path + ".partial"),
                ).firstOrNull(::existsDefinitely)
                if (unexpectedSidecar != null) {
                    throw IOException("Unexpected recording recovery sidecar must be retained: ${unexpectedSidecar.name}")
                }
            }
            remove(target)
            if (chunk.format == RecordingFormat.Opus) {
                remove(File(target.path + ".checkpoint.json"))
                remove(File(target.path + ".pcm.pad"))
                remove(File(target.path + ".partial"))
            }
        }
        val remaining = folder.listFiles() ?: throw IOException("Cannot inspect recording directory after material cleanup")
        if (remaining.isEmpty()) check(folder.delete()) { "Cannot remove empty recording directory" }
        return released
    }

    private fun existsDefinitely(file: File): Boolean = attributesIfPresent(file) != null

    private fun attributesIfPresent(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun verifyPinnedMaterial(
        file: File,
        expectedSha256: String?,
        expectedSizeBytes: Long?,
    ) {
        if (expectedSha256 == null && expectedSizeBytes == null) return
        if (expectedSha256 == null || expectedSizeBytes == null) {
            throw RecordingMaterialIdentityMismatchException()
        }
        val attributes = attributesIfPresent(file)
        if (attributes == null || !attributes.isRegularFile || attributes.size() != expectedSizeBytes) {
            throw RecordingMaterialIdentityMismatchException()
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                size = Math.addExact(size, count.toLong())
                if (size > expectedSizeBytes) throw RecordingMaterialIdentityMismatchException()
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        if (size != expectedSizeBytes || actual != expectedSha256) {
            throw RecordingMaterialIdentityMismatchException()
        }
    }

    /**
     * 兼容旧版“会话 marker”账本：910e878 曾把已计入会话写在录音目录旁。新写入统一进入
     * note.json，这里只读旧标记，保证升级后旧稿不会被再计一次。
     */
    fun materialSavedSessionIds(noteId: String): Set<String> {
        require(validId(noteId))
        return root.listFiles().orEmpty().asSequence()
            .filter { it.isDirectory && validId(it.name) }
            .filter { folder ->
                runCatching {
                    File(folder, MATERIAL_SAVED_MARKER).readText(Charsets.UTF_8).trim() == noteId
                }.getOrDefault(false)
            }
            .map { it.name }
            .toSet()
    }

    /**
     * A scan of the recordings root. [retainIds] is null when the directory listing itself could
     * not be read: that is not the same as an empty root, so callers must not prune end signals.
     */
    internal data class ArchiveScan(
        val archives: List<RecordingArchive>,
        val retainIds: Set<String>?,
        val complete: Boolean,
    )

    fun archives(recover: Boolean): List<RecordingArchive> = archiveScan(recover).archives

    internal fun archiveScan(
        recover: Boolean,
        protectedSession: RecordingSession? = null,
    ): ArchiveScan {
        val listing = root.listFiles() ?: run {
            // A missing recordings root is the confirmed first-run empty archive, not an
            // unreadable directory. Create it so the same process can converge immediately;
            // only an existing-but-unlistable root is unknown.
            if (!root.exists() && root.mkdirs()) emptyArray<File>() else {
                return ArchiveScan(emptyList(), retainIds = null, complete = false)
            }
        }
        val signals = signalSnapshot()
        val archives = mutableListOf<RecordingArchive>()
        val retainIds = linkedSetOf<String>()
        protectedSession?.let {
            retainIds += it.id
            archives += RecordingArchive(it.id, it)
        }
        for (folder in listing.filter { it.isDirectory && validId(it.name) }
            .sortedByDescending { it.lastModified() }) {
            if (folder.name == protectedSession?.id) continue
            when (val manifest = readManifest(folder)) {
                is ManifestRead.Ok -> {
                    retainIds += folder.name
                    archives += readArchive(manifest.session, recover, signals)
                }
                ManifestRead.Missing -> {
                    // A confirmed absence can be the crash window after receipt-authorized
                    // manifest deletion. Cleanup may recover from its frozen pinned session.
                    retainIds += folder.name
                    archives += RecordingArchive(
                        folder.name,
                        null,
                        damaged = false,
                        unavailable = true,
                        manifestMissing = true,
                    )
                }
                ManifestRead.Unreadable -> {
                    // A transient I/O failure says nothing about whether the archive (or its end
                    // signal) is still valid, so keep both for the next scan.
                    retainIds += folder.name
                    archives += RecordingArchive(
                        folder.name,
                        null,
                        damaged = false,
                        unavailable = true,
                    )
                }
                ManifestRead.Corrupt -> {
                    // A corrupt or incomplete manifest is still an unknown recording for cleanup.
                    // Keep it visible to fail-closed callers even though the recording UI may
                    // release its end signal after classifying it as damaged.
                    runCatching { endSignals.clear(folder.name) }
                    retainIds += folder.name
                    archives += RecordingArchive(
                        folder.name,
                        null,
                        damaged = true,
                        unavailable = true,
                    )
                }
            }
        }
        return ArchiveScan(
            archives = archives,
            retainIds = retainIds,
            complete = archives.none { it.unavailable } &&
                (signals is RecordingEndSignalSnapshot.Known ||
                    archives.none { archive ->
                        archive.session?.let { session ->
                            session.phase != RecordingPhase.Completed &&
                                session.problem != RecordingProblem.Empty &&
                                session.problem != RecordingProblem.Damaged
                        } == true
                    }),
        )
    }

    private sealed interface ManifestRead {
        data class Ok(val session: RecordingSession) : ManifestRead
        data object Missing : ManifestRead
        data object Corrupt : ManifestRead
        data object Unreadable : ManifestRead
    }

    private fun readManifest(folder: File): ManifestRead = try {
        if (manifestReadBlockedForTest?.invoke(folder) == true) {
            throw IOException("Recording manifest read was blocked")
        }
        val manifest = File(folder, "manifest.json")
        val session = json.decodeFromString<RecordingSession>(
            AtomicFile(manifest).readFully().toString(Charsets.UTF_8),
        )
        require(session.id == folder.name)
        validate(session)
        ManifestRead.Ok(session)
    } catch (_: FileNotFoundException) {
        val manifest = File(folder, "manifest.json")
        // A missing file is only confirmed corruption when the directory itself is readable.
        // File.exists() also answers false when the containing directory denies access.
        if (manifest.exists() ||
            File("${manifest.path}.bak").exists() ||
            folder.listFiles() == null
        ) {
            ManifestRead.Unreadable
        } else {
            ManifestRead.Missing
        }
    } catch (_: IOException) {
        ManifestRead.Unreadable
    } catch (_: SecurityException) {
        ManifestRead.Unreadable
    } catch (_: Exception) {
        ManifestRead.Corrupt
    }

    private fun readArchive(
        session: RecordingSession,
        recover: Boolean,
        signals: RecordingEndSignalSnapshot,
    ): RecordingArchive = try {
        val recovered = if (session.phase == RecordingPhase.Completed) {
            runCatching { endSignals.clear(session.id) }
            session
        } else {
            val failure = finalSaveFailure(session.id)
            val failureWins = failure != null && when {
                failure.sequence > session.manifestSequence -> true
                failure.sequence == 0L ->
                    !(session.phase == RecordingPhase.Interrupted && session.finalSavePending)
                else -> false
            }
            val markerRecovered = if (failure == null || !failureWins) session else session.copy(
                phase = RecordingPhase.Interrupted,
                problem = failure.problem,
                finalSavePending = true,
            )
            val recoveredWithSignal = applyEndSignal(markerRecovered, signals)
            if (recoveredWithSignal.problem == RecordingProblem.Empty ||
                recoveredWithSignal.problem == RecordingProblem.Damaged
            ) {
                runCatching { endSignals.clear(recoveredWithSignal.id) }
            }
            recoveredWithSignal
        }
        if (!recover) {
            val projected = if (signals is RecordingEndSignalSnapshot.Unknown) {
                failClosed(recovered)
            } else {
                recovered
            }
            val materialUnavailable = try {
                projected?.let { candidate ->
                    if (candidate.materializable) validateSessionForMaterialCleanup(candidate)
                    false
                } ?: true
            } catch (_: Exception) {
                true
            }
            RecordingArchive(
                recovered.id,
                projected,
                damaged = recovered.problem == RecordingProblem.Damaged,
                unavailable = projected != recovered || materialUnavailable,
            )
        } else {
            val archive = recover(recovered, persistHint = recovered != session, signals)
            if (signals is RecordingEndSignalSnapshot.Unknown) {
                val projected = failClosed(archive.session)
                RecordingArchive(
                    archive.id,
                    projected,
                    archive.damaged,
                    archive.unavailable || projected != archive.session,
                )
            } else {
                archive
            }
        }
    } catch (_: Exception) {
        RecordingArchive(session.id, null, damaged = false, unavailable = true)
    }

    /**
     * Checks sealed material and C12 sidecars without mutating or recovering them. A retry with
     * a complete pinned receipt may find an already deleted sealed chunk, so its manifest can be
     * removed after every remaining chunk and recovery sidecar has been checked.
     */
    internal fun validateSessionForMaterialCleanup(
        session: RecordingSession,
        allowMissingSealedChunks: Boolean = false,
    ) {
        require(session.materializable) { "Recording is not sealed for material cleanup" }
        require(session.recoveryPcmSamples == 0L && session.recoveryPcmSegment == null) {
            "Pending Opus recovery PCM must be retained"
        }
        val listing = directory(session.id).listFiles()
            ?: throw IOException("Recording recovery directory is not currently readable")
        if (listing.any { it.name.endsWith(".opus.partial") }) {
            throw IOException("Unsealed Opus partial must be retained")
        }
        val expectedCheckpointNames = session.chunks
            .filter { it.format == RecordingFormat.Opus }
            .map { it.fileName + ".checkpoint.json" }
            .toSet()
        listing.filter { it.name.endsWith(".opus.checkpoint.json") }.forEach { file ->
            if (file.name !in expectedCheckpointNames) {
                throw IOException("Unknown Opus checkpoint must be retained")
            }
        }
        listing.filter { it.name.endsWith(".opus.pcm.pad") }.forEach { file ->
            try {
                PcmRecoveryPad(file).samples
            } catch (error: Exception) {
                throw IOException("Opus recovery PCM is not currently readable", error)
            }
            throw IOException("Opus recovery PCM sidecar must be retained until recovery completes")
        }
        session.chunks.filter { it.format == RecordingFormat.Opus }.forEach { chunk ->
            val audio = audioFile(session.id, chunk)
            if (!audio.isFile && allowMissingSealedChunks) return@forEach
            require(audio.isFile) { "Sealed Opus recording is missing" }
            val checkpoint = C12OggCheckpointJournal(opusCheckpointFile(session.id, chunk)).read()
            require(checkpoint.fileName == chunk.fileName && checkpoint.byteCount == audio.length()) {
                "Sealed Opus checkpoint does not match the recording file"
            }
            val scan = OggPageScanner.scan(audio.readBytes())
            require(scan.isComplete && scan.validBytes.toLong() == audio.length()) {
                "Sealed Opus Ogg stream is incomplete"
            }
            require(scan.pages.size.toLong() == checkpoint.pageSequence) {
                "Sealed Opus checkpoint page count does not match"
            }
            validateRecordingAudio(audio, chunk)
        }
    }

    private fun validateSealedOpusChunkForMaterialCleanup(id: String, chunk: RecordingChunk, audio: File) {
        require(audio.isFile) { "Sealed Opus recording is missing" }
        val checkpoint = C12OggCheckpointJournal(opusCheckpointFile(id, chunk)).read()
        require(checkpoint.fileName == chunk.fileName && checkpoint.byteCount == audio.length()) {
            "Sealed Opus checkpoint does not match the recording file"
        }
        val scan = OggPageScanner.scan(audio.readBytes())
        require(scan.isComplete && scan.validBytes.toLong() == audio.length()) {
            "Sealed Opus Ogg stream is incomplete"
        }
        require(scan.pages.size.toLong() == checkpoint.pageSequence) {
            "Sealed Opus checkpoint page count does not match"
        }
        validateRecordingAudio(audio, chunk)
    }

    private fun signalSnapshot(): RecordingEndSignalSnapshot =
        runCatching { endSignals.snapshot() }.getOrElse { RecordingEndSignalSnapshot.Unknown }

    private fun recover(
        session: RecordingSession,
        persistHint: Boolean = false,
        signals: RecordingEndSignalSnapshot = RecordingEndSignalSnapshot.Known(emptySet()),
    ): RecordingArchive {
        var damaged = session.problem == RecordingProblem.Damaged
        var unavailable: Throwable? = null
        val known = session.chunks.associateBy { it.fileName }
        val listing = directory(session.id).listFiles()
        if (listing == null) {
            return RecordingArchive(
                session.id,
                temporaryUnavailable(session),
                damaged = false,
                unavailable = true,
            )
        }
        var recoveryPcmSamples = session.recoveryPcmSamples
        var recoveryPcmSegment = session.recoveryPcmSegment
        val files = listing.filter { it.extension == "wav" || it.extension == "opus" }
        val found = files.mapNotNull { file ->
            val parsed = RecordingChunk.fromFileName(file.name)
            if (parsed == null) { damaged = true; return@mapNotNull null }
            val chunk = known[file.name] ?: parsed
            when (chunk.format) {
                RecordingFormat.Wav -> when (val recovery = PcmWavFile.recover(file, wavAttributeResultForTest)) {
                    is PcmWavRecovery.Recovered -> chunk.copy(samples = recovery.samples)
                    PcmWavRecovery.Corrupt -> {
                        damaged = true
                        chunk
                    }
                    is PcmWavRecovery.Unavailable -> {
                        if (unavailable == null) unavailable = recovery.cause
                        chunk
                    }
                }
                RecordingFormat.Opus -> try {
                    val checkpoint = C12OggCheckpointJournal(opusCheckpointFile(session.id, chunk)).readOrNull()
                    val reconciled = OpusOggFile.reconcile(file, chunk, checkpoint)
                    val pad = PcmRecoveryPad(opusRecoveryPadFile(session.id, chunk))
                    if (checkpoint != null && checkpoint.pcmSamples == reconciled.samples && checkpoint.byteCount == file.length() &&
                        OggPageScanner.scan(file.readBytes()).pages.lastOrNull()?.isEndOfStream == true) {
                        pad.discardThrough(reconciled.samples)
                    }
                    reconciled
                } catch (error: IOException) {
                    if (unavailable == null) unavailable = error
                    chunk
                } catch (_: Exception) {
                    damaged = true
                    chunk
                }
            }
        }.sortedWith(compareBy({ it.segment }, { it.index })).toMutableList()
        if (unavailable != null) {
            return RecordingArchive(
                session.id,
                temporaryUnavailable(session),
                damaged = false,
                unavailable = true,
            )
        }
        var unsealedOpus = false
        var recoveryPadReadFailed = false
        val partials = listing.filter { it.name.endsWith(".opus.partial") }
        partials.forEach { partial ->
            val baseName = partial.name.removeSuffix(".partial")
            val chunk = known[baseName] ?: RecordingChunk.fromFileName(baseName) ?: run {
                damaged = true
                return@forEach
            }
            val padFile = opusRecoveryPadFile(session.id, chunk)
            val pad = PcmRecoveryPad(padFile)
            runCatching { pad.samples }.onFailure {
                unsealedOpus = true
                recoveryPadReadFailed = true
            }
            val checkpoint = C12OggCheckpointJournal(opusCheckpointFile(session.id, chunk)).readOrNull()
            val recoveredThroughCheckpoint = runCatching {
                require(checkpoint != null)
                require(checkpoint.pcmSamples > 0L)
                val scan = OggPageScanner.recoverToCheckpoint(partial, checkpoint)
                if (!scan.pages.last().isEndOfStream) {
                    OggPageScanner.markEndOfStream(partial)
                }
                val reconciled = OpusOggFile.reconcile(partial, chunk, checkpoint)
                require(reconciled.samples == checkpoint.pcmSamples)
                pad.discardThrough(reconciled.samples)
                val target = audioFile(session.id, chunk)
                require(!target.exists())
                check(partial.renameTo(target))
                if (reconciled.samples > 0L) found += reconciled
                true
            }.getOrElse { false }
            if (!recoveredThroughCheckpoint) {
                unsealedOpus = true
                val padStartSample = if (padFile.isFile) {
                    runCatching { pad.startSample }.getOrNull()
                } else {
                    null
                }
                val checkpointSamples = checkpoint?.pcmSamples ?:
                    if (padStartSample == 0L) 0L else chunk.samples
                if (found.none { it.fileName == baseName }) found += chunk.copy(samples = checkpointSamples)
            }
        }
        // A recovery target can hold an exact second copy of the previous chunk's pending pad.
        // Exclude only that recognizable adjacent, uncheckpointed copy from the recovery total.
        val duplicateTargetPadNames = partials.mapNotNull { partial ->
            val target = RecordingChunk.fromFileName(partial.name.removeSuffix(".partial"))
                ?: return@mapNotNull null
            if (C12OggCheckpointJournal(opusCheckpointFile(session.id, target)).readOrNull() != null) {
                return@mapNotNull null
            }
            val source = known.values.firstOrNull { chunk ->
                chunk.format == RecordingFormat.Opus &&
                    chunk.segment == target.segment &&
                    chunk.index + 1 == target.index
            } ?: return@mapNotNull null
            val sourcePad = PcmRecoveryPad(opusRecoveryPadFile(session.id, source))
            val targetPad = PcmRecoveryPad(opusRecoveryPadFile(session.id, target))
            val sourceSamples = runCatching { sourcePad.samples }.getOrNull() ?: return@mapNotNull null
            val targetSamples = runCatching { targetPad.samples }.getOrNull() ?: return@mapNotNull null
            if (sourceSamples > 0L && sourceSamples == targetSamples &&
                runCatching { sourcePad.read().contentEquals(targetPad.read()) }.getOrDefault(false)) {
                target.fileName + ".pcm.pad"
            } else {
                null
            }
        }.toSet()
        val recoveryPads = listing.filter {
            it.name.endsWith(".opus.pcm.pad") && it.name !in duplicateTargetPadNames
        }
        val recoverablePadChunks = mutableSetOf<String>()
        if (recoveryPads.isNotEmpty() && !recoveryPadReadFailed) {
            var recoveredPadSamples = 0L
            var recoveredPadSegment: Int? = null
            recoveryPads.forEach { file ->
                val baseName = file.name.removeSuffix(".pcm.pad")
                val chunk = known[baseName] ?: RecordingChunk.fromFileName(baseName) ?: run {
                    unsealedOpus = true
                    recoveryPadReadFailed = true
                    return@forEach
                }
                val padSamples = runCatching { PcmRecoveryPad(file).samples }.getOrElse {
                    unsealedOpus = true
                    recoveryPadReadFailed = true
                    0L
                }
                if (padSamples > 0L) {
                    // A pad can replace a missing file only when it contains the whole chunk.
                    if (chunk.samples == 0L && PcmRecoveryPad(file).startSample == 0L) {
                        recoverablePadChunks += chunk.fileName
                    }
                    recoveredPadSamples = Math.addExact(recoveredPadSamples, padSamples)
                    recoveredPadSegment = maxOf(recoveredPadSegment ?: chunk.segment, chunk.segment)
                }
            }
            if (!recoveryPadReadFailed) {
                if (recoveryPcmSamples > recoveredPadSamples) {
                    val missingPadSamples = recoveryPcmSamples - recoveredPadSamples
                    val committedIntoSealedChunks = found.asSequence()
                        .filter { it.format == RecordingFormat.Opus }
                        .mapNotNull { recovered ->
                            known[recovered.fileName]?.takeIf { original ->
                                original.format == RecordingFormat.Opus &&
                                    original.segment == recoveryPcmSegment &&
                                    recovered.samples > original.samples
                            }?.let { original -> recovered.samples - original.samples }
                        }
                        .sum()
                    if (committedIntoSealedChunks == missingPadSamples) {
                        recoveryPcmSamples = recoveredPadSamples
                        recoveryPcmSegment = recoveredPadSegment
                    } else {
                        unsealedOpus = true
                    }
                } else {
                    recoveryPcmSamples = recoveredPadSamples
                    recoveryPcmSegment = recoveredPadSegment
                }
            }
        }
        if (recoveryPcmSamples > 0L && recoveryPads.isEmpty()) {
            // Keep the manifest recovery count visible if its PCM pad is temporarily absent.
            unsealedOpus = true
        }
        val missing = known.filterKeys { name -> found.none { it.fileName == name } }
            .filterKeys { name -> partials.none { it.name.removeSuffix(".partial") == name } }
            .values
        if (missing.any {
                it.format != RecordingFormat.Opus ||
                    recoveryPadReadFailed ||
                    it.fileName !in recoverablePadChunks
            }) {
            damaged = true
        }
        val repairedChunks = (found + missing).sortedWith(compareBy({ it.segment }, { it.index }))
        val repairedSamples = Math.addExact(repairedChunks.sumOf { it.samples }, recoveryPcmSamples)
        val committedInterruptionWins = session.phase == RecordingPhase.Interrupted &&
            session.problem != null && session.problem != RecordingProblem.ProcessEnded
        val pending = session.finalSavePending || unsealedOpus || recoveryPcmSamples > 0L ||
            session.problem == RecordingProblem.Storage ||
            hasFinalizationIntent(session.id) ||
            (repairedSamples > 0 &&
                session.phase != RecordingPhase.Completed &&
                session.problem != RecordingProblem.Damaged &&
                !committedInterruptionWins &&
                signals is RecordingEndSignalSnapshot.Known &&
                session.id in signals.sessionIds)
        val problem = when {
            damaged -> RecordingProblem.Damaged
            pending && (session.active || unsealedOpus || recoveryPcmSamples > 0L) -> RecordingProblem.Storage
            repairedSamples == 0L && (session.active || session.problem == null) -> RecordingProblem.Empty
            session.active -> RecordingProblem.ProcessEnded
            else -> session.problem
        }
        val repaired = session.copy(
            chunks = repairedChunks,
            currentSegment = maxOf(session.currentSegment, found.maxOfOrNull { it.segment } ?: 1, recoveryPcmSegment ?: 1),
            phase = if (session.active || damaged || unsealedOpus) RecordingPhase.Interrupted else session.phase,
            problem = problem,
            finalSavePending = pending &&
                problem != RecordingProblem.Empty &&
                problem != RecordingProblem.Damaged,
            recoveryPcmSamples = recoveryPcmSamples,
            recoveryPcmSegment = recoveryPcmSegment,
        )
        if (repaired != session || persistHint) {
            try {
                save(repaired)
            } catch (error: Exception) {
                // A system signal (or a marker) already carries the failure identity. When the
                // storage that caused the failure is still unavailable, keep returning the
                // recovered in-memory state instead of turning the archive into "damaged".
                if (!persistHint) throw error
            }
        }
        return RecordingArchive(session.id, repaired, damaged, unavailable = false)
    }

    internal fun retainEndSignals(sessionIds: Set<String>) {
        runCatching { endSignals.retain(sessionIds) }
    }

    /**
     * A system end signal is the durable fact that the user requested the end but no Completed
     * manifest was confirmed. It must never downgrade a committed Completed manifest, and a
     * committed Interrupted manifest that already carries finalSavePending keeps its newer reason.
     */
    private fun applyEndSignal(
        session: RecordingSession,
        signals: RecordingEndSignalSnapshot,
    ): RecordingSession {
        if (session.phase == RecordingPhase.Completed ||
            session.problem == RecordingProblem.Empty ||
            session.problem == RecordingProblem.Damaged ||
            (session.phase == RecordingPhase.Interrupted &&
                session.problem != null &&
                session.problem != RecordingProblem.ProcessEnded)
        ) return session
        if (effectiveSamples(session) == 0L) return session
        if (signals !is RecordingEndSignalSnapshot.Known || session.id !in signals.sessionIds) {
            return session
        }
        return session.copy(
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.Storage,
            finalSavePending = true,
        )
    }

    /**
     * The system end signal must also classify a recording whose first checkpoint never committed:
     * the durable manifest still reports zero samples while the WAV payload already holds PCM.
     */
    private fun effectiveSamples(session: RecordingSession): Long {
        val known = session.samples
        if (known > 0L) return known
        return directory(session.id).listFiles().orEmpty().sumOf { file ->
            when (file.extension) {
                "wav" -> ((file.length() - WAV_HEADER_BYTES).coerceAtLeast(0L)) / 2L
                "opus" -> RecordingChunk.fromFileName(file.name)?.let { chunk ->
                    runCatching { C12OggCheckpointJournal(opusCheckpointFile(session.id, chunk)).read().pcmSamples }
                        .getOrDefault(0L)
                } ?: 0L
                else -> 0L
            }
        }
    }

    /**
     * When the system signal store cannot be read, a non-terminal recording that could still hold
     * material must stay excluded. The fail-closed state is only returned to callers; the honest
     * on-disk state is persisted separately so a later readable scan can converge.
     */
    private fun failClosed(session: RecordingSession?): RecordingSession? {
        if (session == null) return null
        return temporaryUnavailable(session)
    }

    /**
     * Excludes an archive that cannot currently be trusted without writing that inference into the
     * recording's durable identity. The next readable scan is authoritative.
     */
    private fun temporaryUnavailable(session: RecordingSession): RecordingSession {
        if (session.phase == RecordingPhase.Completed ||
            session.problem == RecordingProblem.Empty ||
            session.problem == RecordingProblem.Damaged ||
            effectiveSamples(session) == 0L
        ) return session
        return session.copy(
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.Storage,
            finalSavePending = true,
        )
    }

    private fun directory(id: String): File {
        require(validId(id)) { "Invalid recording identity" }
        return File(root, id)
    }

    // The first path is the historical sidecar. The fallbacks keep the identity durable when
    // that exact path cannot be created. The last path lives outside the recordings root so a
    // failure that blocks every tenant-root/session write can still preserve the identity.
    private fun finalSaveFailureMarkers(id: String): List<File> = listOf(
        File(directory(id), FINAL_SAVE_FAILURE_MARKER),
        File(directory(id), FINAL_SAVE_FAILURE_RECOVERY_MARKER),
        File(root, "$FINAL_SAVE_FAILURE_ROOT_MARKER_PREFIX$id"),
        File(ownerFailureRoot, id),
    )

    private data class FinalSaveFailure(val problem: RecordingProblem, val sequence: Long)

    private fun finalSaveFailure(id: String): FinalSaveFailure? {
        var best: FinalSaveFailure? = null
        for (marker in finalSaveFailureMarkers(id)) {
            if (!marker.isFile) continue
            val parsed = parseFinalSaveFailure(runCatching { marker.readText(Charsets.UTF_8) }.getOrNull())
            val problem = parsed.first ?: RecordingProblem.Storage
            if (best == null || parsed.second > best.sequence) {
                best = FinalSaveFailure(problem, parsed.second)
            }
        }
        return best
    }

    private fun nextFinalSaveFailureSequence(id: String): Long {
        val manifestSequence = maxOf(
            manifestSequences[id] ?: 0L,
            persistedManifestSequence(id),
        )
        return maxOf(finalSaveFailureSequence(id), manifestSequence) + 1
    }

    private fun nextManifestSequence(session: RecordingSession): Long {
        val tracked = manifestSequences[session.id] ?: 0L
        return maxOf(session.manifestSequence, tracked, finalSaveFailureSequence(session.id)) + 1
    }

    private fun finalSaveFailureSequence(id: String): Long {
        var maxSequence = 0L
        for (marker in finalSaveFailureMarkers(id)) {
            if (!marker.isFile) continue
            val sequence = parseFinalSaveFailure(
                runCatching { marker.readText(Charsets.UTF_8) }.getOrNull(),
            ).second
            if (sequence > maxSequence) maxSequence = sequence
        }
        return maxSequence
    }

    private fun persistedManifestSequence(id: String): Long = runCatching {
        json.decodeFromString<RecordingSession>(
            AtomicFile(File(directory(id), "manifest.json")).readFully().toString(Charsets.UTF_8),
        ).manifestSequence
    }.getOrDefault(0L)

    private fun hasFinalizationIntent(id: String): Boolean =
        finalizationIntentMarkers(id).any { marker ->
            marker.isFile &&
                runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull() == FINALIZATION_INTENT_CONTENT
        }

    private fun finalizationIntentMarkers(id: String): List<File> = listOf(
        File(directory(id), FINALIZATION_INTENT_MARKER),
        File(ownerFailureRoot, "$id$FINALIZATION_INTENT_OWNER_SUFFIX"),
    )

    private fun parseFinalSaveFailure(text: String?): Pair<RecordingProblem?, Long> {
        if (text == null) return null to 0L
        val lines = text.trim().lines()
        val problem = lines.firstOrNull()?.let { runCatching { RecordingProblem.valueOf(it) }.getOrNull() }
        val sequence = lines.getOrNull(1)?.toLongOrNull() ?: 0L
        return problem to sequence
    }

    private fun clearFinalSaveFailure(id: String) {
        finalSaveFailureMarkers(id).forEach { marker -> runCatching { marker.delete() } }
        finalizationIntentMarkers(id).forEach { marker -> runCatching { marker.delete() } }
        runCatching { ownerFailureRoot.delete() }
    }

    private fun validate(session: RecordingSession) {
        require(session.schemaVersion == 1 && session.currentSegment > 0)
        require(session.noteId == null || validId(session.noteId))
        require(session.recoveryPcmSamples >= 0)
        require((session.recoveryPcmSamples == 0L) == (session.recoveryPcmSegment == null))
        require(session.recoveryPcmSegment == null || session.recoveryPcmSegment in 1..session.currentSegment)
        require(session.chunks.all { it.segment in 1..session.currentSegment && it.index > 0 && it.samples >= 0 })
        require(session.chunks.map { it.fileName }.distinct().size == session.chunks.size)
    }

    companion object {
        private const val MATERIAL_SAVED_MARKER = "material-saved"
        private const val FINAL_SAVE_FAILURE_MARKER = "final-save-failure"
        private const val FINAL_SAVE_FAILURE_RECOVERY_MARKER = "final-save-failure.recovery"
        private const val FINAL_SAVE_FAILURE_ROOT_MARKER_PREFIX = ".final-save-failure-"
        private const val FINAL_SAVE_FAILURE_OWNER_DIR = ".recording-final-save-failures"
        private const val FINALIZATION_INTENT_MARKER = "final-save-intent"
        private const val FINALIZATION_INTENT_OWNER_SUFFIX = ".intent"
        private const val FINALIZATION_INTENT_CONTENT = "finalize"
        private const val WAV_HEADER_BYTES = 44L
        private fun validId(id: String): Boolean = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    }
}
