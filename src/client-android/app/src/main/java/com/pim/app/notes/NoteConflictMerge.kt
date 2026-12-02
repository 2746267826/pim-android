package com.pim.app.notes

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * F09 的内容级合并。完整材料版本仍按 CAS 整版选边；这里只回答一件事：
 * 在保留双方原文和稳定块身份的前提下，哪些段落/材料可以无损合并，哪些必须冲突。
 *
 * 规则来自 F09 确认稿：
 * - 不同稳定 ID 的正文块、照片和手写卡片是两侧新增，自动保留双方及位置；
 * - 同一块只有一侧相对基线变化时采用变化侧；
 * - 同一 Markdown 块的不同空行段落可以三方合并；
 * - 同一段落两侧改动不同、同一照片/手写块两侧改动不同，或一端删除另一端修改时必须冲突；
 * - 冲突预览保留本机文字/材料，采用云端路径只替换冲突部分，其他可兼容改动不变。
 */
internal sealed interface NoteMergeConflict {
    val blockId: String
    val kind: String

    data class Paragraph(
        override val blockId: String,
        val baseText: String,
        val localText: String,
        val remoteText: String,
        val mergedLocalText: String,
        val mergedRemoteText: String,
    ) : NoteMergeConflict {
        override val kind: String get() = "markdown"
    }

    data class Material(
        override val blockId: String,
        override val kind: String,
        val reason: String,
        val localPresent: Boolean,
        val remotePresent: Boolean,
    ) : NoteMergeConflict
}

internal data class NoteMergeResult(
    /** 冲突处保留本机内容的合并结果；用于预览/复制本机。 */
    val blocks: List<JsonObject>,
    /** 冲突处采用云端内容的合并结果；仅替换冲突部分。 */
    val remoteAdoptedBlocks: List<JsonObject>,
    val conflicts: List<NoteMergeConflict>,
    val localOnlyBlockIds: List<String>,
    val remoteOnlyBlockIds: List<String>,
)

internal data class NoteConflictMergePreview(
    val jobId: String,
    val noteId: String,
    val localVersionId: String,
    val remoteVersionId: String,
    val baseVersionId: String?,
    val localTitle: String,
    val remoteTitle: String,
    val blocks: List<JsonObject>,
    val remoteAdoptedBlocks: List<JsonObject>,
    val conflicts: List<NoteMergeConflict>,
    val localOnlyBlockIds: List<String>,
    val remoteOnlyBlockIds: List<String>,
)

internal object NoteConflictMerge {
    fun merge(base: NoteDocument?, local: NoteDocument, remote: NoteDocument): NoteMergeResult {
        val baseBlocks = base?.blocks.orEmpty().associateBy { it.string("id") }
        val localBlocks = local.blocks.associateBy { it.string("id") }
        val remoteBlocks = remote.blocks.associateBy { it.string("id") }
        val order = mergeOrder(
            baseIds = base?.blocks.orEmpty().map { it.string("id") },
            localIds = local.blocks.map { it.string("id") },
            remoteIds = remote.blocks.map { it.string("id") },
        )
        val slots = mutableListOf<Slot>()
        order.forEach { id ->
            val baseBlock = baseBlocks[id]
            val localBlock = localBlocks[id]
            val remoteBlock = remoteBlocks[id]
            val slot = when {
                localBlock == null && remoteBlock == null -> null
                localBlock == null -> {
                    if (baseBlock == null) Slot(remoteBlock, remoteBlock, null)
                    else if (remoteBlock == baseBlock) null
                    else Slot(
                        local = null,
                        remote = remoteBlock,
                        conflict = NoteMergeConflict.Material(
                            blockId = id,
                            kind = remoteBlock?.string("kind") ?: "unknown",
                            reason = "本机删除该材料块，另一设备修改了同一稳定 ID；保留双方供用户选择",
                            localPresent = false,
                            remotePresent = true,
                        ),
                    )
                }
                remoteBlock == null -> {
                    if (baseBlock == null) Slot(localBlock, localBlock, null)
                    else if (localBlock == baseBlock) null
                    else Slot(
                        local = localBlock,
                        remote = null,
                        conflict = NoteMergeConflict.Material(
                            blockId = id,
                            kind = localBlock.string("kind"),
                            reason = "另一设备删除该材料块，本机修改了同一稳定 ID；保留双方供用户选择",
                            localPresent = true,
                            remotePresent = false,
                        ),
                    )
                }
                localBlock == remoteBlock -> Slot(localBlock, remoteBlock, null)
                baseBlock == null -> conflictSlot(localBlock, remoteBlock, null)
                localBlock == baseBlock -> Slot(remoteBlock, remoteBlock, null)
                remoteBlock == baseBlock -> Slot(localBlock, localBlock, null)
                else -> conflictSlot(localBlock, remoteBlock, baseBlock)
            }
            if (slot != null) slots += slot
        }
        return NoteMergeResult(
            blocks = slots.mapNotNull { it.local },
            remoteAdoptedBlocks = slots.mapNotNull { it.remote },
            conflicts = slots.mapNotNull { it.conflict },
            localOnlyBlockIds = order.filter { it in localBlocks && it !in remoteBlocks && it !in baseBlocks },
            remoteOnlyBlockIds = order.filter { it in remoteBlocks && it !in localBlocks && it !in baseBlocks },
        )
    }

    private data class Slot(
        val local: JsonObject?,
        val remote: JsonObject?,
        val conflict: NoteMergeConflict?,
    )

    private fun conflictSlot(local: JsonObject, remote: JsonObject, base: JsonObject?): Slot {
        val localKind = local.string("kind")
        val remoteKind = remote.string("kind")
        if (localKind == "markdown" && remoteKind == "markdown" && base?.string("kind") == "markdown") {
            val merged = mergeParagraphs(
                base.string("text"),
                local.string("text"),
                remote.string("text"),
            )
            val localBlock = withText(local, merged.localText)
            val remoteBlock = withText(remote, merged.remoteText)
            return if (merged.conflicts.isEmpty()) {
                Slot(localBlock, localBlock, null)
            } else {
                Slot(
                    local = localBlock,
                    remote = remoteBlock,
                    conflict = NoteMergeConflict.Paragraph(
                        blockId = local.string("id"),
                        baseText = base.string("text"),
                        localText = local.string("text"),
                        remoteText = remote.string("text"),
                        mergedLocalText = merged.localText,
                        mergedRemoteText = merged.remoteText,
                    ),
                )
            }
        }
        return Slot(
            local = local,
            remote = remote,
            conflict = NoteMergeConflict.Material(
                blockId = local.string("id"),
                kind = localKind,
                reason = if (localKind == remoteKind) {
                    "同一稳定 ID 的照片或手写材料在两侧都有不同改动；必须由用户选择"
                } else {
                    "同一稳定 ID 的块类型在两侧不同；不能无损合并"
                },
                localPresent = true,
                remotePresent = true,
            ),
        )
    }

    private fun withText(block: JsonObject, text: String): JsonObject =
        JsonObject(block + ("text" to JsonPrimitive(text)))

    /**
     * 先放基线顺序，再把两侧新增块插到各自最近的已存在前驱之后。这样不同位置新增的
     * 照片/手写/段落都保留双方顺序，不需要挑一边。
     */
    private fun mergeOrder(
        baseIds: List<String>,
        localIds: List<String>,
        remoteIds: List<String>,
    ): List<String> {
        val order = baseIds.toMutableList()
        fun addAdditions(ids: List<String>) {
            ids.forEachIndexed { index, id ->
                if (id in order) return@forEachIndexed
                var insertAt = 0
                for (previous in index - 1 downTo 0) {
                    val at = order.indexOf(ids[previous])
                    if (at >= 0) {
                        insertAt = at + 1
                        break
                    }
                }
                order.add(insertAt, id)
            }
        }
        addAdditions(localIds)
        addAdditions(remoteIds)
        return order
    }

    internal data class ParagraphMergeResult(
        val localText: String,
        val remoteText: String,
        val conflicts: List<ParagraphConflict>,
    )

    internal data class ParagraphConflict(
        val baseText: String,
        val localText: String,
        val remoteText: String,
    )

    /**
     * 只按空行分段做三方合并。任意一侧的分段/改写不能在基线范围上确定归属时，整段
     * 作为冲突返回，绝不静默拼接两段文字。
     */
    internal fun mergeParagraphs(base: String, local: String, remote: String): ParagraphMergeResult {
        if (local == remote) return ParagraphMergeResult(local, remote, emptyList())
        if (local == base) return ParagraphMergeResult(remote, remote, emptyList())
        if (remote == base) return ParagraphMergeResult(local, local, emptyList())
        val baseParagraphs = paragraphs(base)
        val localParagraphs = paragraphs(local)
        val remoteParagraphs = paragraphs(remote)
        if (baseParagraphs.size > MAX_PARAGRAPHS || localParagraphs.size > MAX_PARAGRAPHS ||
            remoteParagraphs.size > MAX_PARAGRAPHS) {
            return ParagraphMergeResult(
                local,
                remote,
                listOf(ParagraphConflict(base, local, remote)),
            )
        }
        val localHunks = diffHunks(baseParagraphs, localParagraphs)
        val remoteHunks = diffHunks(baseParagraphs, remoteParagraphs)
        val components = components(localHunks + remoteHunks)
        val localOut = mutableListOf<String>()
        val remoteOut = mutableListOf<String>()
        val conflicts = mutableListOf<ParagraphConflict>()
        var position = 0
        var componentIndex = 0
        while (position <= baseParagraphs.size) {
            appendBoundaryInsertions(baseParagraphs.size, position, localHunks, remoteHunks, localOut, remoteOut)
            val component = components.getOrNull(componentIndex)
            if (component != null && position == component.first) {
                val localReplacement = replacement(baseParagraphs, localHunks, component.first, component.last + 1)
                val remoteReplacement = replacement(baseParagraphs, remoteHunks, component.first, component.last + 1)
                val localTouches = touches(localHunks, component)
                val remoteTouches = touches(remoteHunks, component)
                if (!localTouches || !remoteTouches || localReplacement == remoteReplacement) {
                    // 只有一侧改动了这一段时采用改动侧；另一端保持原样不是冲突。
                    val adopted = when {
                        !localTouches -> remoteReplacement
                        !remoteTouches -> localReplacement
                        else -> localReplacement
                    }
                    localOut += adopted
                    remoteOut += adopted
                } else {
                    localOut += localReplacement
                    remoteOut += remoteReplacement
                    conflicts += ParagraphConflict(
                        baseText = baseParagraphs.subList(component.first, component.last + 1).joinToString("\n\n"),
                        localText = localReplacement.joinToString("\n\n"),
                        remoteText = remoteReplacement.joinToString("\n\n"),
                    )
                }
                position = component.last + 1
                componentIndex++
                continue
            }
            if (position < baseParagraphs.size) {
                localOut += baseParagraphs[position]
                remoteOut += baseParagraphs[position]
            }
            position++
        }
        return ParagraphMergeResult(localOut.joinToString("\n\n"), remoteOut.joinToString("\n\n"), conflicts)
    }

    private data class Hunk(val start: Int, val end: Int, val replacement: List<String>)

    private fun paragraphs(text: String): List<String> =
        if (text.isEmpty()) emptyList() else text.split(Regex("\\n\\s*\\n"))

    private fun diffHunks(base: List<String>, target: List<String>): List<Hunk> {
        val n = base.size
        val m = target.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (base[i] == target[j]) dp[i + 1][j + 1] + 1
                else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
        val matches = mutableListOf<Pair<Int, Int>>()
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                base[i] == target[j] -> {
                    matches += i to j
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> i++
                else -> j++
            }
        }
        val hunks = mutableListOf<Hunk>()
        var baseIndex = 0
        var targetIndex = 0
        matches.forEach { (baseMatch, targetMatch) ->
            if (baseIndex < baseMatch || targetIndex < targetMatch) {
                hunks += Hunk(baseIndex, baseMatch, target.subList(targetIndex, targetMatch).toList())
            }
            baseIndex = baseMatch + 1
            targetIndex = targetMatch + 1
        }
        if (baseIndex < base.size || targetIndex < target.size) {
            hunks += Hunk(baseIndex, base.size, target.subList(targetIndex, target.size).toList())
        }
        return hunks
    }

    /** 返回闭区间 [start, end]；重叠的两侧编辑合并为同一冲突判定单元。 */
    private fun components(hunks: List<Hunk>): List<IntRange> {
        val ranges = hunks.filter { it.end > it.start }
            .sortedWith(compareBy<Hunk> { it.start }.thenBy { it.end })
        if (ranges.isEmpty()) return emptyList()
        val result = mutableListOf<IntRange>()
        var start = ranges.first().start
        var end = ranges.first().end
        ranges.drop(1).forEach { hunk ->
            if (hunk.start < end) end = maxOf(end, hunk.end)
            else {
                result += start..(end - 1)
                start = hunk.start
                end = hunk.end
            }
        }
        result += start..(end - 1)
        return result
    }

    private fun replacement(base: List<String>, hunks: List<Hunk>, start: Int, end: Int): List<String> {
        val operations = hunks.filter { hunk ->
            (hunk.end > hunk.start && hunk.start >= start && hunk.end <= end) ||
                (hunk.start == hunk.end && hunk.start > start && hunk.start < end)
        }.sortedWith(compareBy<Hunk> { it.start }.thenBy { it.end })
        val output = mutableListOf<String>()
        var cursor = start
        operations.forEach { hunk ->
            while (cursor < hunk.start) {
                output += base[cursor]
                cursor++
            }
            output += hunk.replacement
            if (hunk.end > cursor) cursor = hunk.end
        }
        while (cursor < end) {
            output += base[cursor]
            cursor++
        }
        return output
    }

    /** 该侧是否真的改动了这一判定单元；未改动侧不能因为保留基线而被误报为冲突。 */
    private fun touches(hunks: List<Hunk>, component: IntRange): Boolean =
        hunks.any { hunk ->
            (hunk.end > hunk.start && hunk.start >= component.first && hunk.end <= component.last + 1) ||
                (hunk.start == hunk.end && hunk.start > component.first && hunk.start < component.last + 1)
        }

    private fun appendBoundaryInsertions(
        baseSize: Int,
        position: Int,
        localHunks: List<Hunk>,
        remoteHunks: List<Hunk>,
        localOut: MutableList<String>,
        remoteOut: MutableList<String>,
    ) {
        if (position > baseSize) return
        val local = localHunks.filter { it.start == position && it.end == position }.flatMap { it.replacement }
        val remote = remoteHunks.filter { it.start == position && it.end == position }.flatMap { it.replacement }
        if (local.isEmpty() && remote.isEmpty()) return
        // 两端在同一点新增不同段落是相容改动：两侧都按“本机新增在前、云端新增在后”保留。
        val combined = (local + remote).distinct()
        localOut += combined
        remoteOut += combined
    }

    private const val MAX_PARAGRAPHS = 1000
}
