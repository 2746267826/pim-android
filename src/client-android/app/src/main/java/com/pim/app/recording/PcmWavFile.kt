package com.pim.app.recording

import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

internal sealed interface PcmWavRecovery {
    data class Recovered(val samples: Long) : PcmWavRecovery
    data object Corrupt : PcmWavRecovery
    data class Unavailable(val cause: Throwable) : PcmWavRecovery
}

internal sealed interface PcmWavAttributeResult {
    data object Regular : PcmWavAttributeResult
    data object Missing : PcmWavAttributeResult
    data object NotRegular : PcmWavAttributeResult
    data class Unavailable(val cause: Throwable) : PcmWavAttributeResult
}

internal class PcmWavFile(private val file: File) : Closeable {
    private val output: RandomAccessFile
    var samples: Long = 0
        private set

    init {
        check(file.createNewFile()) { "Audio file already exists" }
        output = RandomAccessFile(file, "rw")
        try { checkpoint() } catch (error: Exception) { output.close(); throw error }
    }

    fun append(input: ShortArray, offset: Int, count: Int) {
        require(offset >= 0 && count >= 0 && offset + count <= input.size)
        val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in offset until offset + count) bytes.putShort(input[i])
        output.seek(HEADER_BYTES + samples * 2)
        output.write(bytes.array())
        samples += count
    }

    fun checkpoint() {
        output.seek(0)
        output.write(header(samples * 2))
        output.fd.sync()
    }

    override fun close() {
        try { checkpoint() } finally { output.close() }
    }

    companion object {
        private const val HEADER_BYTES = 44L

        fun validate(file: File, samples: Long) {
            require(samples in 0..((Int.MAX_VALUE - 36L) / 2))
            RandomAccessFile(file, "r").use { input ->
                require(input.length() == HEADER_BYTES + samples * 2) { "WAV length disagrees with recording manifest" }
                val actual = ByteArray(HEADER_BYTES.toInt()).also { input.readFully(it) }
                require(actual.contentEquals(header(samples * 2))) { "WAV header disagrees with recording manifest" }
            }
        }

        // The payload is PCM, so process-death recovery needs no codec finalization.
        fun recover(
            file: File,
            attributeResultForTest: ((File) -> PcmWavAttributeResult?)? = null,
        ): PcmWavRecovery {
            val attributeResult = attributeResultForTest?.invoke(file)
                ?: readAttributes(file)
            when (attributeResult) {
                PcmWavAttributeResult.Regular -> Unit
                PcmWavAttributeResult.Missing,
                PcmWavAttributeResult.NotRegular -> return PcmWavRecovery.Corrupt
                is PcmWavAttributeResult.Unavailable ->
                    return PcmWavRecovery.Unavailable(attributeResult.cause)
            }
            val input = try {
                RandomAccessFile(file, "rw")
            } catch (error: FileNotFoundException) {
                return PcmWavRecovery.Unavailable(error)
            } catch (error: IOException) {
                return PcmWavRecovery.Unavailable(error)
            } catch (error: SecurityException) {
                return PcmWavRecovery.Unavailable(error)
            }
            var result: PcmWavRecovery = PcmWavRecovery.Unavailable(
                IOException("WAV recovery did not complete"),
            )
            try {
                result = try {
                    recoverOpenFile(input)
                } catch (error: IllegalArgumentException) {
                    PcmWavRecovery.Corrupt
                } catch (error: IOException) {
                    PcmWavRecovery.Unavailable(error)
                } catch (error: SecurityException) {
                    PcmWavRecovery.Unavailable(error)
                }
            } finally {
                try {
                    input.close()
                } catch (error: IOException) {
                    if (result !is PcmWavRecovery.Unavailable) {
                        result = PcmWavRecovery.Unavailable(error)
                    }
                }
            }
            return result
        }

        private fun readAttributes(file: File): PcmWavAttributeResult = try {
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            if (attributes.isRegularFile) PcmWavAttributeResult.Regular
            else PcmWavAttributeResult.NotRegular
        } catch (_: NoSuchFileException) {
            PcmWavAttributeResult.Missing
        } catch (error: IOException) {
            PcmWavAttributeResult.Unavailable(error)
        } catch (error: SecurityException) {
            PcmWavAttributeResult.Unavailable(error)
        }

        private fun recoverOpenFile(input: RandomAccessFile): PcmWavRecovery {
            require(input.length() >= HEADER_BYTES) { "Incomplete WAV header" }
            val actual = ByteArray(HEADER_BYTES.toInt()).also { input.readFully(it) }
            val expected = header(0)
            val fixedFields = (0..3) + (8..39)
            require(fixedFields.all { actual[it] == expected[it] }) { "Unsupported WAV format" }
            val bytes = (input.length() - HEADER_BYTES) / 2 * 2
            // A process can die halfway through writing the last 16-bit sample. Keep every
            // complete sample, but do not leave an orphan byte that would fail the stricter
            // material/upload validator later.
            if (input.length() != HEADER_BYTES + bytes) input.setLength(HEADER_BYTES + bytes)
            input.seek(0)
            input.write(header(bytes))
            input.fd.sync()
            return PcmWavRecovery.Recovered(bytes / 2)
        }

        private fun header(bytes: Long): ByteArray {
            require(bytes in 0..(Int.MAX_VALUE - 36).toLong())
            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII)); putInt((bytes + 36).toInt())
                put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); putInt(16)
                putShort(1); putShort(1); putInt(RecordingPolicy.SAMPLE_RATE)
                putInt(RecordingPolicy.SAMPLE_RATE * 2); putShort(2); putShort(16)
                put("data".toByteArray(Charsets.US_ASCII)); putInt(bytes.toInt())
            }.array()
        }
    }
}
