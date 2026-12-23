package com.pim.app.recording

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject

internal class MediaCodecOpusEncoderFactory @Inject constructor() {
    fun create(): C12OpusEncoder = MediaCodecOpusEncoder()
}

/**
 * Production Opus encoder backed by the Android platform codec registry.
 *
 * The input side is deliberately framed at 20 ms. That gives the Ogg writer an explicit
 * packet-duration boundary while still allowing AudioRecord to return arbitrary-sized reads.
 * The encoder's codec-specific output format supplies the pre-skip value used by OpusHead.
 */
internal class MediaCodecOpusEncoder : C12OpusEncoder {
    private val configured: ConfiguredCodec = createCodec()
    private val codec: MediaCodec = configured.codec
    private val codecName: String = configured.name
    private var pending = ShortArray(FRAME_SAMPLES * 2)
    private var pendingCount = 0
    private var capturedPcmSamples = 0L
    private var queuedPcmSamples = 0L
    private var encodedAudioSamples48k = 0L
    private var codecHeadPreSkip48k: Long? = null
    private var codecDelayPreSkip48k: Long? = null
    private var codecPreSkip48k: Long? = null
    private val pendingAudioPackets = ArrayList<PendingAudioPacket>()
    private var endOfStreamQueued = false
    private var endOfStreamSeen = false
    private var closed = false
    private var finished = false

    override val version: String = "android-mediacodec-api${Build.VERSION.SDK_INT}-${codecName.take(96)}"
    override val sampleRate: Int = C12AudioPolicy.SAMPLE_RATE
    override val channels: Int = C12AudioPolicy.CHANNELS
    override val bitrate: Int = C12AudioPolicy.BITRATE
    override val headersReady: Boolean
        get() = codecHeadPreSkip48k != null && codecPreSkip48k != null
    override val preSkip48k: Long
        get() = checkNotNull(codecPreSkip48k) {
            "Android Opus encoder has not exposed its codec configuration"
        }

    override fun encode(input: ShortArray, offset: Int, count: Int): List<C12EncodedPacket> {
        check(!closed && !finished) { "Opus encoder is not accepting PCM" }
        require(offset >= 0 && count > 0 && count <= input.size - offset)
        capturedPcmSamples = Math.addExact(capturedPcmSamples, count.toLong())
        appendPending(input, offset, count)

        val packets = ArrayList<C12EncodedPacket>()
        while (pendingCount >= FRAME_SAMPLES) {
            val frame = ShortArray(FRAME_SAMPLES)
            pending.copyInto(frame, 0, 0, FRAME_SAMPLES)
            removePending(FRAME_SAMPLES)
            packets += submitFrame(frame)
        }
        return packets
    }

    /**
     * MediaCodec may delay an encoded packet by one or more input frames. A checkpoint may only
     * commit PCM after every queued frame has appeared in the Ogg stream, so wait for that
     * boundary explicitly instead of assuming one output packet per queue operation.
     */
    override fun flushPending(): List<C12EncodedPacket> {
        check(!closed && !finished) { "Opus encoder is not accepting PCM" }
        val targetSamples48k = Math.multiplyExact(queuedPcmSamples, OPUS_TO_PCM)
        return drainUntilAudioSamples(targetSamples48k).also {
            require(encodedAudioSamples48k == targetSamples48k) {
                "Android Opus encoder returned an incomplete checkpoint"
            }
        }
    }

    override fun finish(): C12OpusFinalization {
        check(!closed && !finished) { "Opus encoder was already finalized" }
        finished = true
        val packets = ArrayList<C12EncodedPacket>()
        if (pendingCount > 0) {
            val frame = ShortArray(FRAME_SAMPLES)
            pending.copyInto(frame, 0, 0, pendingCount)
            removePending(pendingCount)
            packets += submitFrame(frame)
        }
        packets += queueEndOfStream()
        check(headersReady) { "Android Opus encoder did not expose codec configuration" }
        val inputSamples48k = Math.multiplyExact(capturedPcmSamples, OPUS_TO_PCM)
        val tailPadding48k = Math.subtractExact(encodedAudioSamples48k, inputSamples48k)
        require(tailPadding48k >= 0L) {
            "Android Opus encoder produced fewer samples than it accepted"
        }
        return C12OpusFinalization(
            packets = packets,
            encodedGranulePosition48k = Math.addExact(preSkip48k, encodedAudioSamples48k),
            tailPadding48k = tailPadding48k,
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { codec.stop() }
        codec.release()
    }

    private fun submitFrame(frame: ShortArray): List<C12EncodedPacket> {
        val packets = ArrayList<C12EncodedPacket>()
        packets += queueInput(frame, timestampUs(queuedPcmSamples), endOfStream = false)
        queuedPcmSamples += FRAME_SAMPLES
        packets += drainOutput(0)
        return packets
    }

    private fun queueEndOfStream(): List<C12EncodedPacket> {
        check(!endOfStreamQueued)
        val packets = ArrayList<C12EncodedPacket>()
        packets += queueInput(
            frame = null,
            presentationTimeUs = timestampUs(queuedPcmSamples),
            endOfStream = true,
        )
        endOfStreamQueued = true
        val deadline = SystemClock.elapsedRealtime() + OUTPUT_TIMEOUT_MILLIS
        while (!endOfStreamSeen) {
            packets += drainOutput(DEQUEUE_TIMEOUT_MICROS)
            if (!endOfStreamSeen && SystemClock.elapsedRealtime() >= deadline) {
                error("Android Opus encoder did not signal end of stream")
            }
        }
        return packets
    }

    private fun queueInput(
        frame: ShortArray?,
        presentationTimeUs: Long,
        endOfStream: Boolean,
    ): List<C12EncodedPacket> {
        val packets = ArrayList<C12EncodedPacket>()
        val deadline = SystemClock.elapsedRealtime() + OUTPUT_TIMEOUT_MILLIS
        while (true) {
            val inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_MICROS)
            if (inputIndex >= 0) {
                val buffer = checkNotNull(codec.getInputBuffer(inputIndex))
                buffer.clear()
                if (frame != null) {
                    require(buffer.capacity() >= frame.size * Short.SIZE_BYTES) {
                        "Android Opus encoder input buffer is too small"
                    }
                    buffer.order(ByteOrder.LITTLE_ENDIAN)
                    for (sample in frame) buffer.putShort(sample)
                    codec.queueInputBuffer(
                        inputIndex,
                        0,
                        frame.size * Short.SIZE_BYTES,
                        presentationTimeUs,
                        0,
                    )
                } else {
                    codec.queueInputBuffer(
                        inputIndex,
                        0,
                        0,
                        presentationTimeUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                    )
                }
                return packets
            }
            packets += drainOutput(0)
            if (SystemClock.elapsedRealtime() >= deadline) {
                error("Android Opus encoder input queue did not become available")
            }
        }
    }

    private fun drainUntilAudioSamples(targetSamples48k: Long): List<C12EncodedPacket> {
        val packets = ArrayList<C12EncodedPacket>()
        val deadline = SystemClock.elapsedRealtime() + OUTPUT_TIMEOUT_MILLIS
        while (encodedAudioSamples48k < targetSamples48k) {
            packets += drainOutput(DEQUEUE_TIMEOUT_MICROS)
            if (encodedAudioSamples48k < targetSamples48k && SystemClock.elapsedRealtime() >= deadline) {
                error("Android Opus encoder did not produce the queued PCM frame")
            }
        }
        return packets
    }

    private fun drainOutput(timeoutMicros: Long): List<C12EncodedPacket> {
        val packets = ArrayList<C12EncodedPacket>()
        while (true) {
            val info = MediaCodec.BufferInfo()
            when (val outputIndex = codec.dequeueOutputBuffer(info, timeoutMicros)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return packets
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    updateCodecFormat(codec.outputFormat)
                    packets += releasePendingAudioPackets()
                }
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                else -> {
                    if (outputIndex < 0) continue
                    try {
                        val bytes = readOutputBytes(outputIndex, info)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            if (bytes.isNotEmpty()) {
                                updateCodecConfig(bytes)
                                packets += releasePendingAudioPackets()
                            }
                        } else if (bytes.isNotEmpty()) {
                            val duration = opusPacketDuration48k(bytes)
                            if (headersReady) {
                                packets += appendAudioPacket(bytes, duration)
                            } else {
                                // Some Android codecs emit their first audio buffer before the
                                // INFO_OUTPUT_FORMAT_CHANGED/CSD event. Keep that packet until
                                // OpusHead and codec delay are available so the Ogg granule
                                // position still uses the verified pre-skip.
                                pendingAudioPackets += PendingAudioPacket(bytes, duration)
                            }
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            endOfStreamSeen = true
                        }
                    } finally {
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
        }
    }

    private fun releasePendingAudioPackets(): List<C12EncodedPacket> {
        if (!headersReady || pendingAudioPackets.isEmpty()) return emptyList()
        val packets = pendingAudioPackets.map { pending ->
            appendAudioPacket(pending.bytes, pending.duration48k)
        }
        pendingAudioPackets.clear()
        return packets
    }

    private fun appendAudioPacket(bytes: ByteArray, duration48k: Long): C12EncodedPacket {
        encodedAudioSamples48k = Math.addExact(encodedAudioSamples48k, duration48k)
        return C12EncodedPacket(
            bytes = bytes,
            granulePosition48k = Math.addExact(preSkip48k, encodedAudioSamples48k),
        )
    }

    private fun readOutputBytes(index: Int, info: MediaCodec.BufferInfo): ByteArray {
        require(info.offset >= 0 && info.size >= 0)
        if (info.size == 0) return ByteArray(0)
        val source = checkNotNull(codec.getOutputBuffer(index))
        val end = Math.addExact(info.offset, info.size)
        require(end <= source.capacity()) { "Android Opus encoder returned an invalid output range" }
        val view = source.duplicate()
        view.position(info.offset)
        view.limit(end)
        return ByteArray(info.size).also(view::get)
    }

    private fun updateCodecFormat(format: MediaFormat) {
        if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            require(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == C12AudioPolicy.SAMPLE_RATE) {
                "Android Opus encoder returned an unexpected sample rate"
            }
        }
        if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            require(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == C12AudioPolicy.CHANNELS) {
                "Android Opus encoder returned an unexpected channel count"
            }
        }
        if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
            require(format.getInteger(MediaFormat.KEY_BIT_RATE) == C12AudioPolicy.BITRATE) {
                "Android Opus encoder returned an unexpected bitrate"
            }
        }
        format.getByteBuffer("csd-0")?.let { csd ->
            updateCodecConfig(readBuffer(csd))
        }
        format.getByteBuffer("csd-1")?.let { csd ->
            updateCodecPreSkip(readBuffer(csd))
        }
    }

    private fun updateCodecConfig(bytes: ByteArray) {
        if (bytes.size >= 8 && bytes.copyOfRange(0, 8)
                .contentEquals("OpusHead".toByteArray(Charsets.US_ASCII))) {
            val head = OpusOggFile.parseHead(bytes)
            require(head.channels == C12AudioPolicy.CHANNELS) {
                "Android Opus encoder returned an unexpected channel mapping"
            }
            require(head.inputSampleRate == C12AudioPolicy.SAMPLE_RATE.toLong()) {
                "Android Opus encoder returned an unexpected input sample rate"
            }
            require(head.mappingFamily == 0) {
                "Android Opus encoder returned an unsupported channel mapping family"
            }
            codecHeadPreSkip48k = head.preSkip48k
            updateEffectivePreSkip()
        }
    }

    private fun updateCodecPreSkip(bytes: ByteArray) {
        require(bytes.size >= Long.SIZE_BYTES) { "Android Opus codec delay is too short" }
        val nanoseconds = ByteBuffer.wrap(bytes, 0, Long.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .long
        require(nanoseconds >= 0L) { "Android Opus codec delay is negative" }
        val preSkip = Math.addExact(
            Math.multiplyExact(nanoseconds, C12AudioPolicy.OPUS_CLOCK_RATE.toLong()),
            500_000_000L,
        ) / NANOS_PER_SECOND
        codecDelayPreSkip48k = preSkip
        updateEffectivePreSkip()
    }

    private fun updateEffectivePreSkip() {
        val preSkip = codecDelayPreSkip48k ?: codecHeadPreSkip48k ?: return
        require(preSkip in 0..0xffffL) { "Android Opus pre-skip does not fit OpusHead" }
        codecPreSkip48k = preSkip
    }

    private fun appendPending(input: ShortArray, offset: Int, count: Int) {
        val required = pendingCount + count
        if (required > pending.size) {
            var capacity = pending.size
            while (capacity < required) capacity = Math.multiplyExact(capacity, 2)
            pending = pending.copyOf(capacity)
        }
        input.copyInto(pending, pendingCount, offset, offset + count)
        pendingCount += count
    }

    private fun removePending(count: Int) {
        require(count in 0..pendingCount)
        val remaining = pendingCount - count
        if (remaining > 0) pending.copyInto(pending, 0, count, pendingCount)
        pendingCount = remaining
    }

    private fun timestampUs(samples: Long): Long =
        Math.multiplyExact(samples, 1_000_000L) / C12AudioPolicy.SAMPLE_RATE

    private fun readBuffer(buffer: ByteBuffer): ByteArray {
        val copy = buffer.duplicate()
        return ByteArray(copy.remaining()).also(copy::get)
    }

    companion object {
        private const val FRAME_SAMPLES = 320
        private const val OPUS_TO_PCM = 3L
        private const val MAX_PACKET_DURATION48K = 5_760L
        private const val NANOS_PER_SECOND = 1_000_000_000L
        private const val DEQUEUE_TIMEOUT_MICROS = 10_000L
        private const val OUTPUT_TIMEOUT_MILLIS = 5_000L

        private data class ConfiguredCodec(val name: String, val codec: MediaCodec)
        private data class PendingAudioPacket(val bytes: ByteArray, val duration48k: Long)

        private fun createCodec(): ConfiguredCodec {
            val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .asSequence()
                .filter { it.isEncoder }
                .filter { info ->
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, ignoreCase = true) }
                }
                .filter { info ->
                    runCatching {
                        val capabilities = info.getCapabilitiesForType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                        val audio = capabilities.audioCapabilities
                        audio != null &&
                            audio.isSampleRateSupported(C12AudioPolicy.SAMPLE_RATE) &&
                            audio.maxInputChannelCount >= C12AudioPolicy.CHANNELS &&
                            audio.bitrateRange.contains(C12AudioPolicy.BITRATE)
                    }.getOrDefault(false)
                }
                .toList()
            require(candidates.isNotEmpty()) {
                "No Android MediaCodec Opus encoder supports 16 kHz mono at 24 kbps"
            }
            var lastFailure: Throwable? = null
            for (info in candidates) {
                var codec: MediaCodec? = null
                try {
                    codec = MediaCodec.createByCodecName(info.name)
                    val format = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_OPUS,
                        C12AudioPolicy.SAMPLE_RATE,
                        C12AudioPolicy.CHANNELS,
                    ).apply {
                        setInteger(MediaFormat.KEY_BIT_RATE, C12AudioPolicy.BITRATE)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_SAMPLES * Short.SIZE_BYTES)
                        setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    }
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    codec.start()
                    return ConfiguredCodec(info.name, codec)
                } catch (error: Throwable) {
                    lastFailure = error
                    runCatching { codec?.release() }
                }
            }
            throw IllegalStateException(
                "Android MediaCodec Opus encoders were advertised but none could be configured",
                lastFailure,
            )
        }

        internal fun opusPacketDuration48k(packet: ByteArray): Long {
            require(packet.isNotEmpty()) { "Opus packet is empty" }
            val config = (packet[0].toInt() and 0xff) ushr 3
            val frameDuration48k = when {
                config < 12 -> when (config and 3) {
                    0 -> 480L
                    1 -> 960L
                    2 -> 1_920L
                    else -> 2_880L
                }
                config < 16 -> 120L shl (config - 12)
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
}
