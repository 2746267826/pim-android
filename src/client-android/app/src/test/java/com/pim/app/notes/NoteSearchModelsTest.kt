package com.pim.app.notes

import org.junit.Assert.assertEquals
import org.junit.Test

class NoteSearchModelsTest {
    private fun hit(id: String, title: String = id) = NoteSearchHit(
        noteId = id,
        title = title,
        snippet = "",
        fields = emptyList(),
        field = null,
        index = null,
        updatedAt = null,
    )

    @Test
    fun appendingPagesKeepsStableNoteIdentityWithoutDuplicates() {
        val merged = mergeNoteSearchHits(
            existing = listOf(hit("a"), hit("b")),
            incoming = listOf(hit("b", "refreshed"), hit("c")),
        )

        assertEquals(listOf("a", "b", "c"), merged.map { it.noteId })
        assertEquals("b", merged[1].title)
    }
}
