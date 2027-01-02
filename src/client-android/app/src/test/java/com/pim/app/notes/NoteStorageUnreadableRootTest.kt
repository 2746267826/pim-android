package com.pim.app.notes

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteStorageUnreadableRootTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun absentOrEmptyRootIsEmptyButExistingNonDirectoryRootFails() {
        val missing = File(temp.root, "missing")
        assertTrue(NoteFileStore(missing).entries().isEmpty())

        val empty = temp.newFolder("empty")
        assertTrue(NoteFileStore(empty).entries().isEmpty())

        val notDirectory = temp.newFile("not-a-directory")
        val error = assertThrows(IOException::class.java) {
            NoteFileStore(notDirectory).entries()
        }
        assertTrue(error.message.orEmpty().contains("directory", ignoreCase = true))
    }

    @Test fun fileStoreRejectsUnreadableListingAndRecoversSameInstanceWithoutChangingNoteBytes() {
        val root = temp.newFolder("notes")
        val store = NoteFileStore(root)
        val note = NoteDocument.create()
            .withTitle("不可枚举目录中的笔记")
            .withBlocks(listOf(markdownBlock("故障期间正文与材料必须保持原字节")))
        store.save(note)

        val manifest = File(root, "${note.id}/note.json")
        val manifestBytes = manifest.readBytes()
        val manifestKey = fileKey(manifest)
        val noteTreeDigest = treeDigest(File(root, note.id))
        val originalPermissions = requirePosixPermissions(root)

        makeUnlistable(root)
        try {
            val first = runCatching { store.entries() }.exceptionOrNull()
            val second = runCatching { store.entries() }.exceptionOrNull()
            assertTrue(
                "An unlistable root must throw, not look empty: $first",
                first is IOException || first is SecurityException,
            )
            assertTrue(
                "Every retry must actually hit storage: $second",
                second is IOException || second is SecurityException,
            )
            assertArrayEquals(manifestBytes, manifest.readBytes())
            assertEquals(manifestKey, fileKey(manifest))
        } finally {
            restorePermissions(root, originalPermissions)
        }

        assertEquals(listOf(NoteEntry(note.id, note.title)), store.entries())
        assertEquals(note, store.read(note.id))
        assertEquals(noteTreeDigest, treeDigest(File(root, note.id)))
        assertEquals(manifestKey, fileKey(manifest))
    }

    @Test fun repositoryKeepsFailedLoadUnloadedAndRetriesSameInstanceAfterPermissionRestore() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = File(app.noBackupFilesDir, "notes")
        val store = NoteFileStore(root)
        val note = NoteDocument.create()
            .withTitle("仓库首次读取失败后仍可恢复")
            .withBlocks(listOf(markdownBlock("原笔记正文必须原样读回")))
        store.save(note)

        val manifest = File(root, "${note.id}/note.json")
        val manifestBytes = manifest.readBytes()
        val manifestKey = fileKey(manifest)
        val noteTreeDigest = treeDigest(File(root, note.id))
        val originalPermissions = requirePosixPermissions(root)
        val repository = NoteRepository(app)

        try {
            makeUnlistable(root)
            repository.initialize()
            assertFalse(repository.state.value.loaded)
            assertTrue(repository.state.value.loadFailed)
            assertTrue(repository.state.value.entries.isEmpty())
            assertThrows(IllegalStateException::class.java) { repository.create() }
            assertArrayEquals(manifestBytes, manifest.readBytes())
            assertEquals(manifestKey, fileKey(manifest))

            repository.initialize()
            assertFalse(repository.state.value.loaded)
            assertTrue(repository.state.value.loadFailed)
            assertTrue(
                "Every retry must hit storage and stay recorded",
                repository.state.value.readFailures.count { it.scope == NoteLibraryReadScope.FirstRead } >= 2,
            )

            restorePermissions(root, originalPermissions)
            repository.initialize()
            assertTrue(repository.state.value.loaded)
            assertFalse(repository.state.value.loadFailed)
            assertEquals(note, repository.state.value.documents[note.id])
            assertEquals(note.title, repository.state.value.entries.single { it.id == note.id }.title)

            makeUnlistable(root)
            assertTrue(runCatching { runBlocking { repository.reload() } }.isFailure)
            assertTrue(repository.state.value.loaded)
            assertFalse(repository.state.value.loadFailed)
            assertNotNull(repository.state.value.refreshFailure)
            assertEquals(note, repository.state.value.documents[note.id])
            assertEquals(note.title, repository.state.value.entries.single { it.id == note.id }.title)
            assertArrayEquals(manifestBytes, manifest.readBytes())
            assertEquals(manifestKey, fileKey(manifest))

            restorePermissions(root, originalPermissions)
            repository.retryLoad()
            assertTrue(repository.state.value.loaded)
            assertFalse(repository.state.value.loadFailed)
            assertNull(repository.state.value.refreshFailure)
            assertEquals(note, repository.state.value.documents[note.id])
            assertEquals(noteTreeDigest, treeDigest(File(root, note.id)))
        } finally {
            restorePermissions(root, originalPermissions)
            File(root, note.id).deleteRecursively()
            deleteEditHistory(root, note.id)
        }
    }

    private fun requirePosixPermissions(root: File): Set<PosixFilePermission> {
        val permissions = runCatching { Files.getPosixFilePermissions(root.toPath()) }.getOrNull()
        assumeTrue("POSIX directory permissions are required for this test", permissions != null)
        return checkNotNull(permissions)
    }

    private fun makeUnlistable(root: File) {
        // Keep traversal for a known manifest path, but remove directory read so listFiles() returns null.
        Files.setPosixFilePermissions(root.toPath(), PosixFilePermissions.fromString("--x------"))
    }

    private fun restorePermissions(root: File, permissions: Set<PosixFilePermission>) {
        if (root.exists()) Files.setPosixFilePermissions(root.toPath(), permissions)
    }

    private fun deleteEditHistory(root: File, id: String) {
        File(root, ".edit-history/$id.json").delete()
        File(root, ".edit-history/$id.json.bak").delete()
    }

    private fun fileKey(file: File) =
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey().also {
            assertNotNull("The test filesystem must expose an inode/file key", it)
        }

    private fun treeDigest(directory: File): String = materialDigest(directory.walkTopDown()
        .filter { it.isFile }
        .sortedBy { it.relativeTo(directory).invariantSeparatorsPath }
        .joinToString("\n") { file ->
            val relative = file.relativeTo(directory).invariantSeparatorsPath
            "$relative|${file.length()}|${materialDigest(file.inputStream())}"
        })
}
