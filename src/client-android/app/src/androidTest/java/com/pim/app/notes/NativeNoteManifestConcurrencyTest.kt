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

            writerStore.setNoteManifestAfterFsyncHookForTest {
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
            writerStore.setNoteManifestAfterFsyncHookForTest(null)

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
}
