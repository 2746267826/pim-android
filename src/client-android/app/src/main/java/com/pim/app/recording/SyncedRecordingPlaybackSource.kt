package com.pim.app.recording

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val ACTIVE_PLAYBACK_CACHE_LOCK_NAME = ".note-playback-active.lock"

internal data class SyncedRecordingAudioAsset(
    val chunk: RecordingChunk,
    val fileIndex: Int,
    val path: String,
    val sizeBytes: Long,
    val sha256: String,
)

/** Keeps only the active file and its successor in the temporary playback cache. */
internal class SyncedRecordingPlaybackSource(
    private val cacheRoot: File,
    assets: List<SyncedRecordingAudioAsset>,
    private val scope: CoroutineScope,
    private val download: suspend (SyncedRecordingAudioAsset, File) -> Unit,
) : RecordingPlaybackSource {
    private data class ChunkKey(val segment: Int, val index: Int)

    private class CachedFile {
        var file: File? = null
        var job: Job? = null
        val listeners = mutableListOf<(File?, String?) -> Unit>()
    }

    private val assets = assets.associateBy { ChunkKey(it.chunk.segment, it.chunk.index) }
    private val files = mutableMapOf<ChunkKey, CachedFile>()
    private var retained = emptySet<ChunkKey>()
    private var released = false
    private var useChannel: FileChannel? = null
    private var useLock: FileLock? = null
    private val lock = Any()

    init {
        val cacheParent = cacheRoot.parentFile
            ?: throw IllegalStateException("无法准备录音临时缓存")
        val channel = RandomAccessFile(File(cacheParent, ACTIVE_PLAYBACK_CACHE_LOCK_NAME), "rw").channel
        val activeLock = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        }
        if (activeLock == null) {
            channel.close()
            throw IllegalStateException("录音临时缓存正在使用")
        }
        useChannel = channel
        useLock = activeLock
        if (!cacheRoot.isDirectory && !cacheRoot.mkdirs() && !cacheRoot.isDirectory) {
            runCatching { activeLock.release() }
            runCatching { channel.close() }
            useLock = null
            useChannel = null
            throw IllegalStateException("无法准备录音临时缓存")
        }
    }

    override fun prepareWindow(current: RecordingChunk, next: RecordingChunk?, onCurrentReady: (File?, String?) -> Unit) {
        val currentKey = ChunkKey(current.segment, current.index)
        val nextKey = next?.let { ChunkKey(it.segment, it.index) }
        val keep = setOfNotNull(currentKey, nextKey)
        synchronized(lock) {
            if (released) {
                onCurrentReady(null, "已同步录音读取已取消")
                return
            }
            retained = keep
            files.keys.filterNot { it in keep }.toList().forEach { key ->
                files.remove(key)?.let { stale ->
                    stale.job?.cancel()
                    stale.file?.delete()
                    stale.listeners.clear()
                }
            }
        }
        request(currentKey, onCurrentReady)
        nextKey?.let { request(it, null) }
    }

    override fun release() {
        var channelToClose: FileChannel? = null
        var lockToRelease: FileLock? = null
        synchronized(lock) {
            if (released) return
            released = true
            files.values.forEach { entry ->
                entry.job?.cancel()
                entry.file?.delete()
                entry.listeners.clear()
            }
            files.clear()
            retained = emptySet()
            lockToRelease = useLock
            channelToClose = useChannel
            useLock = null
            useChannel = null
        }
        try {
            cacheRoot.deleteRecursively()
        } finally {
            runCatching { lockToRelease?.release() }
            runCatching { channelToClose?.close() }
        }
    }

    private fun request(key: ChunkKey, listener: ((File?, String?) -> Unit)?) {
        val asset = assets[key]
        if (asset == null) {
            listener?.invoke(null, "固定材料中缺少对应录音分块")
            return
        }
        var releasedBeforeLoad = false
        var entryToLoad: CachedFile? = null
        synchronized(lock) {
            if (released || key !in retained) {
                releasedBeforeLoad = true
            } else {
                val entry = files.getOrPut(key) { CachedFile() }
                listener?.let(entry.listeners::add)
                if (entry.job == null) entryToLoad = entry
            }
        }
        if (releasedBeforeLoad) {
            listener?.invoke(null, "已同步录音读取已取消")
        }
        entryToLoad?.let { startLoad(key, asset, it) }
    }

    private fun startLoad(key: ChunkKey, asset: SyncedRecordingAudioAsset, entry: CachedFile) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var partial: File? = null
            var complete: File? = null
            val result = try {
                withContext(Dispatchers.IO) {
                    val cached = synchronized(lock) {
                        entry.file?.takeIf { files[key] === entry && it.isFile }
                    }
                    if (cached != null && cached.matches(asset)) {
                        cached to null
                    } else {
                        cached?.delete()
                        synchronized(lock) {
                            if (files[key] === entry) entry.file = null
                        }
                        if (!cacheRoot.isDirectory && !cacheRoot.mkdirs() && !cacheRoot.isDirectory) {
                            throw IllegalStateException("无法准备录音临时缓存")
                        }
                        val extension = asset.path.substringAfterLast('.')
                        val token = UUID.randomUUID().toString()
                        val partialFile = File(cacheRoot, "$token.$extension.partial")
                        val completeFile = File(cacheRoot, "$token.$extension")
                        partial = partialFile
                        complete = completeFile
                        download(asset, partialFile)
                        require(partialFile.matches(asset)) { "已同步录音身份、长度或摘要校验失败" }
                        check(partialFile.renameTo(completeFile))
                        require(completeFile.matches(asset)) { "已同步录音身份、长度或摘要校验失败" }
                        completeFile to null
                    }
                }
            } catch (error: CancellationException) {
                partial?.delete()
                complete?.delete()
                throw error
            } catch (error: Exception) {
                partial?.delete()
                complete?.delete()
                null to (error.message ?: "已同步录音读取失败")
            }
            finishLoad(key, entry, result.first, result.second)
        }
        var start = false
        synchronized(lock) {
            if (released || files[key] !== entry || key !in retained) {
                job.cancel()
            } else if (entry.job == null) {
                entry.job = job
                start = true
            } else {
                job.cancel()
            }
        }
        if (start) job.start()
    }

    private fun finishLoad(key: ChunkKey, entry: CachedFile, downloaded: File?, problem: String?) {
        val listeners: List<(File?, String?) -> Unit>
        val available: File?
        val resultProblem: String?
        synchronized(lock) {
            if (released || files[key] !== entry || key !in retained) {
                downloaded?.delete()
                return
            }
            entry.job = null
            available = downloaded?.takeIf { it.isFile && it.length() == assets.getValue(key).sizeBytes }
            resultProblem = if (available == null) problem ?: "已同步录音缓存校验失败" else null
            entry.file = available
            listeners = entry.listeners.toList()
            entry.listeners.clear()
            if (available == null) files.remove(key)
        }
        listeners.forEach { it(available, resultProblem) }
    }

    private fun File.matches(asset: SyncedRecordingAudioAsset): Boolean {
        if (!isFile || length() != asset.sizeBytes) return false
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        return actual == asset.sha256
    }
}
