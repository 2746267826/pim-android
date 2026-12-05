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

    /**
     * Test-only seam replacing AtomicFile's final replacement step. Production leaves it null;
     * regression tests use it to reproduce a final manifest save that does not become durable.
     */
    @Volatile
    internal var commitManifestForTest: ((AtomicFile, FileOutputStream) -> Unit)? = null

    fun create(now: Long, noteId: String? = null): RecordingSession {
        val session = RecordingSession(UUID.randomUUID().toString(), now, noteId = noteId)
        check(directory(session.id).mkdirs()) { "Cannot create recording directory" }
        save(session)
        return session
    }

    fun save(session: RecordingSession) {
        validate(session)
        val bytes = json.encodeToString(session).toByteArray(Charsets.UTF_8)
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
        if (session.phase == RecordingPhase.Completed ||
            (session.phase == RecordingPhase.Interrupted && session.problem != RecordingProblem.Storage)
        ) {
            clearFinalSaveFailure(session.id)
        }
    }

    /**
     * Persist a final-save failure next to the recording so a fresh store can still
     * recover the same session as Interrupted + Storage after the manifest replacement
     * was lost. The marker is removed only after a later terminal save succeeds.
     */
    internal fun markFinalSaveFailure(id: String, problem: RecordingProblem) {
        val marker = finalSaveFailureMarker(id)
        val bytes = problem.name.toByteArray(Charsets.UTF_8)
        FileOutputStream(marker, false).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        val committed = runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull()
        if (committed != problem.name) {
            throw IOException("Recording final-save failure marker was not committed")
        }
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
        val problem = when {
            damaged -> RecordingProblem.Damaged
            session.active -> RecordingProblem.ProcessEnded
            else -> session.problem
        }
        val repaired = session.copy(
            chunks = (found + missing).sortedWith(compareBy({ it.segment }, { it.index })),
            currentSegment = maxOf(session.currentSegment, found.maxOfOrNull { it.segment } ?: 1),
            phase = if (session.active || damaged) RecordingPhase.Interrupted else session.phase,
            problem = problem
        )
        if (repaired != session) save(repaired)
        return RecordingArchive(session.id, repaired, damaged)
    }

    private fun directory(id: String): File {
        require(validId(id)) { "Invalid recording identity" }
        return File(root, id)
    }

    private fun finalSaveFailureMarker(id: String): File =
        File(directory(id), FINAL_SAVE_FAILURE_MARKER)

    private fun finalSaveFailure(id: String): RecordingProblem? {
        val marker = finalSaveFailureMarker(id)
        if (!marker.isFile) return null
        val name = runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull()
        return name?.let { runCatching { RecordingProblem.valueOf(it) }.getOrNull() }
            ?: RecordingProblem.Storage
    }

    private fun clearFinalSaveFailure(id: String) {
        runCatching { finalSaveFailureMarker(id).delete() }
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
        private val CHUNK_NAME = Regex("s([0-9]{4,})-c([0-9]{6,})\\.wav")
        private fun validId(id: String): Boolean = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    }
}
