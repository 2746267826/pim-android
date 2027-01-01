package com.pim.app.notes

import com.pim.app.TestPimApp
import com.pim.core.network.BoundUploadSession
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteSearchBindingStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private val note = "11111111-1111-4111-8111-111111111111"
    private val ownerA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val ownerB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val bindingA = BoundUploadSession("https://pim.example", ownerA)
    private val bindingB = BoundUploadSession("https://pim.example", ownerB)
    private val root get() = File(temp.root, "note-search-bindings")
    private val store get() = NoteSearchBindingStore(root)

    @Test
    fun bindingAndSyncedRevisionSurviveRepositoryRecreation() {
        store.bind(note, bindingA, syncedRevision = 3)

        val reopened = NoteSearchBindingStore(root).readRecord(note)
        assertEquals(bindingA, reopened?.binding)
        assertEquals(3L, checkNotNull(reopened).syncedRevision)
        assertEquals(bindingA, NoteSearchBindingStore(root).read(note))
    }

    @Test
    fun aLaterSyncedRevisionUpdatesButAnOlderOrNullOneDoesNotRegress() {
        val subject = store
        subject.bind(note, bindingA, syncedRevision = 3)
        subject.bind(note, bindingA, syncedRevision = 5)
        subject.bind(note, bindingA, syncedRevision = 4)
        subject.bind(note, bindingA, syncedRevision = null)

        assertEquals(5L, subject.readRecord(note)?.syncedRevision ?: -1L)
    }

    @Test
    fun sameNoteCannotBeReboundToAnotherOwnerOrServer() {
        store.bind(note, bindingA)

        try {
            store.bind(note, bindingB)
            throw AssertionError("rebinding another owner must fail")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("其他账号或服务器"))
        }
        assertEquals(bindingA, NoteSearchBindingStore(root).read(note))
    }

    @Test
    fun damagedRecordFailsClosedAndIsNotOverwritten() {
        assertTrue(root.isDirectory || root.mkdirs())
        val file = File(root, "$note.json")
        file.writeText("not-json")

        assertNull(store.readRecord(note))
        assertTrue(store.hasMarker(note))
        try {
            store.bind(note, bindingA)
            throw AssertionError("damaged binding must fail closed")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("损坏"))
        }
        assertEquals("not-json", file.readText())
    }

    @Test
    fun damagedAtomicBackupCountsAsBindingMarkerAndCannotBeOverwritten() {
        assertTrue(root.isDirectory || root.mkdirs())
        val backup = File(root, "$note.json.bak").apply { writeText("not-json") }

        assertTrue(store.hasMarker(note))
        assertNull(store.readRecord(note))
        try {
            store.ensureCanBind(note, bindingA)
            throw AssertionError("a damaged AtomicFile backup must fail closed")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("损坏"))
        }
        assertEquals("not-json", backup.readText())
    }

    @Test
    fun validAtomicBackupIsReadBeforeACloudBindingCanBeChanged() {
        store.bind(note, bindingA, syncedRevision = 3)
        val file = File(root, "$note.json")
        val backup = File(file.path + ".bak")
        assertTrue(file.renameTo(backup))

        store.ensureCanBind(note, bindingA)
        assertEquals(bindingA, store.read(note))
        assertTrue(backup.isFile)
        assertFalse(file.exists())
    }

    @Test
    fun conflictingAtomicBindingCopiesFailClosedWithoutPromotingEitherCopy() {
        store.bind(note, bindingA, syncedRevision = 3)
        val file = File(root, "$note.json")
        val primaryBytes = file.readBytes()
        val otherRoot = temp.newFolder("other-binding")
        NoteSearchBindingStore(otherRoot).bind(note, bindingB, syncedRevision = 4)
        val backupBytes = File(otherRoot, "$note.json").readBytes()
        val backup = File(file.path + ".bak").apply { writeBytes(backupBytes) }

        assertNull(store.readRecord(note))
        try {
            store.ensureCanBind(note, bindingA)
            throw AssertionError("conflicting AtomicFile identities must fail closed")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("损坏"))
        }
        assertTrue(file.isFile)
        assertTrue(backup.isFile)
        assertEquals(primaryBytes.toList(), file.readBytes().toList())
        assertEquals(backupBytes.toList(), backup.readBytes().toList())
    }

    @Test
    fun noteIdsSkipInvalidFileNamesAndInvalidLocalIdentityIsRejected() {
        store.bind(note, bindingA)
        assertTrue(root.isDirectory || root.mkdirs())
        File(root, "not-a-note-id.json").writeText("{}")

        assertEquals(setOf(note), NoteSearchBindingStore(root).noteIds())
        assertNull(NoteSearchBindingStore(root).readRecord("../../escape"))
        try {
            NoteSearchBindingStore(root).bind("../../escape", bindingA)
            throw AssertionError("invalid note identity must be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }
}
