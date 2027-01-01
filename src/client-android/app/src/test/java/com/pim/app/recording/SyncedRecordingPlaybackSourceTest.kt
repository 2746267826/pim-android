package com.pim.app.recording

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class SyncedRecordingPlaybackSourceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun loadsOnlyTheCurrentAndNextOggChunkAndDropsThePreviousCacheEntry() = runBlocking {
        val chunks = listOf(
            asset(index = 1, bytes = byteArrayOf(1, 2, 3)),
            asset(index = 2, bytes = byteArrayOf(4, 5, 6, 7)),
            asset(index = 3, bytes = byteArrayOf(8, 9, 10, 11, 12)),
        )
        val requested = CopyOnWriteArrayList<Int>()
        val downloaded = chunks.associate { it.chunk.index to CompletableDeferred<Unit>() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cacheRoot = temp.newFolder("synced-playback")
        val source = SyncedRecordingPlaybackSource(cacheRoot, chunks, scope) { item, destination ->
            requested += item.chunk.index
            destination.writeBytes(itemBytes(item.chunk.index))
            downloaded.getValue(item.chunk.index).complete(Unit)
        }
        assertTrue(File(cacheRoot.parentFile, ACTIVE_PLAYBACK_CACHE_LOCK_NAME).isFile)

        try {
            val firstReady = CompletableDeferred<Pair<File?, String?>>()
            source.prepareWindow(chunks[0].chunk, chunks[1].chunk) { file, problem ->
                firstReady.complete(file to problem)
            }
            val first = firstReady.await()
            assertNotNull(first.first)
            assertNull(first.second)
            downloaded.getValue(1).await()
            downloaded.getValue(2).await()
            assertEquals(setOf(1, 2), requested.toSet())

            val secondReady = CompletableDeferred<Pair<File?, String?>>()
            source.prepareWindow(chunks[1].chunk, chunks[2].chunk) { file, problem ->
                secondReady.complete(file to problem)
            }
            val second = secondReady.await()
            assertNotNull(second.first)
            assertNull(second.second)
            downloaded.getValue(3).await()
            assertEquals(setOf(1, 2, 3), requested.toSet())

            val thirdReady = CompletableDeferred<Pair<File?, String?>>()
            source.prepareWindow(chunks[2].chunk, null) { file, problem ->
                thirdReady.complete(file to problem)
            }
            val third = thirdReady.await()
            assertNotNull(third.first)
            assertNull(third.second)
            assertEquals(1, cacheRoot.listFiles()?.count { it.isFile && it.name != ".in-use" })
        } finally {
            source.release()
            scope.cancel()
        }
        assertFalse(cacheRoot.exists())
    }

    @Test fun rejectsDownloadedAudioWithIncorrectLengthOrSha256() = runBlocking {
        assertDownloadRejected(expectedBytes = byteArrayOf(1, 2, 3), downloadedBytes = byteArrayOf(1, 2))
        assertDownloadRejected(expectedBytes = byteArrayOf(1, 2, 3), downloadedBytes = byteArrayOf(3, 2, 1))
    }

    @Test fun revalidatesCachedAudioBeforeReusingIt() = runBlocking {
        val asset = asset(index = 1, bytes = byteArrayOf(1, 2, 3))
        val requested = CopyOnWriteArrayList<Int>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cacheRoot = temp.newFolder()
        val source = SyncedRecordingPlaybackSource(cacheRoot, listOf(asset), scope) { item, destination ->
            requested += item.chunk.index
            destination.writeBytes(byteArrayOf(1, 2, 3))
        }

        try {
            val firstReady = CompletableDeferred<Pair<File?, String?>>()
            source.prepareWindow(asset.chunk, null) { file, problem -> firstReady.complete(file to problem) }
            val first = firstReady.await()
            assertNotNull(first.first)
            assertNull(first.second)

            checkNotNull(first.first).writeBytes(byteArrayOf(3, 2, 1))
            val secondReady = CompletableDeferred<Pair<File?, String?>>()
            source.prepareWindow(asset.chunk, null) { file, problem -> secondReady.complete(file to problem) }
            val second = secondReady.await()

            assertNotNull(second.first)
            assertNull(second.second)
            assertEquals(2, requested.size)
            assertEquals(listOf<Byte>(1, 2, 3), checkNotNull(second.first).readBytes().toList())
        } finally {
            source.release()
            scope.cancel()
        }
    }

    private suspend fun assertDownloadRejected(expectedBytes: ByteArray, downloadedBytes: ByteArray) {
        val asset = asset(index = 1, bytes = expectedBytes)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cacheRoot = temp.newFolder()
        val source = SyncedRecordingPlaybackSource(cacheRoot, listOf(asset), scope) { _, destination ->
            destination.writeBytes(downloadedBytes)
        }
        val ready = CompletableDeferred<Pair<File?, String?>>()

        try {
            source.prepareWindow(asset.chunk, null) { file, problem -> ready.complete(file to problem) }
            val result = ready.await()
            assertNull(result.first)
            assertEquals("已同步录音身份、长度或摘要校验失败", result.second)
            assertEquals(0, cacheRoot.listFiles()?.count { it.name != ".in-use" } ?: 0)
        } finally {
            source.release()
            scope.cancel()
        }
    }

    private fun asset(index: Int, bytes: ByteArray) = SyncedRecordingAudioAsset(
        chunk = RecordingChunk(segment = 1, index = index, samples = 16_000L),
        fileIndex = index - 1,
        path = "recordings/$RECORDING_ID/s0001-c%06d.ogg".format(index),
        sizeBytes = bytes.size.toLong(),
        sha256 = bytes.sha256(),
    )

    private fun itemBytes(index: Int): ByteArray = when (index) {
        1 -> byteArrayOf(1, 2, 3)
        2 -> byteArrayOf(4, 5, 6, 7)
        else -> byteArrayOf(8, 9, 10, 11, 12)
    }

    private fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(this)
        .joinToString("") { "%02x".format(it) }

    companion object {
        private const val RECORDING_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    }
}
