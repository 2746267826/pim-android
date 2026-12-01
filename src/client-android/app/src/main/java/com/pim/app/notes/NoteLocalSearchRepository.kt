package com.pim.app.notes

import android.content.Context
import com.pim.core.network.BoundUploadSession
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

private val NoteUploadJob.binding: BoundUploadSession
    get() = BoundUploadSession(serverIdentity, ownerId)

/**
 * Reads the body cache that can be proven to belong to one owner/server.
 *
 * The proof comes from either the explicit marker written for a restored/created note or
 * from exactly one distinct upload-job binding for that note. A bare `notes/<id>/note.json`
 * is never enough: note ids are local filenames and do not carry owner/server information.
 */
@Singleton
class NoteLocalSearchRepository internal constructor(
    private val root: File,
    private val bindings: NoteSearchBindingStore,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        bindings: NoteSearchBindingStore,
    ) : this(context.noBackupFilesDir, bindings)

    private val notes = NoteFileStore(File(root, "notes"))
    private val uploads = NoteUploadStore.at(root)
    private val materials = NoteMaterialStore.at(root)

    suspend fun entries(
        binding: BoundUploadSession,
        current: Map<String, NoteDocument> = emptyMap(),
    ): List<LocalNoteSearchEntry> = withContext(Dispatchers.IO) {
        entriesNow(binding, current)
    }

    internal fun entriesNow(
        binding: BoundUploadSession,
        current: Map<String, NoteDocument> = emptyMap(),
    ): List<LocalNoteSearchEntry> = synchronized(lock) {
        val jobs = runCatching { uploads.load().jobs }.getOrDefault(emptyList())
        val jobsByNote = jobs.groupBy { it.noteId }
        val diskEntries = runCatching { notes.entries() }.getOrDefault(emptyList())
        val noteIds = LinkedHashSet<String>()
        noteIds += current.keys
        noteIds += jobsByNote.keys
        noteIds += diskEntries.map { it.id }
        noteIds += bindings.noteIds()
        noteIds.asSequence()
            .mapNotNull { noteId ->
                entryFor(noteId, binding, current, jobsByNote[noteId].orEmpty())
            }
            .sortedWith(
                compareByDescending<LocalNoteSearchEntry> {
                    it.effectiveEditedAtMillis ?: Long.MIN_VALUE
                }.thenBy { it.noteId },
            )
            .toList()
    }

    private fun entryFor(
        noteId: String,
        binding: BoundUploadSession,
        current: Map<String, NoteDocument>,
        jobs: List<NoteUploadJob>,
    ): LocalNoteSearchEntry? {
        if (!validNoteId(noteId)) return null
        val markerExists = bindings.hasMarker(noteId)
        val marker = if (markerExists) bindings.readRecord(noteId) else null
        val provenBinding = if (markerExists) {
            val markerBinding = marker?.binding ?: return null
            if (markerBinding != binding) return null
            // Contradictory proofs cannot establish one owner; do not guess which is current.
            if (jobs.any { it.binding != binding }) return null
            binding
        } else {
            val candidates = jobs.map { it.binding }.distinct()
            if (candidates.size != 1 || candidates.single() != binding) return null
            binding
        }
        val boundJobs = jobs.filter { it.binding == provenBinding }
        val local = current[noteId] ?: runCatching { notes.read(noteId) }.getOrNull()
        val snapshot = boundJobs.sortedByDescending { it.revision }
            .asSequence()
            .mapNotNull { job -> runCatching { materials.read(job.versionId).document }.getOrNull() }
            .firstOrNull()
        val document = listOfNotNull(local, snapshot).maxByOrNull { it.revision } ?: return null
        return LocalNoteSearchEntry(
            noteId = noteId,
            title = document.title,
            blocks = markdownBlocks(document),
            createdAtMillis = document.createdAtMillis,
            lastEditedAtMillis = document.lastEditedAtMillis
                ?: (document.source["updatedAtMillis"] as? JsonPrimitive)?.longOrNull,
            pendingSync = pendingSync(document, boundJobs, marker),
            binding = provenBinding,
        )
    }

    private fun pendingSync(
        document: NoteDocument,
        jobs: List<NoteUploadJob>,
        marker: LocalNoteBinding?,
    ): Boolean {
        val latestUnconfirmed = jobs.asSequence()
            .filter { it.phase in UnconfirmedPhases }
            .maxOfOrNull { it.revision }
        if (latestUnconfirmed != null && latestUnconfirmed >= document.revision) return true
        val confirmedRevision = listOfNotNull(
            marker?.syncedRevision,
            jobs.asSequence().filter { it.phase in ConfirmedPhases }.maxOfOrNull { it.revision },
        ).maxOrNull() ?: return true
        return document.revision > confirmedRevision
    }

    private fun markdownBlocks(document: NoteDocument): List<LocalNoteSearchBlock> {
        var index = 0
        return document.blocks.mapNotNull { block ->
            if (block.string("kind") != "markdown") {
                null
            } else {
                index += 1
                LocalNoteSearchBlock(index, block.string("text"))
            }
        }
    }

    private companion object {
        val lock = Any()
        // A conflict is not "syncing": A04-07 owns that state. It still counts as a known
        // server-side revision so an unchanged conflicted copy is not mislabelled as pending.
        val ConfirmedPhases = setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict)
        val UnconfirmedPhases = setOf(
            NoteUploadPhase.Queued,
            NoteUploadPhase.Uploading,
            NoteUploadPhase.WaitingForNetwork,
            NoteUploadPhase.Paused,
            NoteUploadPhase.NeedsLogin,
            NoteUploadPhase.Failed,
        )
    }
}
