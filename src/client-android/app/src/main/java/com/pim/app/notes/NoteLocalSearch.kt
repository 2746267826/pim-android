package com.pim.app.notes

import com.pim.core.network.BoundUploadSession
import java.time.Instant

data class LocalNoteSearchBlock(
    /** One-based position among markdown blocks, matching the body field location shown to users. */
    val index: Int,
    val text: String,
)

/**
 * One note copy that is proven to belong to [binding]. It is built from the current local
 * body when available, otherwise from the newest readable frozen material snapshot.
 */
data class LocalNoteSearchEntry(
    val noteId: String,
    val title: String,
    val blocks: List<LocalNoteSearchBlock>,
    val createdAtMillis: Long?,
    val lastEditedAtMillis: Long?,
    val pendingSync: Boolean,
    val binding: BoundUploadSession,
) {
    val effectiveEditedAtMillis: Long? get() = lastEditedAtMillis ?: createdAtMillis
}

internal const val OFFLINE_SEARCH_BANNER = "已断网 · 仅搜索本机缓存"
internal const val SERVER_UNREACHABLE_SEARCH_BANNER = "无法连接服务器 · 仅搜索本机缓存"

internal val LocalSearchEditableFields = setOf("title", "body")

internal fun localNoteSearchTerms(query: String): List<String> = query.trim()
    .split(Regex("\\s+"))
    .filter { it.isNotEmpty() }
    .distinctBy { it.lowercase() }

internal fun localNoteSearchHit(
    entry: LocalNoteSearchEntry,
    query: String,
    match: NoteSearchMatch,
): NoteSearchHit? {
    val terms = localNoteSearchTerms(query)
    if (terms.isEmpty()) return null
    val titleMatches = terms.filter { entry.title.contains(it, ignoreCase = true) }
    val blockMatches = entry.blocks.mapNotNull { block ->
        val matched = terms.filter { block.text.contains(it, ignoreCase = true) }
        if (matched.isEmpty()) null else block to matched
    }
    val matchedTerms = (titleMatches + blockMatches.flatMap { it.second })
        .distinctBy { it.lowercase() }
    val matched = when (match) {
        NoteSearchMatch.All -> matchedTerms.size == terms.size
        NoteSearchMatch.Any -> matchedTerms.isNotEmpty()
    }
    if (!matched) return null
    val fields = buildList {
        if (titleMatches.isNotEmpty()) add(NoteSearchField("title", "标题", null))
        blockMatches.forEach { (block, _) -> add(NoteSearchField("body", "正文", block.index)) }
    }
    val snippet = blockMatches.firstOrNull()?.let { (block, matchedInBlock) ->
        localNoteSearchSnippet(block.text, matchedInBlock)
    }?.takeIf { it.isNotBlank() } ?: entry.title.ifBlank { "未命名笔记" }
    val primary = fields.firstOrNull { it.field == "title" } ?: fields.firstOrNull()
    return NoteSearchHit(
        noteId = entry.noteId,
        title = entry.title.ifBlank { "未命名笔记" },
        snippet = snippet,
        fields = fields,
        field = primary?.field,
        index = primary?.index,
        updatedAt = entry.effectiveEditedAtMillis?.let { Instant.ofEpochMilli(it).toString() },
        syncState = if (entry.pendingSync) NoteSearchSyncState.Syncing else NoteSearchSyncState.None,
        localCache = true,
    )
}

internal fun localNoteSearchSnippet(text: String, terms: List<String>, context: Int = 24): String {
    if (text.isBlank()) return ""
    val first = terms.asSequence().mapNotNull { term ->
        text.indexOf(term, ignoreCase = true).takeIf { it >= 0 }?.let { it to term.length }
    }.minByOrNull { it.first } ?: (0 to 0)
    val start = (first.first - context).coerceAtLeast(0)
    val end = (first.first + first.second + context * 2).coerceAtMost(text.length)
    return buildString {
        if (start > 0) append('…')
        append(text.substring(start, end).replace(Regex("\\s+"), " ").trim())
        if (end < text.length) append('…')
    }
}

internal fun searchLocalNoteEntries(
    entries: List<LocalNoteSearchEntry>,
    query: String,
    match: NoteSearchMatch,
    sort: NoteSearchSort,
): List<NoteSearchHit> {
    val matches = entries.mapNotNull { entry ->
        localNoteSearchHit(entry, query, match)?.let { entry to it }
    }
    val ordered = when (sort) {
        NoteSearchSort.Relevance -> matches.sortedWith(
            compareByDescending<Pair<LocalNoteSearchEntry, NoteSearchHit>> {
                if (it.second.fields.any { field -> field.field == "title" }) 1 else 0
            }
                .thenByDescending { it.second.fields.size }
                .thenByDescending { it.first.effectiveEditedAtMillis ?: Long.MIN_VALUE }
                .thenBy { it.second.noteId },
        )
        NoteSearchSort.RecentEdited -> matches.sortedWith(
            compareByDescending<Pair<LocalNoteSearchEntry, NoteSearchHit>> {
                it.first.effectiveEditedAtMillis ?: Long.MIN_VALUE
            }.thenBy { it.second.noteId },
        )
        NoteSearchSort.RecentCreated -> matches.sortedWith(
            compareByDescending<Pair<LocalNoteSearchEntry, NoteSearchHit>> {
                it.first.createdAtMillis ?: Long.MIN_VALUE
            }.thenBy { it.second.noteId },
        )
    }
    return ordered.map { it.second }
}

/**
 * Applies the current device's pending title/body on top of a server page.
 *
 * - A server hit whose only matching fields were replaced locally is dropped.
 * - A pending note that matches locally but not on the server is appended.
 * - Server-owned fields (summary, transcript, tags, ...) are preserved.
 *
 * Only the first page is overlaid. Later pages keep the server order and identities;
 * paging with local insertions remains a separate A04-10 concern.
 */
internal fun applyPendingLocalSearchOverlay(
    server: NoteSearchPage,
    pending: List<LocalNoteSearchEntry>,
    query: String,
    match: NoteSearchMatch,
): NoteSearchPage {
    if (pending.isEmpty()) return server
    val byNote = pending.associateBy { it.noteId }
    val localHits = pending.mapNotNull { entry ->
        localNoteSearchHit(entry, query, match)?.let { entry.noteId to it }
    }.toMap()
    val serverIds = server.items.map { it.noteId }.toSet()
    val kept = mutableListOf<NoteSearchHit>()
    var dropped = 0
    server.items.forEach { hit ->
        if (!byNote.containsKey(hit.noteId)) {
            kept += hit
            return@forEach
        }
        val local = localHits[hit.noteId]
        val serverOnlyFields = hit.fields.filterNot { it.field in LocalSearchEditableFields }
        if (local != null) {
            val fields = (serverOnlyFields + local.fields).distinctBy { field ->
                Triple(field.field, field.label, field.index)
            }
            val primary = preferredLocalSearchField(fields)
            kept += hit.copy(
                title = local.title,
                snippet = local.snippet.ifBlank { hit.snippet },
                fields = fields,
                field = primary?.field,
                index = primary?.index,
                syncState = NoteSearchSyncState.Syncing,
                localCache = true,
            )
        } else if (serverOnlyFields.isNotEmpty()) {
            val primary = preferredLocalSearchField(serverOnlyFields)
            kept += hit.copy(
                title = byNote.getValue(hit.noteId).title.ifBlank { "未命名笔记" },
                fields = serverOnlyFields,
                field = primary?.field,
                index = primary?.index,
                syncState = NoteSearchSyncState.Syncing,
            )
        } else {
            dropped += 1
        }
    }
    val additions = if (server.page == 1) {
        pending.asSequence()
            .filter { it.noteId !in serverIds }
            .mapNotNull { localHits[it.noteId] }
            .map { it.copy(syncState = NoteSearchSyncState.Syncing) }
            .toList()
    } else {
        emptyList()
    }
    val totalCount = (server.totalCount + additions.size - dropped)
        .coerceAtLeast(kept.size + additions.size)
    return server.copy(
        items = kept + additions,
        totalCount = totalCount,
        totalPages = if (totalCount == 0) 0
        else (totalCount + server.pageSize.coerceAtLeast(1) - 1) / server.pageSize.coerceAtLeast(1),
    )
}

/**
 * Turns an overlaid "正在同步" hit into "已同步" without removing it. Keeping the row
 * avoids the gap between upload acceptance and the server index returning the new text.
 * Entries for other identities or notes that are still pending are left untouched.
 */
internal fun updateSyncedLocalSearchHits(
    hits: List<NoteSearchHit>,
    entries: List<LocalNoteSearchEntry>,
): List<NoteSearchHit> {
    val entriesById = entries.associateBy { it.noteId }
    return hits.map { hit ->
        if (hit.syncState == NoteSearchSyncState.Syncing &&
            entriesById[hit.noteId]?.pendingSync == false
        ) {
            hit.copy(syncState = NoteSearchSyncState.Synced)
        } else {
            hit
        }
    }
}

internal fun preferredLocalSearchField(fields: List<NoteSearchField>): NoteSearchField? {
    for (field in LocalSearchFieldPriority) {
        fields.firstOrNull { it.field == field }?.let { return it }
    }
    return fields.firstOrNull()
}

private val LocalSearchFieldPriority = listOf(
    "title", "tags", "body", "summary", "overview",
    "record", "analysis", "transcript", "image", "handwriting",
)
