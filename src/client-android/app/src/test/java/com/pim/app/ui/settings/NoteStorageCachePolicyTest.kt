package com.pim.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NoteStorageCachePolicyTest {
    @Test
    fun cacheCategoriesRemainIndependent() {
        assertEquals(NoteCacheCategory.Player, cacheCategoryFor("note-asr-playback-123"))
        assertEquals(NoteCacheCategory.Player, cacheCategoryFor("cloud-audio123.wav"))
        assertEquals(NoteCacheCategory.Thumbnails, cacheCategoryFor("note-thumbnails"))
        assertEquals(NoteCacheCategory.Thumbnails, cacheCategoryFor("cloud-note-materials"))
        assertEquals(NoteCacheCategory.Thumbnails, cacheCategoryFor("pim-body-photos"))
        assertEquals(NoteCacheCategory.PageRecovery, cacheCategoryFor("page-recovery"))
        assertEquals(null, cacheCategoryFor("web-page-recovery"))
        assertNull(cacheCategoryFor("note-material-cleanup"))
    }
}
