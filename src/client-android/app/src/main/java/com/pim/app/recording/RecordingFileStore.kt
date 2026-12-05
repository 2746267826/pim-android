package com.pim.app.recording

import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class RecordingFileStore(private val root: File) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val ownerFailureRoot = File(root.parentFile ?: root, FINAL_SAVE_FAILURE_OWNER_DIR)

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

    fun create(now: Long, noteId: String? = null): RecordingSession {
        val session = RecordingSession(UUID.randomUUID().toString(), now, noteId = noteId)
        check(directory(session.id).mkdirs()) { "Cannot create recording directory" }
        save(session)
        return session
    }

    fun save(session: RecordingSession) {
        validate(session)
        val durable = when {
            session.phase == RecordingPhase.Completed -> session.copy(finalSavePending = false)
            session.phase == RecordingPhase.Interrupted && session.problem == RecordingProblem.Storage ->
                session.copy(finalSavePending = true)
            else -> session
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
        val problem = session.problem
        if (session.phase == RecordingPhase.Completed) {
            clearFinalSaveFailure(session.id)
        } else if (session.phase == RecordingPhase.Interrupted && problem != null &&
            (problem == RecordingProblem.Storage || finalSaveFailure(session.id) != null)
        ) {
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

    fun audioFile(id: String, chunk: RecordingChunk): File {
        require(chunk.segment > 0 && chunk.index > 0)
        return File(directory(id), chunk.fileName)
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

    fun archives(recover: Boolean): List<RecordingArchive> = root.listFiles().orEmpty()
        .filter { it.isDirectory && validId(it.name) }
        .sortedByDescending { it.lastModified() }
        .map { folder ->
            try {
                val session = json.decodeFromString<RecordingSession>(
                    AtomicFile(File(folder, "manifest.json")).readFully().toString(Charsets.UTF_8)
                )
                require(session.id == folder.name)
                validate(session)
                val failure = if (session.phase == RecordingPhase.Completed) null else finalSaveFailure(session.id)
                val recovered = if (failure == null) session else session.copy(
                    phase = RecordingPhase.Interrupted,
                    problem = failure,
                    finalSavePending = true,
                )
                if (!recover) RecordingArchive(
                    recovered.id,
                    recovered,
                    damaged = recovered.problem == RecordingProblem.Damaged,
                ) else recover(recovered)
            } catch (_: Exception) {
                RecordingArchive(folder.name, null, damaged = true)
            }
        }

    private fun recover(session: RecordingSession): RecordingArchive {
        var damaged = session.problem == RecordingProblem.Damaged
        val known = session.chunks.associateBy { it.fileName }
        val files = directory(session.id).listFiles().orEmpty().filter { it.extension == "wav" }
        val found = files.mapNotNull { file ->
            val match = CHUNK_NAME.matchEntire(file.name)
            if (match == null) { damaged = true; return@mapNotNull null }
            val chunk = RecordingChunk(match.groupValues[1].toInt(), match.groupValues[2].toInt())
            try { chunk.copy(samples = PcmWavFile.recover(file)) }
            catch (_: Exception) { damaged = true; known[file.name] ?: chunk }
        }.sortedWith(compareBy({ it.segment }, { it.index }))
        val missing = known.filterKeys { name -> found.none { it.fileName == name } }.values
        if (missing.isNotEmpty()) damaged = true
        val pending = session.finalSavePending || session.problem == RecordingProblem.Storage ||
            (session.active && !damaged)
        val problem = when {
            damaged -> RecordingProblem.Damaged
            session.active && session.phase == RecordingPhase.Paused -> RecordingProblem.Storage
            session.active -> RecordingProblem.ProcessEnded
            else -> session.problem
        }
        val repaired = session.copy(
            chunks = (found + missing).sortedWith(compareBy({ it.segment }, { it.index })),
            currentSegment = maxOf(session.currentSegment, found.maxOfOrNull { it.segment } ?: 1),
            phase = if (session.active || damaged) RecordingPhase.Interrupted else session.phase,
            problem = problem,
            finalSavePending = pending,
        )
        if (repaired != session) save(repaired)
        return RecordingArchive(session.id, repaired, damaged)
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

    private fun finalSaveFailure(id: String): RecordingProblem? {
        var found = false
        var bestSequence = Long.MIN_VALUE
        var bestProblem: RecordingProblem? = null
        for (marker in finalSaveFailureMarkers(id)) {
            if (!marker.isFile) continue
            found = true
            val parsed = parseFinalSaveFailure(runCatching { marker.readText(Charsets.UTF_8) }.getOrNull())
            val problem = parsed.first ?: RecordingProblem.Storage
            if (parsed.second > bestSequence) {
                bestSequence = parsed.second
                bestProblem = problem
            }
        }
        return bestProblem ?: if (found) RecordingProblem.Storage else null
    }

    private fun nextFinalSaveFailureSequence(id: String): Long {
        var maxSequence = 0L
        for (marker in finalSaveFailureMarkers(id)) {
            if (!marker.isFile) continue
            val sequence = parseFinalSaveFailure(
                runCatching { marker.readText(Charsets.UTF_8) }.getOrNull(),
            ).second
            if (sequence > maxSequence) maxSequence = sequence
        }
        return maxSequence + 1
    }

    private fun parseFinalSaveFailure(text: String?): Pair<RecordingProblem?, Long> {
        if (text == null) return null to 0L
        val lines = text.trim().lines()
        val problem = lines.firstOrNull()?.let { runCatching { RecordingProblem.valueOf(it) }.getOrNull() }
        val sequence = lines.getOrNull(1)?.toLongOrNull() ?: 0L
        return problem to sequence
    }

    private fun clearFinalSaveFailure(id: String) {
        finalSaveFailureMarkers(id).forEach { marker -> runCatching { marker.delete() } }
        runCatching { ownerFailureRoot.delete() }
    }

    private fun validate(session: RecordingSession) {
        require(session.schemaVersion == 1 && session.currentSegment > 0)
        require(session.noteId == null || validId(session.noteId))
        require(session.chunks.all { it.segment in 1..session.currentSegment && it.index > 0 && it.samples >= 0 })
        require(session.chunks.map { it.fileName }.distinct().size == session.chunks.size)
    }

    companion object {
        private const val MATERIAL_SAVED_MARKER = "material-saved"
        private const val FINAL_SAVE_FAILURE_MARKER = "final-save-failure"
        private const val FINAL_SAVE_FAILURE_RECOVERY_MARKER = "final-save-failure.recovery"
        private const val FINAL_SAVE_FAILURE_ROOT_MARKER_PREFIX = ".final-save-failure-"
        private const val FINAL_SAVE_FAILURE_OWNER_DIR = ".recording-final-save-failures"
        private val CHUNK_NAME = Regex("s([0-9]{4,})-c([0-9]{6,})\\.wav")
        private fun validId(id: String): Boolean = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    }
}
