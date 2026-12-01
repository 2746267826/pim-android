package com.pim.app.notes

import java.io.FileNotFoundException
import java.io.IOException

/**
 * A readable, user-facing explanation for a failed note-list read.
 *
 * The three list states stay distinguishable at the model level:
 * - a single note that cannot be decoded keeps its own row (see [NoteEntry.readProblem]);
 * - a first read that fails leaves `NotesState.loaded == false` and a `NotesState.loadFailure`;
 * - a reread of an already displayed list fails without replacing rows and sets
 *   `NotesState.refreshFailure`.
 */
data class NoteLibraryLoadFailure(
    val scope: NoteLibraryReadScope,
    val reason: String,
    val attempt: Int = 1,
    val noteId: String? = null,
)

/** Which read failed: the list's first read, a reread of the displayed list, or one note's row. */
enum class NoteLibraryReadScope { FirstRead, Refresh, Note }

/** One retained failure record; successful retries never delete earlier records. */
data class NoteLibraryReadFailureRecord(
    val scope: NoteLibraryReadScope,
    val reason: String,
    val attempt: Int,
    val noteId: String? = null,
)

/** Keeps the visible reason useful without exposing filesystem paths or raw exception text. */
fun noteLibraryReadFailureText(error: Throwable?): String {
    val message = error?.message.orEmpty()
    return when {
        error is SecurityException -> "没有读取本机存储的权限"
        message.contains("Permission denied", ignoreCase = true) ||
            message.contains("EACCES", ignoreCase = true) -> "没有读取本机存储的权限"
        error is FileNotFoundException ||
            message.contains("ENOENT", ignoreCase = true) ||
            message.contains("No such file", ignoreCase = true) -> "本机存储目录不可用"
        message.contains("ENOSPC", ignoreCase = true) ||
            message.contains("No space left", ignoreCase = true) -> "本机存储空间不足"
        error is IOException -> "本机记录读取失败（文件损坏或存储不可用）"
        else -> "本机记录读取发生异常"
    }
}

/** Rows are only ever replaced by their stable note id; a retry can never append a duplicate. */
fun replaceNoteEntry(entries: List<NoteEntry>, replacement: NoteEntry): List<NoteEntry> =
    entries.map { if (it.id == replacement.id) replacement else it }

/** Guards against duplicate ids entering the list from a partially linked local library. */
fun dedupeNoteEntries(entries: List<NoteEntry>): List<NoteEntry> {
    val seen = HashSet<String>(entries.size)
    return entries.filter { seen.add(it.id) }
}

/** A single damaged note's row always says what is wrong and keeps the original material. */
fun noteRowReadProblemText(error: Throwable?): String = when (error) {
    is kotlinx.serialization.SerializationException -> "记录内容损坏，原材料保留"
    is IllegalArgumentException -> "记录内容损坏，原材料保留"
    else -> "记录无法读取（${noteLibraryReadFailureText(error)}），原材料保留"
}
