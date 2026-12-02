package com.pim.app.notes

import com.pim.core.network.BoundUploadSession
import java.time.Instant

data class LocalNoteSearchBlock(
    /** One-based position in the document, including material blocks. */
    val index: Int,
    val text: String,
)

enum class LocalNoteSyncState { Synced, Pending, Conflict }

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
    val syncState: LocalNoteSyncState,
    val currentRevision: Long,
    val confirmedRevision: Long?,
    val binding: BoundUploadSession,
) {
    val effectiveEditedAtMillis: Long? get() = lastEditedAtMillis ?: createdAtMillis
    val pendingSync: Boolean get() = syncState == LocalNoteSyncState.Pending
    val hasConflict: Boolean get() = syncState == LocalNoteSyncState.Conflict
}

internal const val OFFLINE_SEARCH_BANNER = "已断网 · 仅搜索本机缓存"
internal const val SERVER_UNREACHABLE_SEARCH_BANNER = "无法连接服务器 · 仅搜索本机缓存"

internal fun localNoteSearchTerms(query: String): List<String> = query.trim()
    .split(Regex("\\s+"))
    .filter { it.isNotEmpty() }
    .distinctBy { it.lowercase() }

internal fun localNoteSearchHit(
    entry: LocalNoteSearchEntry,
    query: String,
    match: NoteSearchMatch,
    fields: Set<NoteSearchLocalField> = DefaultNoteSearchLocalFields,
): NoteSearchHit? {
    val terms = localNoteSearchTerms(query)
    if (terms.isEmpty() || fields.isEmpty()) return null
    val titleMatches = if (NoteSearchLocalField.Title in fields) {
        terms.filter { entry.title.contains(it, ignoreCase = true) }
    } else {
        emptyList()
    }
    val blockMatches = if (NoteSearchLocalField.Body in fields) {
        entry.blocks.mapNotNull { block ->
            val matched = terms.filter { block.text.contains(it, ignoreCase = true) }
            if (matched.isEmpty()) null else block to matched
        }
    } else {
        emptyList()
    }
    val matchedTerms = (titleMatches + blockMatches.flatMap { it.second })
        .distinctBy { it.lowercase() }
    val matched = when (match) {
        NoteSearchMatch.All -> matchedTerms.size == terms.size
        NoteSearchMatch.Any -> matchedTerms.isNotEmpty()
    }
    if (!matched) return null
    val hitFields = buildList {
        if (titleMatches.isNotEmpty()) add(NoteSearchField("title", "标题", null))
        blockMatches.forEach { (block, _) -> add(NoteSearchField("body", "正文", block.index)) }
    }
    val snippet = blockMatches.firstOrNull()?.let { (block, matchedInBlock) ->
        localNoteSearchSnippet(block.text, matchedInBlock)
    }?.takeIf { it.isNotBlank() } ?: entry.title.ifBlank { "未命名笔记" }
    val primary = hitFields.firstOrNull { it.field == "title" } ?: hitFields.firstOrNull()
    return NoteSearchHit(
        noteId = entry.noteId,
        title = entry.title.ifBlank { "未命名笔记" },
        snippet = snippet,
        fields = hitFields,
        field = primary?.field,
        index = primary?.index,
        updatedAt = entry.effectiveEditedAtMillis?.let { Instant.ofEpochMilli(it).toString() },
        syncState = when (entry.syncState) {
            LocalNoteSyncState.Synced -> NoteSearchSyncState.None
            LocalNoteSyncState.Pending -> NoteSearchSyncState.Syncing
            LocalNoteSyncState.Conflict -> NoteSearchSyncState.Conflict
        },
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
    fields: Set<NoteSearchLocalField> = DefaultNoteSearchLocalFields,
): List<NoteSearchHit> {
    val matches = entries.mapNotNull { entry ->
        localNoteSearchHit(entry, query, match, fields)?.let { entry to it }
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
 * - A server hit whose only matching fields were replaced locally is dropped unless a conflict is open.
 * - A pending note not on the first server page is appended on page one.
 * - Server-owned fields (summary, transcript, tags, ...) are preserved.
 *
 * Later pages are filtered the same way but never gain local additions. The returned page
 * keeps the server's paging boundary so local drops cannot truncate further loading.
 */
internal fun applyPendingLocalSearchOverlay(
    server: NoteSearchPage,
    pending: List<LocalNoteSearchEntry>,
    query: String,
    match: NoteSearchMatch,
    fields: Set<NoteSearchLocalField> = DefaultNoteSearchLocalFields,
): NoteSearchPage {
    val serverItems = server.items.distinctBy { it.noteId }
    if (pending.isEmpty()) {
        return if (serverItems == server.items) server else server.copy(items = serverItems)
    }
    val selectedFields = fields.mapTo(mutableSetOf()) { it.wireValue }
    val byNote = pending.associateBy { it.noteId }
    val localHits = pending.mapNotNull { entry ->
        localNoteSearchHit(entry, query, match, fields)?.let { entry.noteId to it }
    }.toMap()
    val serverIds = serverItems.map { it.noteId }.toSet()
    val kept = mutableListOf<NoteSearchHit>()
    var dropped = 0
    serverItems.forEach { hit ->
        val entry = byNote[hit.noteId]
        if (entry == null) {
            kept += hit
            return@forEach
        }
        if (entry.hasConflict) {
            kept += hit.copy(syncState = NoteSearchSyncState.Conflict)
            return@forEach
        }
        val local = localHits[hit.noteId]
        val serverOnlyFields = hit.fields.filterNot { it.field in selectedFields }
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
                syncState = local.syncState,
                localCache = true,
            )
        } else if (serverOnlyFields.isNotEmpty()) {
            val primary = preferredLocalSearchField(serverOnlyFields)
            kept += hit.copy(
                title = entry.title.ifBlank { "未命名笔记" },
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
            .toList()
    } else {
        emptyList()
    }
    val localCountDelta = additions.size - dropped
    val totalCount = (server.serverTotalCount + localCountDelta).coerceAtLeast(kept.size + additions.size)
    return server.copy(
        items = kept + additions,
        totalCount = totalCount,
        // Keep the server's paging boundary even when local filtering changes the visible count.
        totalPages = server.totalPages,
        serverTotalCount = server.serverTotalCount,
        localCountDelta = localCountDelta,
    )
}

/**
 * Updates an overlaid "正在同步" hit only when the local proof names the current version.
 * A synced entry becomes "已同步"; a conflicted entry becomes "冲突待确认"; pending or
 * missing entries are left untouched. Keeping the row avoids the gap between upload
 * acceptance and the server index returning the new text.
 */
internal fun updateSyncedLocalSearchHits(
    hits: List<NoteSearchHit>,
    entries: List<LocalNoteSearchEntry>,
): List<NoteSearchHit> {
    val entriesById = entries.associateBy { it.noteId }
    return hits.map { hit ->
        if (hit.syncState != NoteSearchSyncState.Syncing) return@map hit
        when (entriesById[hit.noteId]?.syncState) {
            LocalNoteSyncState.Synced -> hit.copy(syncState = NoteSearchSyncState.Synced)
            LocalNoteSyncState.Conflict -> hit.copy(syncState = NoteSearchSyncState.Conflict)
            LocalNoteSyncState.Pending, null -> hit
        }
    }
}

internal data class OverlaidSearchMerge(
    val items: List<NoteSearchHit>,
    val countDelta: Int,
)

/**
 * Combines one overlaid server page with the rows already displayed. The first page replaces
 * the list; later pages append by note identity so a locally added pending note is never
 * duplicated when the server returns its replaced old text later.
 */
internal fun mergeOverlaidSearchPage(
    existingItems: List<NoteSearchHit>,
    existingCountDelta: Int,
    page: NoteSearchPage,
): OverlaidSearchMerge {
    if (page.page == 1) return OverlaidSearchMerge(page.items, page.localCountDelta)
    val existingIds = existingItems.mapTo(mutableSetOf()) { it.noteId }
    val duplicates = page.items.count { it.noteId in existingIds }
    return OverlaidSearchMerge(
        items = mergeNoteSearchHits(existingItems, page.items),
        countDelta = existingCountDelta + page.localCountDelta - duplicates,
    )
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
