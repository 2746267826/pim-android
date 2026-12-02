package com.pim.app.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteSearchTargetResolverTest {
    private fun target(
        field: String = "body",
        index: Int? = 2,
        query: String = "唯一词",
    ) = NativeNoteSearchTarget("11111111-1111-4111-8111-111111111111", query, field, index)

    @Test
    fun cleanNoteUsesTheServerPositionWhenItStillContainsTheHit() {
        val blocks = listOf(markdownBlock("第一段"), markdownBlock("第二段含唯一词"), markdownBlock("第三段"))

        val resolution = resolveNoteSearchTarget(target(index = 2), blocks, dirty = false)

        assertTrue(resolution.located)
        assertEquals(3, resolution.scrollItemIndex)
        assertEquals("已定位到正文第 2 块", resolution.message)
    }

    @Test
    fun cleanNoteFindsTheOnlyContentMatchAfterAnEarlierBlockWasRemoved() {
        val blocks = listOf(markdownBlock("唯一词已经在新的首段"), markdownBlock("另一段"))

        val resolution = resolveNoteSearchTarget(target(index = 2), blocks, dirty = false)

        assertTrue(resolution.located)
        assertEquals(2, resolution.scrollItemIndex)
        assertEquals("已按命中内容定位到正文第 1 块", resolution.message)
    }

    @Test
    fun unsynchronizedInsertionBeforeTheServerBlockDoesNotClaimASuccessfulScroll() {
        val blocks = listOf(
            markdownBlock("服务器第一段"),
            markdownBlock("本机新插入的无匹配块"),
            markdownBlock("服务器第二段含唯一词"),
        )

        val resolution = resolveNoteSearchTarget(target(index = 2), blocks, dirty = true)

        assertFalse(resolution.located)
        assertNull(resolution.scrollItemIndex)
        assertTrue(resolution.message.contains("位置待核对"))
        assertTrue(resolution.message.contains("未同步"))
        assertFalse(resolution.message.contains("已定位"))
    }

    @Test
    fun unsynchronizedNoteStillLocatesWhenTheExactServerPositionContainsTheHit() {
        val blocks = listOf(
            markdownBlock("第一段"),
            markdownBlock("第二段含唯一词，本机只改了标题"),
        )

        val resolution = resolveNoteSearchTarget(target(index = 2), blocks, dirty = true)

        assertTrue(resolution.located)
        assertEquals(3, resolution.scrollItemIndex)
    }

    @Test
    fun transcriptZeroIsAValidSourceButIsNotABodyScrollSuccess() {
        val resolution = resolveNoteSearchTarget(target(field = "transcript", index = 0), emptyList(), dirty = false)

        assertFalse(resolution.located)
        assertNull(resolution.scrollItemIndex)
        assertTrue(resolution.message.contains("不在当前正文编辑页"))
    }

    @Test
    fun titleAndTagsPointAtTheHeadingWithoutTouchingBodyBlocks() {
        val title = resolveNoteSearchTarget(target(field = "title", index = null), listOf(markdownBlock("正文")), true)
        val tags = resolveNoteSearchTarget(target(field = "tags", index = null), listOf(markdownBlock("正文")), true)

        assertTrue(title.located)
        assertEquals(0, title.scrollItemIndex)
        assertTrue(tags.located)
        assertEquals(0, tags.scrollItemIndex)
    }
}
