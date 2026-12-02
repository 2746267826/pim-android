package com.pim.app.notes

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NoteEphemeralCacheTest {
    @get:Rule val temp = TemporaryFolder()

    @After fun clearInjection() { NoteEphemeralCache.deletionOverrideForTest = null }

    @Test fun clearOnlyDeletesTheThreeIndependentBuckets() {
        val root = temp.newFolder("cache")
        val persistent = temp.newFile("persistent-note.json").apply { writeText("keep") }
        val cache = NoteEphemeralCache.at(root)
        seed(root, "player", "one.wav", 11)
        seed(root, "thumbnails", "one.jpg", 13)
        seed(root, "page-restore", "one.json", 17)

        val stats = cache.stats()
        assertEquals(3, stats.files)
        assertEquals(41L, stats.bytes)

        val result = cache.clear()

        assertTrue(result.succeeded)
        assertEquals(3, result.deletedFiles)
        assertEquals(41L, result.deletedBytes)
        assertEquals(0, result.remainingFiles)
        assertEquals("persistent note must not be touched", "keep", persistent.readText())
        assertFalse(File(root, "player/one.wav").exists())
        assertFalse(File(root, "thumbnails/one.jpg").exists())
        assertFalse(File(root, "page-restore/one.json").exists())
    }

    @Test fun deletionFailureKeepsAReusableFailureResultAndDoesNotCountItAsDeleted() {
        val root = temp.newFolder("cache")
        val cache = NoteEphemeralCache.at(root)
        seed(root, "player", "one.wav", 11)
        seed(root, "page-restore", "one.json", 17)
        NoteEphemeralCache.deletionOverrideForTest = { file ->
            if (file.name.startsWith("one.wav")) false else file.delete()
        }

        val failed = cache.clear()

        assertFalse(failed.succeeded)
        assertEquals(1, failed.deletedFiles)
        assertEquals(17L, failed.deletedBytes)
        assertEquals(1, failed.remainingFiles)
        assertEquals(11L, failed.remainingBytes)
        assertTrue(failed.failures.single().contains("player/one.wav"))
        assertTrue(File(root, "player/one.wav").isFile)

        NoteEphemeralCache.deletionOverrideForTest = null
        val retried = cache.clear()
        assertTrue(retried.succeeded)
        assertEquals(1, retried.deletedFiles)
        assertEquals(11L, retried.deletedBytes)
        assertFalse(File(root, "player/one.wav").exists())
    }

    @Test fun pageRestoreCursorRoundTripsAndCanBeRemovedIndependently() {
        val root = temp.newFolder("cache")
        val cache = NoteEphemeralCache.at(root)
        val noteId = "11111111-1111-4111-8111-111111111111"
        val blockId = "22222222-2222-4222-8222-222222222222"

        cache.savePageRestore(noteId, blockId, 7)
        val restored = cache.pageRestore(noteId)

        assertNotNull(restored)
        assertEquals(blockId, restored!!.blockId)
        assertEquals(7, restored.offset)
        assertEquals(1, cache.stats().pageRestoreFiles)
        cache.removePageRestore(noteId)
        assertEquals(0, cache.stats().pageRestoreFiles)
    }

    private fun seed(root: File, bucket: String, name: String, bytes: Int) {
        val folder = File(root, bucket).apply { mkdirs() }
        File(folder, name).writeBytes(ByteArray(bytes) { it.toByte() })
    }
}
