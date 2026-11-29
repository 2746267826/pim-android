package com.pim.app.notes

import com.pim.app.TestPimApp
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteLibraryOrderingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun entriesUseManifestMtimeAndKeepCreatedAtSeparateFromServerLastModified() {
        val store = NoteFileStore(temp.root)
        val older = withCreatedAt(NoteDocument.create().withTitle("旧笔记"), 1_700_000_000_000)
        val newer = withCreatedAt(NoteDocument.create().withTitle("新笔记"), 1_700_000_100_000)
        store.save(older)
        store.save(newer)
        File(temp.root, "${older.id}/note.json").setLastModified(1_700_000_200_000)
        File(temp.root, "${newer.id}/note.json").setLastModified(1_700_000_300_000)

        val entries = store.entries()

        assertEquals(listOf(newer.id, older.id), entries.map { it.id })
        assertEquals(1_700_000_100_000L, entries.first().createdAtMillis)
        assertEquals(1_700_000_300_000L, entries.first().updatedAtMillis)
    }

    @Test
    fun damagedManifestStillHasStableFolderTimeAndIsMarkedDamaged() {
        val store = NoteFileStore(temp.root)
        val note = NoteDocument.create()
        store.save(note)
        val manifest = File(temp.root, "${note.id}/note.json")
        manifest.writeText("{broken")
        manifest.setLastModified(1_700_000_400_000)

        val entry = store.entries().single { it.id == note.id }

        assertTrue(entry.damaged)
        assertEquals(1_700_000_400_000L, entry.updatedAtMillis)
        assertEquals(0L, entry.createdAtMillis)
    }

    @Test
    fun savedRevisionMovesToTheTopWithoutChangingCreationTime() {
        val store = NoteFileStore(temp.root)
        val first = withCreatedAt(NoteDocument.create().withTitle("第一篇"), 1_700_000_000_000)
        val second = withCreatedAt(NoteDocument.create().withTitle("第二篇"), 1_700_000_100_000)
        store.save(first)
        store.save(second)
        File(temp.root, "${first.id}/note.json").setLastModified(1_700_000_200_000)
        File(temp.root, "${second.id}/note.json").setLastModified(1_700_000_300_000)

        store.save(first.nextRevision())
        File(temp.root, "${first.id}/note.json").setLastModified(1_700_000_500_000)

        val entries = store.entries()
        assertEquals(first.id, entries.first().id)
        assertEquals(1_700_000_000_000L, entries.first().createdAtMillis)
        assertEquals(1_700_000_500_000L, entries.first().updatedAtMillis)
    }

    private fun withCreatedAt(note: NoteDocument, millis: Long): NoteDocument =
        note.copy(source = JsonObject(note.source + ("createdAtMillis" to JsonPrimitive(millis))))
}
