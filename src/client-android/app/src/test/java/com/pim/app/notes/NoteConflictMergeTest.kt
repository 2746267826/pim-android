package com.pim.app.notes

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteConflictMergeTest {
    @Test fun compatibleParagraphsAndDifferentMaterialIdsAutoMergeBothSides() {
        val base = document(
            markdown(B1, "第一段\n\n第二段"),
            markdown(B2, "两侧相同的段落"),
            photo(P1, A1),
        )
        val local = document(
            markdown(B1, "第一段 · 本机补充\n\n第二段"),
            markdown(B2, "两侧相同的段落"),
            photo(P1, A1),
            photo(L1, LA),
        )
        val remote = document(
            markdown(B1, "第一段\n\n第二段 · 云端补充"),
            markdown(B2, "两侧相同的段落"),
            photo(P1, A1),
            photo(R1, RA),
        )

        val result = NoteConflictMerge.merge(base, local, remote)

        assertTrue(result.conflicts.isEmpty())
        assertEquals("第一段 · 本机补充\n\n第二段 · 云端补充", text(result.blocks, B1))
        assertEquals(text(result.blocks, B1), text(result.remoteAdoptedBlocks, B1))
        assertEquals(listOf(L1), result.localOnlyBlockIds)
        assertEquals(listOf(R1), result.remoteOnlyBlockIds)
        assertEquals(setOf(B1, B2, P1, L1, R1), result.blocks.map { it.string("id") }.toSet())
        assertEquals(asset(result.blocks, L1), LA)
        assertEquals(asset(result.blocks, R1), RA)
    }

    @Test fun sameParagraphChangedOnBothSidesIsARealConflictAndAdoptionOnlyChangesThatParagraph() {
        val base = document(markdown(B1, "共同开头\n\n同一段基线"))
        val local = document(markdown(B1, "共同开头 · 本机\n\n同一段基线"))
        val remote = document(markdown(B1, "共同开头 · 云端\n\n同一段基线"))

        val result = NoteConflictMerge.merge(base, local, remote)

        assertEquals(1, result.conflicts.size)
        val conflict = result.conflicts.single() as NoteMergeConflict.Paragraph
        assertEquals(B1, conflict.blockId)
        assertTrue(conflict.localText.contains("本机"))
        assertTrue(conflict.remoteText.contains("云端"))
        assertEquals("共同开头 · 本机\n\n同一段基线", text(result.blocks, B1))
        assertEquals("共同开头 · 云端\n\n同一段基线", text(result.remoteAdoptedBlocks, B1))
        assertTrue("未冲突段落必须保留在采用云端后的结果中",
            text(result.remoteAdoptedBlocks, B1).contains("同一段基线"))
    }

    @Test fun sameMaterialChangedOnBothSidesAndDeleteVersusModifyMustConflict() {
        val base = document(
            photo(P1, A1),
            photo(P2, A2),
            markdown(B1, "保留段落"),
        )
        val local = document(
            photo(P1, LOCAL_ASSET),
            markdown(B1, "保留段落"),
            photo(L1, LA),
        )
        val remote = document(
            photo(P1, REMOTE_ASSET),
            photo(P2, REMOTE_DELETE_ASSET),
            markdown(B1, "保留段落"),
            photo(R1, RA),
        )

        val result = NoteConflictMerge.merge(base, local, remote)

        assertEquals(2, result.conflicts.size)
        val changed = result.conflicts.filterIsInstance<NoteMergeConflict.Material>()
            .single { it.blockId == P1 }
        assertTrue(changed.localPresent && changed.remotePresent)
        assertEquals(LOCAL_ASSET, asset(result.blocks, P1))
        assertEquals(REMOTE_ASSET, asset(result.remoteAdoptedBlocks, P1))

        val deleted = result.conflicts.filterIsInstance<NoteMergeConflict.Material>()
            .single { it.blockId == P2 }
        assertFalse(deleted.localPresent)
        assertTrue(deleted.remotePresent)
        assertEquals(null, block(result.blocks, P2))
        assertEquals(REMOTE_DELETE_ASSET, asset(result.remoteAdoptedBlocks, P2))

        assertEquals(setOf(L1, R1), setOf(result.localOnlyBlockIds.single(), result.remoteOnlyBlockIds.single()))
        assertEquals(asset(result.blocks, L1), LA)
        assertEquals(asset(result.blocks, R1), RA)
    }

    @Test fun onlyOneSideChangedMaterialAdoptsThatSideWithoutConflict() {
        val base = document(photo(P1, A1), markdown(B1, "基线段落"))
        val local = document(photo(P1, LOCAL_ASSET), markdown(B1, "基线段落"))
        val remote = document(photo(P1, A1), markdown(B1, "基线段落"))

        val result = NoteConflictMerge.merge(base, local, remote)

        assertTrue(result.conflicts.isEmpty())
        assertEquals(LOCAL_ASSET, asset(result.blocks, P1))
        assertEquals(LOCAL_ASSET, asset(result.remoteAdoptedBlocks, P1))
    }

    @Test fun differentInsertionsAtTheSameParagraphBoundaryAreBothKeptAndNotReportedAsConflict() {
        val base = document(markdown(B1, "基线"))
        val local = document(markdown(B1, "基线\n\n本机新增"))
        val remote = document(markdown(B1, "基线\n\n云端新增"))

        val result = NoteConflictMerge.merge(base, local, remote)

        assertTrue(result.conflicts.isEmpty())
        assertEquals("基线\n\n本机新增\n\n云端新增", text(result.blocks, B1))
        assertEquals(text(result.blocks, B1), text(result.remoteAdoptedBlocks, B1))
    }

    @Test fun identicalInsertionIsNotDuplicated() {
        val base = document(markdown(B1, "基线"))
        val local = document(markdown(B1, "基线\n\n相同新增"))
        val remote = document(markdown(B1, "基线\n\n相同新增"))

        val result = NoteConflictMerge.merge(base, local, remote)

        assertTrue(result.conflicts.isEmpty())
        assertEquals("基线\n\n相同新增", text(result.blocks, B1))
    }

    @Test fun deletingAParagraphAgainstUnchangedOtherSideAdoptsTheDeletion() {
        val base = document(markdown(B1, "第一段\n\n第二段\n\n第三段"))
        val local = document(markdown(B1, "第一段\n\n第三段"))
        val remote = document(markdown(B1, "第一段\n\n第二段\n\n第三段"))

        val result = NoteConflictMerge.merge(base, local, remote)

        assertTrue(result.conflicts.isEmpty())
        assertEquals("第一段\n\n第三段", text(result.blocks, B1))
        assertEquals(text(result.blocks, B1), text(result.remoteAdoptedBlocks, B1))
    }

    @Test fun changingAParagraphAgainstUnchangedOtherSideAdoptsTheChange() {
        val base = document(markdown(B1, "第一段\n\n第二段"))
        val local = document(markdown(B1, "第一段\n\n第二段 · 仅本机改动"))
        val remote = document(markdown(B1, "第一段\n\n第二段"))

        val result = NoteConflictMerge.merge(base, local, remote)

        assertTrue(result.conflicts.isEmpty())
        assertEquals("第一段\n\n第二段 · 仅本机改动", text(result.blocks, B1))
        assertEquals(text(result.blocks, B1), text(result.remoteAdoptedBlocks, B1))
    }

    private fun document(vararg blocks: JsonObject) =
        NoteDocument.create().withBlocks(blocks.toList())

    private fun block(result: List<JsonObject>, id: String) =
        result.firstOrNull { it.string("id") == id }

    private fun text(result: List<JsonObject>, id: String) =
        block(result, id)?.string("text") ?: error("Missing block $id")

    private fun asset(result: List<JsonObject>, id: String) =
        block(result, id)?.string("assetId") ?: error("Missing material block $id")

    private fun markdown(id: String, text: String) = buildJsonObject {
        put("id", id)
        put("kind", "markdown")
        put("text", text)
    }

    private fun photo(id: String, assetId: String) = buildJsonObject {
        put("id", id)
        put("kind", "photo")
        put("assetId", assetId)
        put("mimeType", "image/png")
        put("sha256", "0".repeat(64))
    }

    private companion object {
        const val B1 = "11111111-1111-4111-8111-111111111111"
        const val B2 = "22222222-2222-4222-8222-222222222222"
        const val P1 = "33333333-3333-4333-8333-333333333333"
        const val P2 = "44444444-4444-4444-8444-444444444444"
        const val L1 = "55555555-5555-4555-8555-555555555555"
        const val R1 = "66666666-6666-4666-8666-666666666666"
        const val A1 = "77777777-7777-4777-8777-777777777777"
        const val A2 = "88888888-8888-4888-8888-888888888888"
        const val LA = "99999999-9999-4999-8999-999999999999"
        const val RA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        const val LOCAL_ASSET = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        const val REMOTE_ASSET = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        const val REMOTE_DELETE_ASSET = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
    }
}
