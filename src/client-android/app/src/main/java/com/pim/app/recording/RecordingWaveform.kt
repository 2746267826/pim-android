package com.pim.app.recording

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

internal object RecordingWaveform {
    private const val WAV_HEADER_BYTES = 44L
    private const val WINDOW_SAMPLES = 96L
    private const val BUCKET_COUNT = 64

    fun peaks(
        session: RecordingSession,
        files: List<File>,
        bucketCount: Int = BUCKET_COUNT,
    ): List<Float> {
        require(bucketCount > 0)
        val byName = files.associateBy { it.name }
        val chunks = session.chunks
            .filter { it.samples > 0L }
            .sortedWith(compareBy({ it.segment }, { it.index }))
        val total = chunks.sumOf { it.samples }
        if (total <= 0L) return emptyList()
        val starts = LongArray(chunks.size)
        var cursor = 0L
        chunks.forEachIndexed { index, chunk ->
            starts[index] = cursor
            cursor += chunk.samples
        }
        return List(bucketCount) { bucket ->
            val sample = ((bucket + 0.5) * total / bucketCount)
                .toLong()
                .coerceIn(0L, total - 1)
            val index = starts.indexOfLast { it <= sample }
            val chunk = chunks[index]
            if (chunk.format == RecordingFormat.Opus) {
                val stored = chunk.waveformPeaks.orEmpty()
                if (stored.isEmpty()) return@List MIN_PEAK
                val chunkSample = sample - starts[index]
                val waveformSamples = chunk.samples.takeIf { chunk.sha256 != null }
                    ?: C12AudioPolicy.CHUNK_SAMPLES
                val localBucket = (chunkSample * stored.size / waveformSamples).toInt()
                    .coerceIn(0, stored.lastIndex)
                return@List stored[localBucket].coerceIn(MIN_PEAK, 1f)
            }
            val file = byName[chunk.fileName] ?: return@List MIN_PEAK
            runCatching { peakAt(file, sample - starts[index], chunk.samples) }
                .getOrDefault(MIN_PEAK)
                .coerceIn(MIN_PEAK, 1f)
        }
    }

    fun peaks(input: ShortArray, bucketCount: Int = BUCKET_COUNT): List<Float> {
        require(bucketCount > 0)
        if (input.isEmpty()) return List(bucketCount) { MIN_PEAK }
        val peaks = FloatArray(bucketCount)
        input.forEachIndexed { index, sample ->
            val bucket = (index.toLong() * bucketCount / input.size).toInt()
            peaks[bucket] = maxOf(peaks[bucket], abs(sample.toInt()) / 32768f)
        }
        return peaks.map { it.coerceIn(MIN_PEAK, 1f) }
    }

    private fun peakAt(file: File, sample: Long, totalSamples: Long): Float {
        RandomAccessFile(file, "r").use { input ->
            val available = ((input.length() - WAV_HEADER_BYTES) / 2)
                .coerceAtMost(totalSamples)
            if (available <= 0L) return 0f
            val count = minOf(WINDOW_SAMPLES, minOf(available, (totalSamples - sample).coerceAtLeast(0L)))
            if (count <= 0L) return 0f
            val start = (sample - count / 2).coerceIn(0L, available - count)
            input.seek(WAV_HEADER_BYTES + start * 2)
            val bytes = ByteArray((count * 2).toInt())
            input.readFully(bytes)
            var peak = 0
            var index = 0
            while (index + 1 < bytes.size) {
                val value = ((bytes[index + 1].toInt() shl 8) or (bytes[index].toInt() and 0xFF)).toShort().toInt()
                peak = maxOf(peak, abs(value))
                index += 2
            }
            return (peak / 32768f).coerceIn(0f, 1f)
        }
    }

    private const val MIN_PEAK = 0.04f
}
