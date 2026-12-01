package com.pim.app.notes

import java.util.Locale

/**
 * A04-04 navigation semantics that are shared by the server contract and the
 * native surfaces:
 *
 * - `body` locations carry a 1-based ordinal over the complete block list.
 * - `summary`, `overview` and `tags` are optional strings/arrays on the note
 *   JSON that the server already reads for the current material snapshot.
 * - `transcript` locations point at a transcript segment; the native app can
 *   only show them when the same note has a bound local ASR task.
 * - image/handwriting material identity is intentionally not guessed.
 */
internal enum class NoteSearchLandingStatus { Found, Missing, Elsewhere, BodyUpdated, BodyDeleted }

internal data class NoteSearchExcerptSegment(val text: String, val hit: Boolean)

internal data class NoteSearchTermPosition(val term: String, val at: Int)

internal data class NoteSearchBodyAnchor(
    val blockId: String,
    val index: Int,
    val beforeId: String?,
    val afterId: String?,
)

internal data class NoteSearchLanding(
    val field: String,
    val label: String,
    val status: NoteSearchLandingStatus,
    val blockId: String? = null,
    val blockOrdinal: Int? = null,
    val derivedText: String? = null,
    val excerpt: List<NoteSearchExcerptSegment>? = null,
    val bodyAnchor: NoteSearchBodyAnchor? = null,
) {
    val hitTerms: List<String>
        get() = excerpt.orEmpty().filter { it.hit }.map { it.text }.distinct()
}

internal fun noteSearchTerms(query: String): List<String> =
    query.split(Regex("\\s+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase(Locale.ROOT) }

internal fun noteSearchTextMatches(text: String, query: String): Boolean {
    val terms = noteSearchTerms(query)
    if (terms.isEmpty()) return false
    val haystack = text.lowercase(Locale.ROOT)
    return terms.any { haystack.contains(it.lowercase(Locale.ROOT)) }
}

internal fun firstNoteSearchTermPosition(text: String, query: String): NoteSearchTermPosition? {
    val haystack = text.lowercase(Locale.ROOT)
    return noteSearchTerms(query)
        .map { term -> NoteSearchTermPosition(term, haystack.indexOf(term.lowercase(Locale.ROOT))) }
        .filter { it.at >= 0 }
        .minWithOrNull(compareBy<NoteSearchTermPosition>({ it.at }, { -it.term.length }))
}

/**
 * Builds a short excerpt around the first visible hit. Terms are matched
 * case-insensitively and only the actual query terms are marked; a caller
 * gets `null` when the current text no longer contains any term so the UI can
 * say "missing" instead of inventing a highlight.
 */
internal fun noteSearchExcerpt(
    text: String,
    query: String,
    radius: Int = 40,
): List<NoteSearchExcerptSegment>? {
    val first = firstNoteSearchTermPosition(text, query) ?: return null
    val terms = noteSearchTerms(query)
        .map { it.lowercase(Locale.ROOT) }
        .sortedByDescending { it.length }
    val start = (first.at - radius).coerceAtLeast(0)
    val end = (first.at + first.term.length + radius).coerceAtMost(text.length)
    val slice = text.substring(start, end)
    val segments = mutableListOf<NoteSearchExcerptSegment>()
    var cursor = 0
    while (cursor < slice.length) {
        val remainder = slice.substring(cursor).lowercase(Locale.ROOT)
        var matchAt = -1
        var matchLength = 0
        terms.forEach { term ->
            val at = remainder.indexOf(term)
            if (at < 0) return@forEach
            if (matchAt < 0 || at < matchAt || (at == matchAt && term.length > matchLength)) {
                matchAt = at
                matchLength = term.length
            }
        }
        if (matchAt < 0) {
            segments += NoteSearchExcerptSegment(slice.substring(cursor), hit = false)
            break
        }
        if (matchAt > 0) {
            segments += NoteSearchExcerptSegment(slice.substring(cursor, cursor + matchAt), hit = false)
        }
        segments += NoteSearchExcerptSegment(
            slice.substring(cursor + matchAt, cursor + matchAt + matchLength),
            hit = true,
        )
        cursor += matchAt + matchLength
    }
    if (start > 0) segments.add(0, NoteSearchExcerptSegment("…", hit = false))
    if (end < text.length) segments += NoteSearchExcerptSegment("…", hit = false)
    return segments
}

internal fun resolveNoteSearchLanding(
    note: NoteDocument,
    target: NativeNoteSearchTarget,
    bodyAnchor: NoteSearchBodyAnchor? = null,
): NoteSearchLanding {
    val field = target.field.orEmpty()
    val label = noteSearchFieldLabel(field)
    val query = target.query.trim()
    if (query.isEmpty()) return NoteSearchLanding(field, label, NoteSearchLandingStatus.Missing)
    return when (field) {
        "title" -> landingForText(field, label, note.title, query)
        "body" -> resolveBodySearchLanding(note, query, target.index?.takeIf { it > 0 }, bodyAnchor)
        "summary" -> landingForDerived(field, label, note.summary, query)
        "overview" -> landingForDerived(field, label, note.overview, query)
        "tags" -> landingForDerived(field, label, note.tags.joinToString("、"), query)
        "transcript", "record", "analysis", "image", "handwriting" ->
            NoteSearchLanding(field, label, NoteSearchLandingStatus.Elsewhere)
        else -> NoteSearchLanding(field, label, NoteSearchLandingStatus.Elsewhere)
    }
}

private fun resolveBodySearchLanding(
    note: NoteDocument,
    query: String,
    ordinal: Int?,
    anchor: NoteSearchBodyAnchor?,
): NoteSearchLanding {
    val label = noteSearchFieldLabel("body")
    val blocks = note.blocks
    val index = if (anchor == null) {
        ordinal?.minus(1) ?: -1
    } else {
        blocks.indexOfFirst { it.string("id") == anchor.blockId }
    }
    val block = blocks.getOrNull(index)
    if (block == null) {
        if (anchor == null) {
            return NoteSearchLanding("body", label, NoteSearchLandingStatus.Missing, blockOrdinal = ordinal)
        }
        val context = blocks.firstOrNull { it.string("id") == anchor.afterId }
            ?: blocks.firstOrNull { it.string("id") == anchor.beforeId }
            ?: blocks.getOrNull(anchor.index.coerceAtMost(blocks.lastIndex))
        return NoteSearchLanding("body", label, NoteSearchLandingStatus.BodyDeleted, blockId = context?.string("id"))
    }

    val markdown = block.string("kind") == "markdown"
    val excerpt = if (markdown) noteSearchExcerpt(block.string("text"), query) else null
    val status = when {
        excerpt != null -> NoteSearchLandingStatus.Found
        anchor != null -> NoteSearchLandingStatus.BodyUpdated
        else -> NoteSearchLandingStatus.Missing
    }
    val blockId = block.string("id")
    val currentAnchor = if (status != NoteSearchLandingStatus.Missing) {
        NoteSearchBodyAnchor(
            blockId = blockId,
            index = index,
            beforeId = blocks.getOrNull(index - 1)?.string("id"),
            afterId = blocks.getOrNull(index + 1)?.string("id"),
        )
    } else {
        null
    }
    return NoteSearchLanding(
        "body", label, status,
        blockId = blockId.takeIf { currentAnchor != null || markdown },
        blockOrdinal = index + 1,
        excerpt = excerpt,
        bodyAnchor = currentAnchor,
    )
}

/**
 * Picks one locally persisted ASR task for a transcript hit. The compatibility
 * contract has no task/version identity on [NativeNoteSearchTarget], so this
 * must stay a deterministic same-note selection: a task with a server snapshot
 * wins over a receipt-only record, then the most recently updated task. The UI
 * still refuses to claim a hit when that task's loaded segments do not contain
 * the query.
 */
internal fun chooseTranscriptTask(
    tasks: List<NoteAsrTaskRecord>,
    target: NativeNoteSearchTarget?,
): NoteAsrTaskRecord? {
    if (target?.field != "transcript") return null
    return tasks.asSequence()
        .filter { it.noteId == target.noteId }
        .sortedWith(
            compareByDescending<NoteAsrTaskRecord> { it.task != null }
                .thenByDescending { it.updatedAtMillis }
                .thenByDescending { it.createdAtMillis }
                .thenBy { it.taskId },
        )
        .firstOrNull()
}

private fun landingForText(
    field: String,
    label: String,
    text: String,
    query: String,
): NoteSearchLanding {
    val excerpt = noteSearchExcerpt(text, query)
    return NoteSearchLanding(
        field = field,
        label = label,
        status = if (excerpt == null) NoteSearchLandingStatus.Missing else NoteSearchLandingStatus.Found,
        excerpt = excerpt,
    )
}

private fun landingForDerived(
    field: String,
    label: String,
    text: String,
    query: String,
): NoteSearchLanding {
    val excerpt = noteSearchExcerpt(text, query)
    return NoteSearchLanding(
        field = field,
        label = label,
        status = if (excerpt == null) NoteSearchLandingStatus.Missing else NoteSearchLandingStatus.Found,
        derivedText = text.takeIf { it.isNotBlank() },
        excerpt = excerpt,
    )
}
