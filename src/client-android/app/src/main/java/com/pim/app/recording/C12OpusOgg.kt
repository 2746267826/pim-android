package com.pim.app.recording

import android.util.AtomicFile
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal object C12AudioPolicy {
    const val SAMPLE_RATE = RecordingPolicy.SAMPLE_RATE
    const val CHANNELS = 1
    const val BITRATE = 24_000
    const val OPUS_CLOCK_RATE = 48_000
    const val PCM_TO_OPUS_CLOCK = OPUS_CLOCK_RATE / SAMPLE_RATE
    const val CHECKPOINT_SECONDS = 15L
    const val CHUNK_SECONDS = 60L
    const val CHECKPOINT_SAMPLES = SAMPLE_RATE * CHECKPOINT_SECONDS
    const val CHUNK_SAMPLES = SAMPLE_RATE * CHUNK_SECONDS
    const val MAX_RECOVERY_PAD_SAMPLES = CHECKPOINT_SAMPLES
    const val MAX_OGG_PAGE_BYTES = 27 + 255 + 255 * 255
}

/** Maps the encoder's untrimmed granule endpoint through pre-skip and tail padding to PCM. */
internal data class OpusPcmTiming(
    val preSkip48k: Long,
    val encodedGranulePosition48k: Long,
    val tailPadding48k: Long = 0,
) {
    init {
        require(preSkip48k >= 0)
        require(encodedGranulePosition48k >= preSkip48k)
        require(tailPadding48k >= 0)
        require(tailPadding48k <= encodedGranulePosition48k - preSkip48k)
    }

    val audibleClockSamples48k: Long
        get() = encodedGranulePosition48k - preSkip48k - tailPadding48k

    fun pcmSamples(): Long {
        require(audibleClockSamples48k % C12AudioPolicy.PCM_TO_OPUS_CLOCK == 0L) {
            "Ogg granule position is not aligned to the 16 kHz PCM timeline"
        }
        return audibleClockSamples48k / C12AudioPolicy.PCM_TO_OPUS_CLOCK
    }

    fun pcmOffsetForGranule(granulePosition48k: Long): Long {
        require(granulePosition48k >= preSkip48k)
        val audible = granulePosition48k - preSkip48k
        require(audible % C12AudioPolicy.PCM_TO_OPUS_CLOCK == 0L) {
            "Ogg granule position cannot map exactly to a PCM sample"
        }
        return audible / C12AudioPolicy.PCM_TO_OPUS_CLOCK
    }
}

internal data class OggPage(
    val offset: Long,
    val endOffset: Long,
    val headerType: Int,
    val granulePosition: Long,
    val serialNumber: Long,
    val sequenceNumber: Long,
    val segmentTable: ByteArray,
    val body: ByteArray,
) {
    val isContinued: Boolean get() = headerType and 0x01 != 0
    val isBeginningOfStream: Boolean get() = headerType and 0x02 != 0
    val isEndOfStream: Boolean get() = headerType and 0x04 != 0
}

internal data class OggScanResult(
    val pages: List<OggPage>,
    val validBytes: Int,
    val trailingBytes: Int,
    val malformedTail: Boolean,
) {
    val isComplete: Boolean get() = trailingBytes == 0 && !malformedTail
}

internal object OggPageScanner {
    fun scan(bytes: ByteArray): OggScanResult {
        val pages = mutableListOf<OggPage>()
        var offset = 0
        var serial: Long? = null
        var expectedSequence = 0L
        var malformedTail = false
        while (offset < bytes.size) {
            if (bytes.size - offset < 27) break
            if (!bytes.copyOfRange(offset, offset + 4).contentEquals(byteArrayOf(0x4f, 0x67, 0x67, 0x53))) {
                malformedTail = true
                break
            }
            val segmentCount = bytes[offset + 26].toInt() and 0xff
            if (bytes.size - offset < 27 + segmentCount) break
            val bodyLength = (0 until segmentCount).sumOf { bytes[offset + 27 + it].toInt() and 0xff }
            val pageLength = 27 + segmentCount + bodyLength
            if (bytes.size - offset < pageLength) break
            val page = bytes.copyOfRange(offset, offset + pageLength)
            if (page[4].toInt() != 0 || page[5].toInt() and 0xf8 != 0 || !validCrc(page)) {
                malformedTail = true
                break
            }
            val pageSerial = uint32(page, 14)
            val pageSequence = uint32(page, 18)
            if (serial == null) serial = pageSerial
            if (pageSerial != serial || pageSequence != expectedSequence) {
                malformedTail = true
                break
            }
            val pageGranule = longLittleEndian(page, 6)
            if (pageGranule < 0 && pageGranule != -1L) {
                malformedTail = true
                break
            }
            val segmentTable = page.copyOfRange(27, 27 + segmentCount)
            val body = page.copyOfRange(27 + segmentCount, page.size)
            pages += OggPage(
                offset = offset.toLong(),
                endOffset = (offset + pageLength).toLong(),
                headerType = page[5].toInt() and 0xff,
                granulePosition = pageGranule,
                serialNumber = pageSerial,
                sequenceNumber = pageSequence,
                segmentTable = segmentTable,
                body = body,
            )
            offset += pageLength
            expectedSequence++
        }
        return OggScanResult(
            pages = pages,
            validBytes = offset,
            trailingBytes = bytes.size - offset,
            malformedTail = malformedTail,
        )
    }

    fun recoverToCheckpoint(file: File, checkpoint: C12OggCheckpoint): OggScanResult {
        require(checkpoint.schemaVersion == 1 && checkpoint.fileName == file.name.removeSuffix(".partial"))
        require(file.length() <= MAX_RECOVERABLE_FILE_BYTES) { "Ogg recovery file exceeds the supported size" }
        require(checkpoint.byteCount in 1..file.length() && checkpoint.byteCount <= Int.MAX_VALUE)
        require(checkpoint.pcmSamples >= 0 && checkpoint.pageSequence > 0)
        val prefix = file.readBytes().copyOf(checkpoint.byteCount.toInt())
        val result = scan(prefix)
        require(result.isComplete && result.validBytes == prefix.size)
        require(result.pages.size.toLong() == checkpoint.pageSequence)
        val lastGranule = result.pages.last().granulePosition
        if (checkpoint.pcmSamples == 0L) {
            require(result.pages.size == 2 && lastGranule == 0L)
        } else {
            require(lastGranule == checkpoint.encodedGranulePosition48k - checkpoint.tailPadding48k)
            require(
                OpusPcmTiming(
                    checkpoint.preSkip48k,
                    checkpoint.encodedGranulePosition48k,
                    checkpoint.tailPadding48k,
                ).pcmSamples() == checkpoint.pcmSamples,
            )
        }
        if (file.length() != checkpoint.byteCount) {
            RandomAccessFile(file, "rw").use { output ->
                output.setLength(checkpoint.byteCount)
                output.fd.sync()
            }
        }
        return result
    }

    fun markEndOfStream(file: File) {
        val bytes = file.readBytes()
        val scan = scan(bytes)
        require(scan.isComplete && scan.pages.size >= 3 && scan.pages.last().granulePosition >= 0)
        val last = scan.pages.last()
        val page = bytes.copyOfRange(last.offset.toInt(), last.endOffset.toInt())
        page[5] = (page[5].toInt() or 0x04).toByte()
        page[22] = 0
        page[23] = 0
        page[24] = 0
        page[25] = 0
        putUInt(page, 22, oggCrc(page))
        RandomAccessFile(file, "rw").use { output ->
            output.seek(last.offset)
            output.write(page)
            output.fd.sync()
        }
    }

    private fun validCrc(page: ByteArray): Boolean {
        val expected = uint32(page, 22)
        val copy = page.copyOf()
        copy[22] = 0
        copy[23] = 0
        copy[24] = 0
        copy[25] = 0
        return oggCrc(copy) == expected
    }

    internal fun oggCrc(bytes: ByteArray): Long {
        var crc = 0
        for (byte in bytes) {
            crc = crc xor ((byte.toInt() and 0xff) shl 24)
            repeat(8) {
                crc = if (crc < 0) (crc shl 1) xor 0x04c11db7 else crc shl 1
            }
        }
        return crc.toLong() and 0xffffffffL
    }

    private fun uint32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)

    private fun longLittleEndian(bytes: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(bytes, offset, Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).long

    private fun putUInt(bytes: ByteArray, offset: Int, value: Long) {
        for (index in 0..3) bytes[offset + index] = (value ushr (index * 8)).toByte()
    }

    private const val MAX_RECOVERABLE_FILE_BYTES = 64L * 1024 * 1024
}

internal object OggPacketAssembler {
    fun packets(pages: List<OggPage>): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var pending = ByteArray(0)
        for (page in pages) {
            require(page.isContinued == pending.isNotEmpty()) {
                "Ogg packet continuation does not match the preceding page"
            }
            var bodyOffset = 0
            for (lace in page.segmentTable) {
                val size = lace.toInt() and 0xff
                pending += page.body.copyOfRange(bodyOffset, bodyOffset + size)
                bodyOffset += size
                if (size < 255) {
                    result += pending
                    pending = ByteArray(0)
                }
            }
            require(bodyOffset == page.body.size)
        }
        require(pending.isEmpty()) { "Ogg ended in the middle of a packet" }
        return result
    }
}

internal data class OpusHead(
    val preSkip48k: Long,
    val inputSampleRate: Long,
    val channels: Int,
    val mappingFamily: Int,
)

internal data class OpusTags(val vendor: String, val encoderVersion: String)

internal object OpusOggFile {
    fun validate(file: File, chunk: RecordingChunk) {
        val actual = reconcile(file, chunk, checkpoint = null)
        require(actual.samples == chunk.samples) {
            "Ogg timing disagrees with the recording manifest"
        }
        require(chunk.preSkip48k == null || actual.preSkip48k == chunk.preSkip48k)
        require(chunk.granulePosition48k == null || actual.granulePosition48k == chunk.granulePosition48k)
        require(chunk.tailPadding48k == null || actual.tailPadding48k == chunk.tailPadding48k)
    }

    fun reconcile(file: File, chunk: RecordingChunk, checkpoint: C12OggCheckpoint?): RecordingChunk {
        require(chunk.format == RecordingFormat.Opus) { "Only Opus chunks use Ogg validation" }
        require(chunk.codec == null || chunk.codec == "opus")
        require(chunk.container == null || chunk.container == "ogg")
        require(chunk.mimeType == null || chunk.mimeType == "audio/ogg")
        require(chunk.bitrate == null || chunk.bitrate == C12AudioPolicy.BITRATE)
        require(file.isFile && file.length() <= 64L * 1024 * 1024) { "Invalid Opus file" }
        require(checkpoint == null ||
            (checkpoint.fileName == file.name.removeSuffix(".partial") && checkpoint.byteCount == file.length())) {
            "Ogg checkpoint does not identify this complete file"
        }
        val scan = OggPageScanner.scan(file.readBytes())
        require(scan.isComplete && scan.pages.isNotEmpty()) { "Ogg stream is incomplete" }
        require(scan.pages.first().isBeginningOfStream && scan.pages.last().isEndOfStream) {
            "Ogg stream is missing BOS or EOS"
        }
        require(scan.pages.first().granulePosition == 0L) { "Ogg OpusHead granule must be zero" }
        require(scan.pages.count { it.isBeginningOfStream } == 1 && scan.pages.drop(1).none { it.isBeginningOfStream })
        require(scan.pages.dropLast(1).none { it.isEndOfStream })
        var previousGranule = 0L
        scan.pages.drop(1).forEach { page ->
            if (page.granulePosition >= 0L) {
                require(page.granulePosition >= previousGranule) { "Ogg granule positions must not decrease" }
                previousGranule = page.granulePosition
            }
        }
        val packets = OggPacketAssembler.packets(scan.pages)
        require(packets.size >= 3) { "Ogg Opus stream is missing headers or audio" }
        val head = parseHead(packets[0])
        val tags = parseTags(packets[1])
        require(head.channels == C12AudioPolicy.CHANNELS)
        require(head.inputSampleRate == C12AudioPolicy.SAMPLE_RATE.toLong())
        require(head.mappingFamily == 0)
        val finalGranule = scan.pages.last().granulePosition
        require(finalGranule >= 0)
        val digest = sha256(file)
        chunk.sha256?.let { expected -> require(expected.equals(digest, ignoreCase = true)) }
        val tailPadding = chunk.tailPadding48k
            ?: checkpoint?.takeIf {
                it.fileName == file.name.removeSuffix(".partial") && it.byteCount <= file.length()
            }?.tailPadding48k
            ?: 0L
        val encodedGranulePosition = Math.addExact(finalGranule, tailPadding)
        val samples = OpusPcmTiming(head.preSkip48k, encodedGranulePosition, tailPadding).pcmSamples()
        val checkpointAtFileEnd = checkpoint?.takeIf {
            it.fileName == file.name.removeSuffix(".partial") && it.byteCount == file.length()
        }
        checkpointAtFileEnd?.let {
            require(it.pcmSamples == samples)
            require(it.encodedGranulePosition48k == encodedGranulePosition)
            require(it.preSkip48k == head.preSkip48k)
            require(it.tailPadding48k == tailPadding)
        }
        if (chunk.samples > 0L && checkpointAtFileEnd == null) require(chunk.samples == samples) {
            "Ogg timing disagrees with the committed PCM sample count"
        }
        require(chunk.preSkip48k == null || chunk.preSkip48k == head.preSkip48k)
        require(chunk.granulePosition48k == null || chunk.granulePosition48k == finalGranule)
        require(chunk.tailPadding48k == null || chunk.tailPadding48k == tailPadding)
        require(chunk.encoderVersion == null || chunk.encoderVersion == tags.encoderVersion)
        return chunk.copy(
            samples = samples,
            codec = chunk.codec ?: "opus",
            container = chunk.container ?: "ogg",
            mimeType = chunk.mimeType ?: "audio/ogg",
            bitrate = chunk.bitrate ?: C12AudioPolicy.BITRATE,
            encoderVersion = chunk.encoderVersion ?: tags.encoderVersion,
            preSkip48k = head.preSkip48k,
            granulePosition48k = finalGranule,
            tailPadding48k = tailPadding,
            sha256 = digest,
        )
    }

    fun parseHead(packet: ByteArray): OpusHead {
        require(packet.size >= 19 && packet.copyOfRange(0, 8).contentEquals("OpusHead".toByteArray())) {
            "Ogg stream does not start with OpusHead"
        }
        require(packet[8].toInt() == 1) { "Unsupported OpusHead version" }
        val channels = packet[9].toInt() and 0xff
        val preSkip = unsignedShort(packet, 10).toLong()
        val inputRate = uint32(packet, 12)
        val mappingFamily = packet[18].toInt() and 0xff
        if (mappingFamily == 0) require(packet.size == 19) { "Mapping Family 0 OpusHead must be 19 bytes" }
        return OpusHead(preSkip, inputRate, channels, mappingFamily)
    }

    fun parseTags(packet: ByteArray): OpusTags {
        require(packet.size >= 16 && packet.copyOfRange(0, 8).contentEquals("OpusTags".toByteArray())) {
            "Ogg stream is missing OpusTags"
        }
        var offset = 8
        val vendorSize = uint32(packet, offset)
        offset += 4
        require(vendorSize <= packet.size - offset)
        val vendor = packet.copyOfRange(offset, offset + vendorSize.toInt()).toString(Charsets.UTF_8)
        offset += vendorSize.toInt()
        require(packet.size - offset >= 4)
        val commentCount = uint32(packet, offset)
        offset += 4
        require(commentCount <= 4096)
        repeat(commentCount.toInt()) {
            require(packet.size - offset >= 4)
            val commentSize = uint32(packet, offset)
            offset += 4
            require(commentSize <= packet.size - offset)
            offset += commentSize.toInt()
        }
        require(offset == packet.size) { "OpusTags packet has trailing bytes" }
        val prefix = "PIM Android Opus "
        require(vendor.startsWith(prefix)) { "Opus encoder vendor is not recognized" }
        val version = vendor.removePrefix(prefix)
        require(version.isNotBlank()) { "Opus encoder version is missing" }
        return OpusTags(vendor, version)
    }

    private fun sha256(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun unsignedShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun uint32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)
}

internal data class C12EncodedPacket(val bytes: ByteArray, val granulePosition48k: Long)

internal data class C12OpusFinalization(
    val packets: List<C12EncodedPacket>,
    val encodedGranulePosition48k: Long,
    val tailPadding48k: Long,
)

/** The only codec boundary. Platform and bundled encoders both implement this interface. */
internal interface C12OpusEncoder : Closeable {
    val version: String
    val sampleRate: Int
    val channels: Int
    val bitrate: Int
    val headersReady: Boolean get() = true
    val preSkip48k: Long
    fun encode(input: ShortArray, offset: Int, count: Int): List<C12EncodedPacket>
    fun flushPending(): List<C12EncodedPacket>
    fun finish(): C12OpusFinalization
}

internal object OpusPacketDuration {
    private const val MAX_PACKET_DURATION48K = 5_760L

    fun samples48k(packet: ByteArray): Long {
        require(packet.isNotEmpty()) { "Opus packet is empty" }
        val config = (packet[0].toInt() and 0xff) ushr 3
        val frameDuration48k = when {
            config < 12 -> when (config and 3) {
                0 -> 480L
                1 -> 960L
                2 -> 1_920L
                else -> 2_880L
            }
            config < 16 -> if ((config and 1) == 0) 480L else 960L
            else -> when (config and 3) {
                0 -> 120L
                1 -> 240L
                2 -> 480L
                else -> 960L
            }
        }
        val frameCount = when (packet[0].toInt() and 3) {
            0 -> 1
            1, 2 -> 2
            else -> {
                require(packet.size >= 2) { "Opus packet is missing its frame count" }
                packet[1].toInt() and 0x3f
            }
        }
        require(frameCount > 0) { "Opus packet contains no frames" }
        return (frameDuration48k * frameCount).also {
            require(it <= MAX_PACKET_DURATION48K) { "Opus packet duration exceeds 120 ms" }
        }
    }
}

internal class OpusOggMuxer(
    private val output: RandomAccessFile,
    private val serialNumber: Long = UUID.randomUUID().mostSignificantBits and 0xffffffffL,
) {
    private var nextSequence = 0L

    fun writeHeaders(preSkip48k: Long, encoderVersion: String) {
        require(preSkip48k in 0..0xffffL)
        writePacket(opusHead(preSkip48k), 0L, 0x02)
        writePacket(opusTags(encoderVersion), 0L, 0)
    }

    fun writeAudio(packet: C12EncodedPacket) {
        require(packet.bytes.isNotEmpty())
        require(packet.granulePosition48k >= 0)
        writePacket(packet.bytes, packet.granulePosition48k, 0)
    }

    fun markEndOfStream(granulePosition48k: Long) {
        require(lastPageOffset >= 0) { "Ogg stream has no page" }
        require(granulePosition48k >= 0L)
        val end = output.length()
        output.seek(lastPageOffset)
        val page = ByteArray(lastPageLength)
        output.readFully(page)
        page[5] = (page[5].toInt() or 0x04).toByte()
        putLong(page, 6, granulePosition48k)
        page[22] = 0
        page[23] = 0
        page[24] = 0
        page[25] = 0
        putUInt(page, 22, OggPageScanner.oggCrc(page))
        output.seek(lastPageOffset)
        output.write(page)
        output.seek(end)
    }

    fun sequenceNumber(): Long = nextSequence

    private fun writePacket(packet: ByteArray, granulePosition: Long, headerType: Int) {
        require(packet.size <= 255 * 255) { "Opus packet exceeds one Ogg page" }
        val segmentCount = if (packet.isEmpty() || packet.size % 255 == 0) packet.size / 255 + 1 else (packet.size + 254) / 255
        require(segmentCount in 1..255)
        val page = ByteArray(27 + segmentCount + packet.size)
        require(page.size <= C12AudioPolicy.MAX_OGG_PAGE_BYTES)
        "OggS".toByteArray(Charsets.US_ASCII).copyInto(page)
        page[4] = 0
        page[5] = headerType.toByte()
        putLong(page, 6, granulePosition)
        putUInt(page, 14, serialNumber)
        putUInt(page, 18, nextSequence)
        page[26] = segmentCount.toByte()
        var packetOffset = 0
        for (index in 0 until segmentCount) {
            val remaining = packet.size - packetOffset
            val length = if (index == segmentCount - 1 && remaining == 0) 0 else minOf(255, remaining)
            page[27 + index] = length.toByte()
            if (length > 0) {
                packet.copyInto(page, 27 + segmentCount + packetOffset, packetOffset, packetOffset + length)
                packetOffset += length
            }
        }
        val crc = OggPageScanner.oggCrc(page)
        putUInt(page, 22, crc)
        lastPageOffset = output.filePointer
        lastPageLength = page.size
        output.write(page)
        nextSequence++
    }

    private var lastPageOffset = -1L
    private var lastPageLength = 0

    private fun opusHead(preSkip48k: Long): ByteArray = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("OpusHead".toByteArray(Charsets.US_ASCII))
        put(1)
        put(C12AudioPolicy.CHANNELS.toByte())
        putShort(preSkip48k.toInt().toShort())
        putInt(C12AudioPolicy.SAMPLE_RATE)
        putShort(0)
        put(0)
    }.array()

    private fun opusTags(encoderVersion: String): ByteArray {
        val vendor = "PIM Android Opus $encoderVersion".toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(8 + 4 + vendor.size + 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusTags".toByteArray(Charsets.US_ASCII))
            putInt(vendor.size)
            put(vendor)
            putInt(0)
        }.array()
    }

    private fun putUInt(bytes: ByteArray, offset: Int, value: Long) {
        require(value in 0..0xffffffffL)
        for (index in 0..3) bytes[offset + index] = (value ushr (index * 8)).toByte()
    }

    private fun putLong(bytes: ByteArray, offset: Int, value: Long) {
        for (index in 0..7) bytes[offset + index] = (value ushr (index * 8)).toByte()
    }
}

@Serializable
internal data class C12OggCheckpoint(
    val fileName: String,
    val byteCount: Long,
    val pcmSamples: Long,
    val encodedGranulePosition48k: Long,
    val preSkip48k: Long,
    val tailPadding48k: Long = 0,
    val pageSequence: Long,
    val schemaVersion: Int = 1,
)

internal class C12OggCheckpointJournal(private val file: File) {
    private val json = Json { encodeDefaults = true }

    fun write(value: C12OggCheckpoint) {
        val bytes = json.encodeToString(value).toByteArray(Charsets.UTF_8)
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            runCatching { atomic.failWrite(stream) }
            throw error
        }
        require(atomic.readFully().contentEquals(bytes)) { "Ogg checkpoint was not committed" }
    }

    fun read(): C12OggCheckpoint = json.decodeFromString(AtomicFile(file).readFully().toString(Charsets.UTF_8))

    fun readOrNull(): C12OggCheckpoint? = runCatching { read() }.getOrNull()
}

internal class PcmRecoveryPad(
    private val file: File,
    private val maxSamples: Long = C12AudioPolicy.MAX_RECOVERY_PAD_SAMPLES.toLong(),
) {
    init { require(maxSamples > 0) }

    val startSample: Long
        get() {
            if (!file.isFile || file.length() == 0L) return 0L
            require(file.length() >= HEADER_BYTES) { "PCM recovery pad header is incomplete" }
            RandomAccessFile(file, "r").use { input ->
                val header = ByteArray(HEADER_BYTES.toInt())
                input.readFully(header)
                require(header.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
                    "PCM recovery pad header is invalid"
                }
                return ByteBuffer.wrap(header, MAGIC.size, Long.SIZE_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .long
                    .also { require(it >= 0L) }
            }
        }

    val samples: Long
        get() {
            if (!file.isFile) return 0
            if (file.length() == 0L) return 0
            require(file.length() >= HEADER_BYTES) { "PCM recovery pad header is incomplete" }
            startSample
            val sampleBytes = file.length() - HEADER_BYTES
            require(sampleBytes % 2 == 0L) { "PCM recovery pad has an incomplete sample" }
            val value = sampleBytes / 2
            require(value <= maxSamples) { "PCM recovery pad exceeds the 15 second limit" }
            return value
        }

    fun append(input: ShortArray, offset: Int, count: Int, startSample: Long = nextSample) {
        require(offset >= 0 && offset <= input.size && count > 0 && count <= input.size - offset)
        require(startSample >= 0)
        require(samples + count <= maxSamples) { "PCM recovery pad exceeds the 15 second limit" }
        check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
        RandomAccessFile(file, "rw").use { output ->
            if (output.length() == 0L) {
                writeHeader(output, startSample)
            } else {
                require(startSample == this.startSample + samples) {
                    "PCM recovery pad is not contiguous with the encoder input"
                }
            }
            output.seek(output.length())
            val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (index in offset until offset + count) bytes.putShort(input[index])
            output.write(bytes.array())
            output.fd.sync()
        }
    }

    fun read(): ShortArray {
        val count = samples
        require(count <= Int.MAX_VALUE)
        if (!file.isFile || count == 0L) return ShortArray(0)
        val bytes = ByteArray(Math.toIntExact(count * 2))
        RandomAccessFile(file, "r").use { input ->
            input.seek(HEADER_BYTES)
            input.readFully(bytes)
        }
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().let { buffer ->
            ShortArray(buffer.remaining()).also { buffer.get(it) }
        }
    }

    fun clear() {
        if (file.exists() && !file.delete()) throw IOException("Cannot clear PCM recovery pad")
    }

    fun trimPrefix(sampleCount: Long) {
        require(sampleCount in 0..samples)
        if (sampleCount == 0L) return
        if (sampleCount == samples) { clear(); return }
        val temporary = File(file.parentFile, "." + file.name + "." + UUID.randomUUID() + ".pending")
        try {
            val nextStartSample = Math.addExact(startSample, sampleCount)
            val remainingSamples = samples - sampleCount
            val remainingBytes = ByteArray(Math.toIntExact(remainingSamples * 2))
            RandomAccessFile(file, "r").use { input ->
                input.seek(HEADER_BYTES + sampleCount * 2)
                input.readFully(remainingBytes)
                RandomAccessFile(temporary, "rw").use { output ->
                    writeHeader(output, nextStartSample)
                    output.write(remainingBytes)
                    output.fd.sync()
                }
            }
            check(temporary.renameTo(file)) { "Cannot replace PCM recovery pad" }
        } finally { temporary.delete() }
    }

    fun discardThrough(sampleExclusive: Long) {
        require(sampleExclusive >= 0L)
        if (!file.isFile || file.length() == 0L) return
        val start = startSample
        val end = Math.addExact(start, samples)
        when {
            sampleExclusive <= start -> Unit
            sampleExclusive >= end -> clear()
            else -> trimPrefix(sampleExclusive - start)
        }
    }

    private val nextSample: Long
        get() = Math.addExact(startSample, samples)

    private fun writeHeader(output: RandomAccessFile, startSample: Long) {
        require(startSample >= 0L)
        output.write(MAGIC)
        output.write(ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(startSample).array())
    }

    companion object {
        private val MAGIC = "C12PAD01".toByteArray(Charsets.US_ASCII)
        private const val HEADER_BYTES = 16L
    }
}

internal class C12OpusOggChunkWriter(
    private val audioFile: File,
    checkpointFile: File,
    private val pad: PcmRecoveryPad,
    private val encoder: C12OpusEncoder,
    private val segment: Int = 1,
    private val index: Int = 1,
    private val serialNumber: Long = UUID.randomUUID().mostSignificantBits and 0xffffffffL,
) : Closeable {
    private val partial = File(audioFile.path + ".partial")
    private val output: RandomAccessFile
    private val muxer: OpusOggMuxer
    private val journal = C12OggCheckpointJournal(checkpointFile)
    private var pcmSamples = 0L
    private var encodedGranulePosition48k = 0L
    private var tailPadding48k = 0L
    private var committedPcmSamples = 0L
    private var headersWritten = false
    private var sealed = false

    val samples: Long
        get() = pcmSamples

    val pendingRecoveryPcmSamples: Long
        get() = pad.samples

    init {
        require(encoder.version.isNotBlank() && encoder.version.length <= 128)
        require(encoder.sampleRate == C12AudioPolicy.SAMPLE_RATE)
        require(encoder.channels == C12AudioPolicy.CHANNELS)
        require(encoder.bitrate == C12AudioPolicy.BITRATE)
        require(!audioFile.exists() && !partial.exists()) { "Opus output already exists" }
        require(audioFile.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
        output = RandomAccessFile(partial, "rw")
        muxer = OpusOggMuxer(output, serialNumber)
        // Write headers when the encoder first emits a packet so OpusHead includes its pre-skip.
    }

    fun append(input: ShortArray, offset: Int, count: Int) {
        check(!sealed)
        require(offset >= 0 && offset <= input.size && count > 0 && count <= input.size - offset)
        pad.append(input, offset, count, pcmSamples)
        val packets = encoder.encode(input, offset, count)
        if (encoder.headersReady) ensureHeaders()
        writePackets(packets)
        pcmSamples += count
    }

    fun checkpoint(): Long {
        check(!sealed)
        writePackets(encoder.flushPending())
        if (!encoder.headersReady) {
            output.fd.sync()
            return committedPcmSamples
        }
        ensureHeaders()
        val checkpointPcmSamples = if (encodedGranulePosition48k < encoder.preSkip48k) {
            0L
        } else {
            OpusPcmTiming(encoder.preSkip48k, encodedGranulePosition48k).pcmSamples()
        }
        check(checkpointPcmSamples <= pcmSamples) { "Opus encoder output is ahead of captured PCM" }
        check(checkpointPcmSamples >= committedPcmSamples) { "Opus checkpoint moved backwards" }
        output.fd.sync()
        validateCheckpointPages(endOfStream = false, validatedPcmSamples = checkpointPcmSamples)
        if (checkpointPcmSamples > 0L) writeCheckpoint(checkpointPcmSamples)
        committedPcmSamples = checkpointPcmSamples
        return committedPcmSamples
    }

    /** Call only after the manifest records the committed Ogg prefix and pending PCM tail. */
    fun clearCommittedPad() = pad.discardThrough(committedPcmSamples)

    fun seal(): RecordingChunk {
        check(!sealed)
        val finalization = encoder.finish()
        ensureHeaders()
        writePackets(finalization.packets)
        tailPadding48k = finalization.tailPadding48k
        require(tailPadding48k >= 0)
        require(finalization.encodedGranulePosition48k == encodedGranulePosition48k)
        require(pcmSamples > 0L) { "Cannot seal an empty Opus recording" }
        muxer.markEndOfStream(Math.subtractExact(encodedGranulePosition48k, tailPadding48k))
        output.fd.sync()
        validateCheckpointPages(endOfStream = true, validatedPcmSamples = pcmSamples)
        val sealedPcmSamples = OpusPcmTiming(
            encoder.preSkip48k,
            encodedGranulePosition48k,
            tailPadding48k,
        ).pcmSamples()
        writeCheckpoint(sealedPcmSamples)
        val chunk = RecordingChunk(
            segment = segment,
            index = index,
            samples = OpusPcmTiming(encoder.preSkip48k, encodedGranulePosition48k, tailPadding48k).pcmSamples(),
            format = RecordingFormat.Opus,
            codec = "opus",
            container = "ogg",
            mimeType = "audio/ogg",
            encoderVersion = encoder.version,
            bitrate = C12AudioPolicy.BITRATE,
            preSkip48k = encoder.preSkip48k,
            granulePosition48k = Math.subtractExact(encodedGranulePosition48k, tailPadding48k),
            tailPadding48k = tailPadding48k,
        )
        val validated = OpusOggFile.reconcile(partial, chunk, journal.read())
        require(validated.samples == pcmSamples) { "Encoder output does not map to the captured PCM" }
        output.close()
        check(partial.renameTo(audioFile)) { "Cannot seal Opus recording" }
        committedPcmSamples = validated.samples
        sealed = true
        return validated
    }

    override fun close() {
        if (!sealed) output.close()
        encoder.close()
    }

    private fun writeCheckpoint(checkpointPcmSamples: Long) {
        check(headersWritten)
        journal.write(
            C12OggCheckpoint(
                fileName = audioFile.name,
                byteCount = partial.length(),
                pcmSamples = checkpointPcmSamples,
                encodedGranulePosition48k = encodedGranulePosition48k,
                preSkip48k = encoder.preSkip48k,
                tailPadding48k = tailPadding48k,
                pageSequence = muxer.sequenceNumber(),
            ),
        )
    }

    private fun writePackets(packets: List<C12EncodedPacket>) {
        if (packets.isEmpty()) return
        ensureHeaders()
        packets.forEach { packet ->
            require(packet.granulePosition48k >= encodedGranulePosition48k)
            muxer.writeAudio(packet)
            encodedGranulePosition48k = packet.granulePosition48k
        }
    }

    private fun ensureHeaders() {
        if (headersWritten) return
        check(encoder.headersReady) { "Opus encoder did not expose codec configuration" }
        require(encoder.preSkip48k in 0..0xffffL)
        muxer.writeHeaders(encoder.preSkip48k, encoder.version)
        output.fd.sync()
        headersWritten = true
    }

    private fun validateCheckpointPages(endOfStream: Boolean, validatedPcmSamples: Long) {
        val bytes = partial.readBytes()
        val scan = OggPageScanner.scan(bytes)
        require(scan.isComplete && scan.validBytes == bytes.size)
        require(scan.pages.size.toLong() == muxer.sequenceNumber())
        require(scan.pages.first().isBeginningOfStream)
        require(scan.pages.first().granulePosition == 0L)
        require(scan.pages[1].granulePosition == 0L)
        require(scan.pages.drop(1).none { it.isBeginningOfStream })
        if (endOfStream) {
            require(scan.pages.last().isEndOfStream)
            require(scan.pages.dropLast(1).none { it.isEndOfStream })
        } else {
            require(scan.pages.none { it.isEndOfStream })
        }
        var previousGranule = 0L
        scan.pages.drop(1).forEach { page ->
            if (page.granulePosition >= 0L) {
                require(page.granulePosition >= previousGranule)
                previousGranule = page.granulePosition
            }
        }
        val packets = OggPacketAssembler.packets(scan.pages)
        val minimumPackets = if (validatedPcmSamples > 0L) 3 else 2
        require(packets.size >= minimumPackets)
        val head = OpusOggFile.parseHead(packets[0])
        val tags = OpusOggFile.parseTags(packets[1])
        require(head.preSkip48k == encoder.preSkip48k)
        require(head.inputSampleRate == C12AudioPolicy.SAMPLE_RATE.toLong())
        require(head.channels == C12AudioPolicy.CHANNELS && head.mappingFamily == 0)
        require(tags.encoderVersion == encoder.version)
        val pageGranule = scan.pages.last().granulePosition
        if (validatedPcmSamples == 0L) {
            require(!endOfStream && encodedGranulePosition48k == 0L && pageGranule == 0L)
        } else {
            require(pageGranule == encodedGranulePosition48k - tailPadding48k)
            require(
                OpusPcmTiming(encoder.preSkip48k, encodedGranulePosition48k, tailPadding48k).pcmSamples() ==
                    validatedPcmSamples,
            )
        }
    }
}

internal fun validateRecordingAudio(file: File, chunk: RecordingChunk) {
    when (chunk.format) {
        RecordingFormat.Wav -> PcmWavFile.validate(file, chunk.samples)
        RecordingFormat.Opus -> OpusOggFile.validate(file, chunk)
    }
}
