package com.pim.app.notes

import com.pim.app.TestPimApp
import com.pim.core.network.BoundUploadSession
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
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
    private val versionA = "22222222-2222-4222-8222-222222222222"
    private val versionB = "33333333-3333-4333-8333-333333333333"
    private val root get() = File(temp.root, "note-search-bindings")
    private val store get() = NoteSearchBindingStore(root)

    @Test
    fun bindingAndSyncedRevisionSurviveRepositoryRecreation() {
        store.bind(note, bindingA, syncedRevision = 3, syncedVersionId = versionA)

        val reopened = NoteSearchBindingStore(root).readRecord(note)
        assertEquals(bindingA, reopened?.binding)
        assertEquals(3L, checkNotNull(reopened).syncedRevision)
        assertEquals(versionA, checkNotNull(reopened).syncedVersionId)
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
    fun anotherVersionReplacesTheExactRevisionEvenWhenItIsLower() {
        val subject = store
        subject.bind(note, bindingA, syncedRevision = 5, syncedVersionId = versionA)
        subject.bind(note, bindingA, syncedRevision = 4, syncedVersionId = versionB)

        val record = checkNotNull(subject.readRecord(note))
        assertEquals(4L, record.syncedRevision)
        assertEquals(versionB, record.syncedVersionId)
    }

    @Test
    fun aVersionIdentityRequiresItsExactRevision() {
        try {
            store.bind(note, bindingA, syncedVersionId = versionA)
            throw AssertionError("version identity without a revision must fail")
        } catch (_: IllegalArgumentException) {
        }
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
