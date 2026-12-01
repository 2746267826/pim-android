package com.pim.app.notes

import android.content.Context
import android.util.AtomicFile
import com.pim.core.network.BoundUploadSession
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

@Serializable
internal data class LocalNoteBindingRecord(
    val schemaVersion: Int = 1,
    val noteId: String,
    val serverIdentity: String,
    val ownerId: String,
    val syncedRevision: Long? = null,
    val syncedVersionId: String? = null,
)

data class LocalNoteBinding(
    val binding: BoundUploadSession,
    val syncedRevision: Long?,
    val syncedVersionId: String? = null,
)

/**
 * Durable owner/server marker for a local note copy. It stores only opaque identities and
 * the last known server revision, never note text, tokens, or upload receipts.
 *
 * A note body written by [NoteFileStore] alone has no owner/server field. This marker is
 * therefore the only way to prove that a restored cloud note belongs to one identity;
 * completed or pending upload jobs can alternatively prove the same for their frozen
 * snapshot. Callers must fail closed when neither source is unambiguous.
 */
@Singleton
class NoteSearchBindingStore internal constructor(private val root: File) {
    @Inject constructor(
        @ApplicationContext context: Context,
    ) : this(File(context.noBackupFilesDir, "note-search-bindings"))

    /** Distinguishes "never bound" from "a marker exists but cannot be trusted". */
    fun hasMarker(noteId: String): Boolean = synchronized(lock) {
        validNoteId(noteId) && path(noteId).exists()
    }

    fun readRecord(noteId: String): LocalNoteBinding? = synchronized(lock) {
        if (!validNoteId(noteId)) return@synchronized null
        val file = path(noteId)
        if (!file.isFile) return@synchronized null
        runCatching {
            val record = NoteJson.decodeFromString<LocalNoteBindingRecord>(
                AtomicFile(file).readFully().toString(Charsets.UTF_8),
            )
            require(record.schemaVersion == 1 && record.noteId == noteId)
            require(record.syncedRevision == null || record.syncedRevision >= 0)
            require(record.syncedVersionId == null || validNoteId(record.syncedVersionId))
            LocalNoteBinding(
                binding = BoundUploadSession(record.serverIdentity, record.ownerId),
                syncedRevision = record.syncedRevision,
                syncedVersionId = record.syncedVersionId,
            )
        }.getOrNull()
    }

    fun read(noteId: String): BoundUploadSession? = readRecord(noteId)?.binding

    fun noteIds(): Set<String> = synchronized(lock) {
        if (!root.isDirectory) return@synchronized emptySet()
        root.listFiles().orEmpty().asSequence()
            .filter { it.isFile && it.name.endsWith(".json") }
            .map { it.name.removeSuffix(".json") }
            .filter(::validNoteId)
            .toSet()
    }

    fun bind(
        noteId: String,
        binding: BoundUploadSession,
        syncedRevision: Long? = null,
        syncedVersionId: String? = null,
    ) = synchronized(lock) {
        require(validNoteId(noteId)) { "Invalid note identity" }
        require(syncedRevision == null || syncedRevision >= 0) { "Invalid synced revision" }
        require(syncedVersionId == null || (syncedRevision != null && validNoteId(syncedVersionId))) {
            "Invalid synced version identity"
        }
        val file = path(noteId)
        val existing = readRecord(noteId)
        if (existing != null) {
            if (existing.binding != binding) {
                throw IOException("本机同编号笔记已绑定到其他账号或服务器，未替换")
            }
            // A version identity names the exact server package now on disk. That package may
            // legitimately carry the same or a lower document revision than the previous local
            // copy, so the exact revision and version replace the old pair together.
            val nextRevision = if (syncedVersionId != null) {
                syncedRevision
            } else {
                maxRevision(existing.syncedRevision, syncedRevision)
            }
            val nextVersionId = when {
                syncedVersionId != null -> syncedVersionId
                syncedRevision != null && syncedRevision > (existing.syncedRevision ?: -1L) -> null
                else -> existing.syncedVersionId
            }
            if (nextRevision == existing.syncedRevision && nextVersionId == existing.syncedVersionId) {
                return@synchronized
            }
            write(noteId, binding, nextRevision, nextVersionId)
            return@synchronized
        }
        if (file.exists()) {
            throw IOException("本机搜索绑定记录损坏，未覆盖；请先导出或处理该本机副本")
        }
        write(noteId, binding, syncedRevision, syncedVersionId)
    }

    fun markSynced(
        noteId: String,
        binding: BoundUploadSession,
        revision: Long,
        versionId: String? = null,
    ) = bind(noteId, binding, revision, versionId)

    private fun write(
        noteId: String,
        binding: BoundUploadSession,
        syncedRevision: Long?,
        syncedVersionId: String?,
    ) {
        check(root.isDirectory || root.mkdirs()) { "Cannot create search binding directory" }
        val atomic = AtomicFile(path(noteId))
        val stream = atomic.startWrite()
        try {
            val record = LocalNoteBindingRecord(
                noteId = noteId,
                serverIdentity = binding.serverIdentity,
                ownerId = binding.ownerId,
                syncedRevision = syncedRevision,
                syncedVersionId = syncedVersionId,
            )
            stream.write(NoteJson.encodeToString(record).toByteArray(Charsets.UTF_8))
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
        val readBack = readRecord(noteId)
        require(readBack?.binding == binding && readBack?.syncedRevision == syncedRevision &&
            readBack?.syncedVersionId == syncedVersionId) {
            "Search binding was not confirmed on disk"
        }
    }

    private fun path(noteId: String): File {
        require(validNoteId(noteId))
        return File(root, "$noteId.json")
    }

    private companion object {
        val lock = Any()

        fun maxRevision(left: Long?, right: Long?): Long? = when {
            left == null -> right
            right == null -> left
            else -> maxOf(left, right)
        }
    }
}
