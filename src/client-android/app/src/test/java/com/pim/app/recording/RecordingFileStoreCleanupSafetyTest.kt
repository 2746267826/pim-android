package com.pim.app.recording

import com.pim.app.TestPimApp
import java.io.File
import java.util.UUID
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecordingFileStoreCleanupSafetyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun corruptManifestIsUnavailableForCleanupAndItsDirectoryIsRetained() {
        val id = UUID.randomUUID().toString()
        val directory = File(temp.root, id).apply { check(mkdirs()) }
        File(directory, "manifest.json").writeText("{not-json", Charsets.UTF_8)

        val scan = RecordingFileStore(temp.root).archiveScan(recover = false)

        val archive = scan.archives.single { it.id == id }
        assertTrue(archive.damaged)
        assertTrue(archive.unavailable)
        assertTrue(id in requireNotNull(scan.retainIds))
    }

    @Test
    fun blockedManifestReadIsUnavailableInsteadOfAnEmptyRecordingSet() {
        val id = UUID.randomUUID().toString()
        File(temp.root, id).mkdirs()
        val store = RecordingFileStore(temp.root)
        store.manifestReadBlockedForTest = { it.name == id }

        val scan = store.archiveScan(recover = false)

        assertFalse(scan.archives.isEmpty())
        assertTrue(scan.archives.single { it.id == id }.unavailable)
        assertTrue(id in requireNotNull(scan.retainIds))
    }
}
