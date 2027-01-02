package com.pim.app.notes

import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingSession
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
enum class NoteMaterialCleanupStatus { Pending, Blocked, Failed, Completed }

@Serializable
enum class NoteMaterialCleanupStage { Authorization, Inspection, Deleting, Completed }

@Serializable
data class NoteMaterialCleanupRecord(
    val noteId: String,
    val versionId: String,
    val path: String,
    val sha256: String,
    val sizeBytes: Long,
    val receipt: String? = null,
    val serverVersionId: String? = null,
    val serverCurrentVersionId: String? = null,
    val sharedReferenceStatus: String? = null,
    val status: NoteMaterialCleanupStatus = NoteMaterialCleanupStatus.Pending,
    val stage: NoteMaterialCleanupStage = NoteMaterialCleanupStage.Authorization,
    val reason: String? = null,
    val error: String? = null,
    val lastAttemptAtMillis: Long? = null,
    val releasedBytes: Long = 0,
)

@Serializable
data class NoteMaterialCleanupLedger(val records: List<NoteMaterialCleanupRecord> = emptyList())

enum class NoteMaterialCleanupAuthorization { Authorized, Blocked }

private const val VERSION_METADATA_CLEANUP_FAILURE_REASON =
    "已保存材料的信息删除失败，笔记身份仍保留，可重试"

internal fun shouldScheduleNoteMaterialCleanup(
    job: NoteUploadJob,
    ledger: NoteMaterialCleanupStore,
): Boolean = job.phase in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict) &&
    !ledger.isCompleted(job.versionId)

internal fun cleanupAuthorization(job: NoteUploadJob): NoteMaterialCleanupAuthorization {
    val receipt = job.serverUpload?.phase
    return if (job.phase in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict) &&
        receipt in setOf("Uploaded", "Conflict")
    ) NoteMaterialCleanupAuthorization.Authorized else NoteMaterialCleanupAuthorization.Blocked
}

internal fun cleanupReceiptMatchesMaterial(
    job: NoteUploadJob,
    snapshot: NoteUploadSnapshot,
    file: NoteMaterialFile,
): Boolean {
    if (cleanupAuthorization(job) != NoteMaterialCleanupAuthorization.Authorized ||
        job.versionId != snapshot.versionId || job.noteId != snapshot.noteId ||
        job.revision != snapshot.revision || job.totalBytes != snapshot.sizeBytes ||
        job.inputSha256 != materialDigest(snapshot.inputJson) ||
        job.manifestSha256 != materialDigest(snapshot.manifestJson)
    ) return false

    val receipt = job.serverUpload ?: return false
    if (receipt.versionId != snapshot.versionId || receipt.noteId != snapshot.noteId ||
        receipt.baseVersionId != job.baseVersionId || receipt.files.size != snapshot.files.size
    ) return false

    val index = snapshot.files.indexOfFirst { it.path == file.path }
    if (index < 0 || snapshot.files[index] != file) return false
    val received = receipt.files.singleOrNull { it.index == index } ?: return false
    return received.index == index && received.path == file.path && received.kind == file.kind.name &&
        received.sha256 == file.sha256 && received.sizeBytes == file.sizeBytes
}

internal fun cleanupAuthorizationReason(job: NoteUploadJob): String = when {
    job.serverUpload?.phase !in setOf("Uploaded", "Conflict") ->
        "服务器回执未确认整版材料，原件保留；当前上传阶段为 " + job.phase.name +
            "，只有完整上传回执可以清理"
    job.phase !in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict) ->
        "完整服务器回执已保存，但本机上传阶段为 " + job.phase.name + "，原件保留"
    else -> ""
}

internal fun cleanupRetryReason(error: Throwable): String =
    error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName

internal fun sharedBlobProtection(hash: String, referencedHashes: Set<String>): String? =
    if (hash in referencedHashes) "共享材料仍被其他本机版本引用" else null

/** Short-lived process use pins. Every caller releases its pin through AutoCloseable. */
internal object NoteMaterialUseRegistry {
    private val lock = Any()
    private val uses = mutableMapOf<String, MutableMap<String, Int>>()
    private val activeNotes = mutableMapOf<String, Int>()

    fun pin(versionId: String, path: String): AutoCloseable = synchronized(lock) {
        val paths = uses.getOrPut(versionId) { mutableMapOf() }
        paths[path] = (paths[path] ?: 0) + 1
        AutoCloseable {
            synchronized(lock) {
                val current = uses[versionId] ?: return@synchronized
                val count = (current[path] ?: 1) - 1
                if (count <= 0) current.remove(path) else current[path] = count
                if (current.isEmpty()) uses.remove(versionId)
            }
        }
    }

    fun pinRecording(recordingId: String): AutoCloseable = pin("recording:$recordingId", "*")

    fun pinNote(noteId: String): AutoCloseable = synchronized(lock) {
        activeNotes[noteId] = (activeNotes[noteId] ?: 0) + 1
        AutoCloseable {
            synchronized(lock) {
                val count = (activeNotes[noteId] ?: 1) - 1
                if (count <= 0) activeNotes.remove(noteId) else activeNotes[noteId] = count
            }
        }
    }

    fun noteReason(noteId: String): String? = synchronized(lock) {
        if ((activeNotes[noteId] ?: 0) > 0) "笔记正在查看或编辑，材料清理延后" else null
    }

    fun activeNoteUseReason(): String? = synchronized(lock) {
        if (activeNotes.isNotEmpty()) "笔记正在查看或编辑，图片缓存清理延后" else null
    }

    fun reason(versionId: String, path: String): String? = synchronized(lock) {
        if (hasMaterialUseLocked(versionId, path)) {
            "材料正在导出、播放或预览，清理延后"
        } else null
    }

    /** Serializes the last pin check with deletion so a new reader cannot race into the gap. */
    fun <T> withNoMaterialUse(noteId: String, versionId: String, path: String, action: () -> T): T? =
        synchronized(lock) {
            if ((activeNotes[noteId] ?: 0) > 0 || hasMaterialUseLocked(versionId, path)) null
            else action()
        }

    /** Keeps an active photo reader from starting between the pin check and cache removal. */
    fun <T> withNoActiveNoteUse(action: () -> T): T? = synchronized(lock) {
        if (activeNotes.isNotEmpty()) null else action()
    }

    private fun hasMaterialUseLocked(versionId: String, path: String): Boolean {
        val recordingId = path.removePrefix("recordings/").substringBefore('/')
        return (uses[versionId]?.get(path) ?: 0) > 0 ||
            (uses[versionId]?.get("*") ?: 0) > 0 ||
            (uses["recording:$recordingId"]?.get("*") ?: 0) > 0
    }
}

class NoteMaterialCleanupStore(private val root: File) {
    private val ledgerFile get() = File(root, "ledger.json")

    fun load(): NoteMaterialCleanupLedger = synchronized(ledgerLock) {
        if (!ledgerFile.isFile) NoteMaterialCleanupLedger()
        else NoteJson.decodeFromString(readMaterialFile(ledgerFile))
    }

    fun replace(ledger: NoteMaterialCleanupLedger) = synchronized(ledgerLock) {
        if (!root.isDirectory) check(root.mkdirs()) { "Cannot create cleanup ledger directory" }
        writeMaterialFile(ledgerFile) {
            it.write(NoteJson.encodeToString(ledger).toByteArray(Charsets.UTF_8))
        }
    }

    fun upsert(record: NoteMaterialCleanupRecord) = synchronized(ledgerLock) {
        val old = load()
        replace(NoteMaterialCleanupLedger(old.records.filterNot {
            it.versionId == record.versionId && it.path == record.path && it.sha256 == record.sha256
        } + record))
    }

    fun replaceVersion(versionId: String, records: List<NoteMaterialCleanupRecord>) = synchronized(ledgerLock) {
        require(records.all { it.versionId == versionId })
        val current = load().records.filterNot { it.versionId == versionId }
        replace(NoteMaterialCleanupLedger(current + records))
    }

    fun isCompleted(versionId: String): Boolean = synchronized(ledgerLock) {
        val records = load().records.filter { it.versionId == versionId }
        records.isNotEmpty() && records.all { it.status == NoteMaterialCleanupStatus.Completed }
    }

    companion object {
        private val ledgerLock = Any()

        fun at(noBackupDirectory: File) =
            NoteMaterialCleanupStore(File(noBackupDirectory, "note-material-cleanup"))
    }
}

data class NoteMaterialCleanupRun(
    val records: List<NoteMaterialCleanupRecord>,
    val retryable: Boolean,
)

/**
 * File-level cleanup. It never deletes a blob while another material manifest references it,
 * and it keeps the durable upload job, note index, binding and version identity untouched.
 */
class NoteMaterialCleanupCoordinator(
    private val jobs: NoteUploadStore,
    private val materials: NoteMaterialStore,
    private val ledger: NoteMaterialCleanupStore,
    private val recordingStates: () -> List<RecordingSession> = { emptyList() },
    private val recordingStateKnown: () -> Boolean = { true },
    private val unavailableRecordingIds: () -> Set<String> = { emptySet() },
    private val missingRecordingManifestIds: () -> Set<String> = { emptySet() },
    private val protectedReason: (String, String) -> String? = NoteMaterialUseRegistry::reason,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    fun register(versionId: String): List<NoteMaterialCleanupRecord> {
        val versionJobs = jobsForVersion(versionId)
        val authorizedJob = versionJobs.firstOrNull {
            cleanupAuthorization(it) == NoteMaterialCleanupAuthorization.Authorized
        } ?: versionJobs.first()
        val input = materials.read(versionId)
        val snapshot = materials.uploadSnapshot(versionId)
        val files = snapshot.files
        val authorized = versionJobs.all {
            cleanupAuthorization(it) == NoteMaterialCleanupAuthorization.Authorized
        }
        val blockedJob = versionJobs.firstOrNull {
            cleanupAuthorization(it) == NoteMaterialCleanupAuthorization.Blocked
        }
        val records = files.map { file ->
            val receiptMatches = authorized && versionJobs.all {
                cleanupReceiptMatchesMaterial(it, snapshot, file)
            }
            NoteMaterialCleanupRecord(
                noteId = input.document.id,
                versionId = versionId,
                path = file.path,
                sha256 = file.sha256,
                sizeBytes = file.sizeBytes,
                receipt = authorizedJob.serverUpload?.phase,
                serverVersionId = authorizedJob.serverUpload?.versionId,
                serverCurrentVersionId = authorizedJob.serverUpload?.currentVersionId,
                status = when {
                    !authorized -> NoteMaterialCleanupStatus.Blocked
                    receiptMatches -> NoteMaterialCleanupStatus.Pending
                    else -> NoteMaterialCleanupStatus.Failed
                },
                stage = if (authorized) NoteMaterialCleanupStage.Inspection else NoteMaterialCleanupStage.Authorization,
                reason = when {
                    blockedJob != null -> cleanupAuthorizationReason(blockedJob).takeIf(String::isNotEmpty)
                    !receiptMatches -> "服务器完整回执与此材料的版本、路径、SHA-256 或大小不一致，原件保留"
                    else -> null
                },
                error = if (authorized && !receiptMatches) "Complete receipt material identity mismatch" else null,
                lastAttemptAtMillis = nowMillis(),
            )
        }
        ledger.replaceVersion(versionId, records)
        return records
    }

    fun run(
        versionId: String,
        targetPath: String? = null,
        targetSha256: String? = null,
    ): NoteMaterialCleanupRun {
        require((targetPath == null) == (targetSha256 == null)) {
            "A targeted cleanup requires both material path and SHA-256"
        }
        val existing = ledger.load().records.filter { it.versionId == versionId }
        if (existing.isNotEmpty() && existing.all(::canRetryVersionMetadataCleanup)) {
            val retryable = !deleteCompletedVersionMetadata(versionId, existing)
            return NoteMaterialCleanupRun(
                ledger.load().records.filter { it.versionId == versionId },
                retryable = retryable,
            )
        }
        val versionJobs = jobsForVersion(versionId)
        val blockedJob = versionJobs.firstOrNull {
            cleanupAuthorization(it) == NoteMaterialCleanupAuthorization.Blocked
        }
        val job = versionJobs.firstOrNull {
            cleanupAuthorization(it) == NoteMaterialCleanupAuthorization.Authorized
        } ?: versionJobs.first()
        if (blockedJob != null) {
            val registered = ledger.load().records.filter { it.versionId == versionId }
                .ifEmpty { register(versionId) }
            val selected = registered.filter {
                targetPath == null || (it.path == targetPath && it.sha256 == targetSha256)
            }
            require(selected.isNotEmpty()) { "The requested cleanup material is not in the ledger" }
            val updated = selected.map {
                it.copy(
                    status = NoteMaterialCleanupStatus.Blocked,
                    stage = NoteMaterialCleanupStage.Authorization,
                    receipt = blockedJob.serverUpload?.phase,
                    reason = cleanupAuthorizationReason(blockedJob),
                    lastAttemptAtMillis = nowMillis(),
                )
            }
            updated.forEach(ledger::upsert)
            return NoteMaterialCleanupRun(updated, retryable = false)
        }

        val registered = existing.ifEmpty { register(versionId) }
        val records = registered.filter {
            targetPath == null || (it.path == targetPath && it.sha256 == targetSha256)
        }
        require(records.isNotEmpty()) { "The requested cleanup material is not in the ledger" }
        val input = materials.read(versionId)
        val snapshot = materials.uploadSnapshot(versionId)
        val pinnedFiles = materials.cleanupPinnedFiles(input).associateBy { it.path }
        val identityMismatches = records.filter { record ->
            if (record.status == NoteMaterialCleanupStatus.Completed) return@filter false
            val pinned = pinnedFiles[record.path]
            pinned == null || pinned.sha256 != record.sha256 || pinned.sizeBytes != record.sizeBytes
        }
        val protectedByIdentityMismatch = identityMismatches.flatMap { record ->
            listOfNotNull(record.sha256, pinnedFiles[record.path]?.sha256)
        }.toSet()
        val protectedHashes = materials.referencedBlobHashes(versionId)

        val currentNoteMatches = try {
            materials.currentNoteMaterialMatches(input)
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            val reason = (error as? NoteMaterialIdentityMismatchException)?.message
                ?: "本机笔记当前版本无法安全读取，原件保留，可重试"
            val updated = protectPendingRecords(
                records = records,
                status = NoteMaterialCleanupStatus.Failed,
                reason = reason,
                error = cleanupRetryReason(error),
            )
            return NoteMaterialCleanupRun(updated, retryable = true)
        }
        if (!currentNoteMatches) {
            val updated = protectPendingRecords(
                records = records,
                status = NoteMaterialCleanupStatus.Failed,
                reason = "本机笔记已产生新版本，之前保存的材料会保留。请先上传当前版本后再试",
                error = "本机笔记已产生新版本，之前保存的材料会保留",
            )
            return NoteMaterialCleanupRun(updated, retryable = true)
        }

        val knownRecordingState = recordingStateKnown()
        val unavailableRecordings = unavailableRecordingIds()
        val missingRecordingManifests = missingRecordingManifestIds()
        val unsafeRecordings = recordingStates().filterNot(::recordingCanBeCleaned).map { it.id }.toSet()
        var retryable = false
        records.filter { it.status != NoteMaterialCleanupStatus.Completed }.forEach { record ->
            val attemptedAt = nowMillis()
            val isRecordingMaterial = record.path.startsWith("recordings/")
            val recordingId = if (isRecordingMaterial) record.path.removePrefix("recordings/").substringBefore('/') else ""
            val recording = input.recordings.firstOrNull { it.id == recordingId }
            val pinned = pinnedFiles[record.path]
            // A prior receipt-authorized attempt may have removed the manifest before its ledger
            // update. The frozen sealed session remains usable only because each retry still
            // checks the exact pinned material path and identity before deleting anything.
            val frozenRecording = recording?.takeIf(::recordingCanBeCleaned)
            val identityMismatch = record in identityMismatches
            val receiptMaterialMismatch = pinned?.let { pinnedFile ->
                versionJobs.any { !cleanupReceiptMatchesMaterial(it, snapshot, pinnedFile) }
            } ?: true
            val identityConflict = !identityMismatch && pinned != null &&
                pinned.sha256 in protectedByIdentityMismatch
            val protection = when {
                identityMismatch -> "清理台账与固定材料身份不一致，原件保留"
                receiptMaterialMismatch -> "服务器完整回执与此材料的版本、路径、SHA-256 或大小不一致，原件保留"
                identityConflict -> "清理台账存在身份冲突，相关材料保留"
                else -> NoteMaterialUseRegistry.noteReason(input.document.id)
                    ?: protectedReason(versionId, record.path)
            }
                ?: if (isRecordingMaterial && !knownRecordingState) {
                    "该录音清单无法读取或状态未知，录音原件保留"
                } else if (isRecordingMaterial &&
                    recordingId in unavailableRecordings &&
                    (frozenRecording == null || recordingId !in missingRecordingManifests)
                ) {
                    "该录音清单无法读取或状态未知，录音原件保留"
                } else null
                ?: recording?.takeIf { it.id in unsafeRecordings }
                    ?.let { "录音仍在进行或尚未安全封口，原件保留" }
                ?: sharedBlobProtection(record.sha256, protectedHashes)
            if (protection != null) {
                ledger.upsert(record.copy(
                    status = if (identityMismatch || receiptMaterialMismatch) NoteMaterialCleanupStatus.Failed
                        else NoteMaterialCleanupStatus.Blocked,
                    stage = NoteMaterialCleanupStage.Inspection,
                    reason = protection,
                    error = if (receiptMaterialMismatch) "Complete receipt material identity mismatch" else null,
                    lastAttemptAtMillis = attemptedAt,
                ))
                retryable = true
                return@forEach
            }
            var releasedDuringAttempt = 0L
            try {
                val released = NoteMaterialUseRegistry.withNoMaterialUse(
                    noteId = input.document.id,
                    versionId = versionId,
                    path = record.path,
                ) {
                    materials.deleteLocalMaterialIfUnreferenced(
                        versionId = versionId,
                        input = input,
                        file = record.toMaterialFile(),
                        serverVersionId = job.serverUpload?.currentVersionId ?: job.serverUpload?.versionId,
                    )
                }
                if (released == null) {
                    val reason = NoteMaterialUseRegistry.noteReason(input.document.id)
                        ?: protectedReason(versionId, record.path)
                        ?: "材料正在使用，清理延后"
                    ledger.upsert(record.copy(
                        status = NoteMaterialCleanupStatus.Blocked,
                        stage = NoteMaterialCleanupStage.Inspection,
                        reason = reason,
                        lastAttemptAtMillis = attemptedAt,
                    ))
                    retryable = true
                    return@forEach
                }
                releasedDuringAttempt = released
                ledger.upsert(record.copy(
                    status = NoteMaterialCleanupStatus.Completed,
                    stage = NoteMaterialCleanupStage.Completed,
                    reason = null,
                    error = null,
                    lastAttemptAtMillis = attemptedAt,
                    releasedBytes = record.releasedBytes + released,
                ))
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                val deletionFailure = error as? NoteMaterialDeletionException
                val failure = deletionFailure?.cause ?: error
                val isShared = failure.message == "共享材料仍被其他本机版本引用"
                val isIdentityMismatch = failure is NoteMaterialIdentityMismatchException
                ledger.upsert(record.copy(
                    status = if (isShared) NoteMaterialCleanupStatus.Blocked else NoteMaterialCleanupStatus.Failed,
                    stage = if (isShared || isIdentityMismatch) NoteMaterialCleanupStage.Inspection else NoteMaterialCleanupStage.Deleting,
                    reason = if (isShared || isIdentityMismatch) failure.message else "本机删除失败，原件保留，可重试",
                    error = if (isShared) null else cleanupRetryReason(failure),
                    lastAttemptAtMillis = attemptedAt,
                    releasedBytes = record.releasedBytes +
                        (deletionFailure?.releasedBytes ?: releasedDuringAttempt),
                ))
                retryable = true
            }
        }
        val latest = ledger.load().records.filter { it.versionId == versionId }
        if (latest.isNotEmpty() && latest.all { it.status == NoteMaterialCleanupStatus.Completed }) {
            if (!deleteCompletedVersionMetadata(versionId, latest)) retryable = true
        }
        return NoteMaterialCleanupRun(ledger.load().records.filter { it.versionId == versionId }, retryable)
    }

    private fun deleteCompletedVersionMetadata(
        versionId: String,
        records: List<NoteMaterialCleanupRecord>,
    ): Boolean = try {
        val noteId = records.firstOrNull()?.noteId
            ?: throw IllegalStateException("Cleanup metadata has no note identity")
        require(records.all { it.noteId == noteId }) { "Cleanup metadata note identity changed" }
        val versionJobs = jobsForVersion(versionId)
        require(versionJobs.all {
            it.noteId == noteId && cleanupAuthorization(it) == NoteMaterialCleanupAuthorization.Authorized
        }) { "Complete upload receipt no longer matches cleanup metadata" }
        val latestJob = versionJobs.maxBy { it.createdAtMillis }
        val serverVersionId = latestJob.serverUpload?.currentVersionId
            ?: latestJob.serverUpload?.versionId
            ?: throw IllegalStateException("Complete upload receipt has no server version identity")
        val metadataReleasedBytes = materials.deleteVersionMetadata(versionId, noteId, serverVersionId)
        val latestRecords = runCatching { ledger.load().records.filter { it.versionId == versionId } }
            .getOrDefault(records)
        val accountingPath = latestRecords.firstOrNull { it.path == "note.json" }?.path
            ?: latestRecords.firstOrNull()?.path
        latestRecords.forEach { record ->
            val extraReleasedBytes = if (record.path == accountingPath) metadataReleasedBytes else 0L
            ledger.upsert(record.copy(
                status = NoteMaterialCleanupStatus.Completed,
                stage = NoteMaterialCleanupStage.Completed,
                reason = null,
                error = null,
                lastAttemptAtMillis = nowMillis(),
                releasedBytes = record.releasedBytes + extraReleasedBytes,
            ))
        }
        true
    } catch (error: Exception) {
        val deletionFailure = error as? NoteMaterialDeletionException
        val cause = deletionFailure?.cause as? Exception ?: error
        val latestRecords = runCatching { ledger.load().records.filter { it.versionId == versionId } }
            .getOrDefault(records)
        val accountingPath = latestRecords.firstOrNull { it.path == "note.json" }?.path
            ?: latestRecords.firstOrNull()?.path
        latestRecords.map { record ->
            val extraReleasedBytes = if (record.path == accountingPath) {
                deletionFailure?.releasedBytes ?: 0L
            } else {
                0L
            }
            record.copy(
                status = NoteMaterialCleanupStatus.Failed,
                stage = NoteMaterialCleanupStage.Deleting,
                reason = VERSION_METADATA_CLEANUP_FAILURE_REASON,
                error = cleanupRetryReason(cause),
                lastAttemptAtMillis = nowMillis(),
                releasedBytes = record.releasedBytes + extraReleasedBytes,
            )
        }.forEach(ledger::upsert)
        false
    }

    private fun canRetryVersionMetadataCleanup(record: NoteMaterialCleanupRecord): Boolean =
        record.status == NoteMaterialCleanupStatus.Completed ||
            (record.status == NoteMaterialCleanupStatus.Failed &&
                record.stage == NoteMaterialCleanupStage.Deleting &&
                record.reason == VERSION_METADATA_CLEANUP_FAILURE_REASON)

    private fun jobsForVersion(versionId: String): List<NoteUploadJob> =
        jobs.jobs().filter { it.versionId == versionId }.also { matching ->
            require(matching.isNotEmpty()) { "No upload job exists for material version $versionId" }
        }

    private fun protectPendingRecords(
        records: List<NoteMaterialCleanupRecord>,
        status: NoteMaterialCleanupStatus,
        reason: String,
        error: String?,
    ): List<NoteMaterialCleanupRecord> = records.map { record ->
        if (record.status == NoteMaterialCleanupStatus.Completed) {
            record
        } else {
            record.copy(
                status = status,
                stage = NoteMaterialCleanupStage.Inspection,
                reason = reason,
                error = error,
                lastAttemptAtMillis = nowMillis(),
            ).also(ledger::upsert)
        }
    }

}

internal fun recordingCanBeCleaned(session: RecordingSession): Boolean = session.materializable

private fun NoteMaterialCleanupRecord.toMaterialFile(): NoteMaterialFile = NoteMaterialFile(
    path = path,
    kind = when {
        path == "note.json" -> NoteMaterialKind.Document
        path == "document.md" -> NoteMaterialKind.Markdown
        path.startsWith("assets/") -> NoteMaterialKind.Photo
        path.endsWith("/manifest.json") -> NoteMaterialKind.RecordingManifest
        else -> NoteMaterialKind.AudioChunk
    },
    sha256 = sha256,
    sizeBytes = sizeBytes,
)

class NoteMaterialCleanupWorker(
    context: android.content.Context,
    parameters: androidx.work.WorkerParameters,
) : androidx.work.CoroutineWorker(context, parameters) {
    override suspend fun doWork(): androidx.work.ListenableWorker.Result =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val versionId = inputData.getString(VERSION_ID)?.takeIf(::validNoteId)
                ?: return@withContext androidx.work.ListenableWorker.Result.failure()
            val noBackup = applicationContext.noBackupFilesDir
            try {
                if (!inputData.getBoolean(FORCE, false) &&
                    !applicationContext.getSharedPreferences("note-storage-settings", android.content.Context.MODE_PRIVATE)
                        .getBoolean("note_material_auto_cleanup", true)) {
                    return@withContext androidx.work.ListenableWorker.Result.success()
                }
                val cleanupStore = NoteMaterialCleanupStore.at(noBackup)
                if (cleanupStore.isCompleted(versionId)) {
                    return@withContext androidx.work.ListenableWorker.Result.success()
                }
                val recordingScan = RecordingFileStore(File(noBackup, "recordings"))
                    .archiveScan(recover = false)
                val recordings = recordingScan.archives.mapNotNull { it.session }
                val unavailableRecordingIds = recordingScan.archives.filter { it.unavailable }.map { it.id }.toSet()
                val missingRecordingManifestIds = recordingScan.archives
                    .filter { it.unavailable && it.manifestMissing }.map { it.id }.toSet()
                val run = NoteMaterialCleanupCoordinator(
                    NoteUploadStore.at(noBackup),
                    NoteMaterialStore.at(noBackup),
                    cleanupStore,
                    recordingStates = { recordings },
                    recordingStateKnown = { recordingScan.retainIds != null },
                    unavailableRecordingIds = { unavailableRecordingIds },
                    missingRecordingManifestIds = { missingRecordingManifestIds },
                    protectedReason = { id, path ->
                        NoteMaterialUseRegistry.reason(id, path)
                    },
                ).run(
                    versionId = versionId,
                    targetPath = inputData.getString(TARGET_PATH),
                    targetSha256 = inputData.getString(TARGET_SHA256),
                )
                if (run.retryable) androidx.work.ListenableWorker.Result.retry()
                else androidx.work.ListenableWorker.Result.success()
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                recordCleanupFailure(noBackup, versionId, error)
                androidx.work.ListenableWorker.Result.retry()
            }
        }

    private fun recordCleanupFailure(noBackup: File, versionId: String, error: Exception) {
        val ledgerWrite = runCatching {
            val cleanupStore = NoteMaterialCleanupStore.at(noBackup)
            val current = cleanupStore.load().records
            val existing = current.filter { it.versionId == versionId }
            val job = NoteUploadStore.at(noBackup).jobs().firstOrNull {
                it.versionId == versionId && cleanupAuthorization(it) == NoteMaterialCleanupAuthorization.Authorized
            }
            val now = System.currentTimeMillis()
            val updated = if (existing.isNotEmpty()) {
                existing.map { record ->
                    if (record.status == NoteMaterialCleanupStatus.Completed) record else record.copy(
                        status = NoteMaterialCleanupStatus.Failed,
                        stage = NoteMaterialCleanupStage.Inspection,
                        reason = "清理检查失败，材料原件保留，可重试",
                        error = cleanupRetryReason(error),
                        lastAttemptAtMillis = now,
                    )
                }
            } else {
                val authorizedJob = job ?: return@runCatching
                val receipt = authorizedJob.serverUpload ?: return@runCatching
                val serverVersionId = receipt.versionId
                receipt.files.map { file ->
                    NoteMaterialCleanupRecord(
                        noteId = authorizedJob.noteId,
                        versionId = versionId,
                        path = file.path,
                        sha256 = file.sha256,
                        sizeBytes = file.sizeBytes,
                        receipt = receipt.phase,
                        serverVersionId = serverVersionId,
                        serverCurrentVersionId = receipt.currentVersionId,
                        status = NoteMaterialCleanupStatus.Failed,
                        stage = NoteMaterialCleanupStage.Inspection,
                        reason = "固定材料清单无法核对，材料原件保留，可重试",
                        error = cleanupRetryReason(error),
                        lastAttemptAtMillis = now,
                    )
                }
            }
            cleanupStore.replace(NoteMaterialCleanupLedger(current.filterNot { it.versionId == versionId } + updated))
        }
        ledgerWrite.exceptionOrNull()?.let { ledgerError ->
            android.util.Log.e(
                "NoteMaterialCleanup",
                "Could not persist cleanup failure details; local materials remain protected",
                ledgerError,
            )
        }
    }

    companion object {
        const val VERSION_ID = "note_material_cleanup_version_id"
        const val FORCE = "note_material_cleanup_force"
        const val TARGET_PATH = "note_material_cleanup_target_path"
        const val TARGET_SHA256 = "note_material_cleanup_target_sha256"
        const val TAG = "note-material-cleanup"
    }
}

internal fun enqueueNoteMaterialCleanup(
    workManager: androidx.work.WorkManager,
    versionId: String,
    force: Boolean = false,
    targetPath: String? = null,
    targetSha256: String? = null,
    existingWorkPolicy: androidx.work.ExistingWorkPolicy = androidx.work.ExistingWorkPolicy.KEEP,
): Boolean = runCatching {
    require((targetPath == null) == (targetSha256 == null))
    require(targetPath == null || targetPath.isNotBlank())
    require(targetSha256 == null || validMaterialDigest(targetSha256))
    val workIdentity = if (targetPath == null) {
        versionId
    } else {
        materialDigest(versionId + "|" + targetPath + "|" + targetSha256)
    }
    val data = androidx.work.Data.Builder()
        .putString(NoteMaterialCleanupWorker.VERSION_ID, versionId)
        .putBoolean(NoteMaterialCleanupWorker.FORCE, force)
    targetPath?.let { data.putString(NoteMaterialCleanupWorker.TARGET_PATH, it) }
    targetSha256?.let { data.putString(NoteMaterialCleanupWorker.TARGET_SHA256, it) }
    workManager.enqueueUniqueWork(
        "note-material-cleanup-" + workIdentity,
        existingWorkPolicy,
        androidx.work.OneTimeWorkRequestBuilder<NoteMaterialCleanupWorker>()
            .setInputData(data.build())
            .addTag(NoteMaterialCleanupWorker.TAG)
            .build(),
    ).result.get()
    true
}.getOrDefault(false)
