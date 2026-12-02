package com.pim.app.notes

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class NativeNoteManifestConcurrencyTest {
    @Test fun concurrentReaderKeepsOldRevisionAndDoesNotDeleteInFlightManifest() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "manifest-concurrency-${UUID.randomUUID()}")
        check(root.mkdirs()) { "Cannot create manifest concurrency root" }
        try {
            val writerStore = NoteFileStore(root)
            val readerStore = NoteFileStore(root)
            val first = NoteDocument.create().withTitle("old")
            writerStore.save(first)
            val second = first.withTitle("new").nextRevision()
            val writerPaused = CountDownLatch(1)
            val readerDone = CountDownLatch(1)
            val readerResult = AtomicReference<NoteDocument?>()
            val readerFailure = AtomicReference<Throwable?>()
            val newExistedAtReader = AtomicBoolean(false)

            writerStore.noteManifestAfterFsyncHookForTest = {
                writerPaused.countDown()
                check(readerDone.await(10, TimeUnit.SECONDS)) {
                    "Concurrent reader never finished while the writer was paused after fsync"
                }
            }
            val reader = Thread {
                try {
                    check(writerPaused.await(10, TimeUnit.SECONDS)) {
                        "Writer never reached fsync"
                    }
                    newExistedAtReader.set(File(root, "${first.id}/note.json.new").isFile)
                    readerResult.set(readerStore.read(first.id))
                } catch (failure: Throwable) {
                    readerFailure.set(failure)
                } finally {
                    readerDone.countDown()
                }
            }
            reader.start()

            var writerFailure: Throwable? = null
            try {
                writerStore.save(second)
            } catch (failure: Throwable) {
                writerFailure = failure
            }
            reader.join(10_000)
            writerStore.noteManifestAfterFsyncHookForTest = null

            assertNull("Writer must complete or fail clearly: $writerFailure", writerFailure)
            assertNull("Reader must not fail: ${readerFailure.get()}", readerFailure.get())
            assertTrue("The in-flight note.json.new must exist when the reader runs", newExistedAtReader.get())
            assertEquals("A concurrent reader must keep the committed old revision", first, readerResult.get())
            assertEquals("The writer must publish the new revision", second, writerStore.read(first.id))
            assertFalse("The committed manifest must not leave note.json.new behind", File(root, "${first.id}/note.json.new").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun confirmedBaseWinsOverStaleBackupOnReadReopenAndRetry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "manifest-stale-backup-${UUID.randomUUID()}")
        check(root.mkdirs()) { "Cannot create manifest stale-backup root" }
        try {
            val writer = NoteFileStore(root)
            val first = NoteDocument.create().withTitle("confirmed-original")
            writer.save(first)
            val folder = File(root, first.id)
            val manifest = File(folder, "note.json")
            val firstBytes = manifest.readBytes()
            val second = first.withTitle("confirmed-edited").nextRevision()
            writer.save(second)
            val secondBytes = manifest.readBytes()
            assertFalse(firstBytes.contentEquals(secondBytes))

            // Reproduce the API 26-29 finishWrite terminal state: the new base file is
            // committed, but the previous revision is still present in note.json.bak.
            val backup = File(folder, "note.json.bak")
            backup.writeBytes(firstBytes)
            assertArrayEquals(secondBytes, manifest.readBytes())

            val reopened = NoteFileStore(root)
            assertEquals("The confirmed base must win over a stale backup", second, reopened.read(first.id))
            assertEquals(second, reopened.readForCreate(first.id))
            val listed = reopened.entries().single { it.id == first.id }
            assertEquals(second.title, listed.title)
            assertFalse("A confirmed note must stay healthy while a stale backup is present", listed.damaged)
            assertArrayEquals(secondBytes, manifest.readBytes())
            assertTrue("The stale backup must remain visible until the retry retires it", backup.isFile)

            val third = second.withTitle("confirmed-third").nextRevision()
            reopened.save(third)
            assertFalse("A confirmed retry must retire the stale backup", backup.exists())
            assertEquals(third, NoteFileStore(root).read(first.id))

            // A legacy directory with no base file can still recover its last complete backup.
            check(manifest.delete())
            backup.writeBytes(firstBytes)
            assertEquals(first, NoteFileStore(root).read(first.id))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun emptyBaseWithCompleteBackupReadsBackupAndEntriesStayHealthy() =
        legacyInterruptedWriterRecoversCompleteBackup(ByteArray(0))

    @Test fun truncatedBaseWithCompleteBackupReadsBackupAndEntriesStayHealthy() =
        legacyInterruptedWriterRecoversCompleteBackup("{".toByteArray())

    private fun legacyInterruptedWriterRecoversCompleteBackup(baseBytes: ByteArray) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "manifest-interrupted-writer-${UUID.randomUUID()}")
        check(root.mkdirs()) { "Cannot create interrupted-writer root" }
        try {
            val complete = NoteDocument.create().withTitle("recoverable-backup")
            NoteFileStore(root).save(complete)
            val folder = File(root, complete.id)
            val manifest = File(folder, "note.json")
            val backup = File(folder, "note.json.bak")
            val completeBytes = manifest.readBytes()
            backup.writeBytes(completeBytes)
            manifest.writeBytes(baseBytes)
            assertArrayEquals("The interrupted base must be on disk", baseBytes, manifest.readBytes())

            val reopened = NoteFileStore(root)
            assertEquals(
                "A complete note.json.bak must be recovered through the normal read path",
                complete,
                reopened.read(complete.id),
            )
            val entry = reopened.entries().single { it.id == complete.id }
            assertFalse("A recoverable backup must not be listed as damaged", entry.damaged)
            assertEquals(complete.title, entry.title)
            assertArrayEquals("read(id) must not rewrite the interrupted base", baseBytes, manifest.readBytes())
            assertArrayEquals("read(id) must preserve the complete backup", completeBytes, backup.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

}
