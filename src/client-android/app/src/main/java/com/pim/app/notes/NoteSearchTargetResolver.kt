package com.pim.app.notes

import kotlinx.serialization.json.JsonObject

/**
 * Result of mapping a server-owned search location onto the local editor.
 *
 * [scrollItemIndex] is a LazyColumn item index, not a block index. A null index
 * means the editor must stay put; [located] only becomes true when the local
 * content actually proves the hit.
 */
data class NoteSearchTargetResolution(
    val scrollItemIndex: Int?,
    val located: Boolean,
    val message: String,
)

/**
 * The contract exposes a field and an optional array index, not a stable block
 * ID. A local note that matches the server revision can trust that position; an
 * unsynchronized local fork cannot, because inserted/removed blocks shift the
 * array. In that fork only the exact server position is accepted when it still
 * contains the query, otherwise the editor must say the position needs review
 * instead of claiming a successful scroll.
 */
internal fun resolveNoteSearchTarget(
    target: NativeNoteSearchTarget,
    blocks: List<JsonObject>,
    dirty: Boolean,
): NoteSearchTargetResolution {
    val query = target.query.trim()
    return when (target.field) {
        "title", "tags" -> NoteSearchTargetResolution(
            scrollItemIndex = 0,
            located = true,
            message = "已在笔记头部显示命中来源",
        )
        "body" -> resolveBodyTarget(target, blocks, dirty, query)
        else -> NoteSearchTargetResolution(
            scrollItemIndex = null,
            located = false,
            message = "该内容不在当前正文编辑页展示，请从对应处理页查看",
        )
    }
}

private fun resolveBodyTarget(
    target: NativeNoteSearchTarget,
    blocks: List<JsonObject>,
    dirty: Boolean,
    query: String,
): NoteSearchTargetResolution {
    val serverBlockIndex = target.index?.minus(1)
    if (serverBlockIndex != null &&
        serverBlockIndex in blocks.indices &&
        blocks[serverBlockIndex].matchesBodyQuery(query)
    ) {
        return NoteSearchTargetResolution(
            scrollItemIndex = serverBlockIndex + 2,
            located = true,
            message = "已定位到正文第 ${serverBlockIndex + 1} 块",
        )
    }
    if (dirty) {
        return NoteSearchTargetResolution(
            scrollItemIndex = null,
            located = false,
            message = "本机有未同步修改，服务器命中位置待核对；同步后可重新定位",
        )
    }
    val matching = blocks.withIndex().filter { (_, block) -> block.matchesBodyQuery(query) }
    if (matching.size == 1) {
        val index = matching.single().index
        return NoteSearchTargetResolution(
            scrollItemIndex = index + 2,
            located = true,
            message = "已按命中内容定位到正文第 ${index + 1} 块",
        )
    }
    val detail = if (target.index == null) {
        "搜索命中缺少正文位置"
    } else {
        "服务端命中的正文位置与本机内容不一致"
    }
    return NoteSearchTargetResolution(
        scrollItemIndex = null,
        located = false,
        message = "$detail，位置待核对；请同步后重新定位",
    )
}

private fun JsonObject.matchesBodyQuery(query: String): Boolean =
    query.isNotEmpty() && string("kind") == "markdown" && string("text").contains(query, ignoreCase = true)
