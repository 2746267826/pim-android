package com.pim.app.recording

import javax.inject.Inject

internal class PinnedOpusEncoderFactory @Inject constructor() {
    fun create(): C12OpusEncoder = PinnedOpusEncoder()
}

/** Packet-level encoder backed by the pinned OpusSharp.Natives libopus binary. */
internal class PinnedOpusEncoder : C12OpusEncoder {
    private val frameSamples = C12AudioPolicy.SAMPLE_RATE / FRAMES_PER_SECOND
    private val nativeState = createNativeState()
    private var nativeHandle = nativeState.handle
    private var pending = ShortArray(frameSamples)
    private var pendingSamples = 0
    private var capturedSamples = 0L
    private var encodedSamples48k = 0L
    private var finished = false
    private var closed = false

    override val version: String = nativeState.version
    override val sampleRate: Int = C12AudioPolicy.SAMPLE_RATE
    override val channels: Int = C12AudioPolicy.CHANNELS
    override val bitrate: Int = C12AudioPolicy.BITRATE
    override val preSkip48k: Long = nativeState.preSkip48k

    override fun encode(input: ShortArray, offset: Int, count: Int): List<C12EncodedPacket> {
        check(!closed && !finished) { "Opus encoder is not accepting PCM" }
        require(offset >= 0 && count > 0 && count <= input.size - offset)
        val packets = ArrayList<C12EncodedPacket>()
        var inputOffset = offset
        val inputEnd = offset + count
        while (inputOffset < inputEnd) {
            val take = minOf(frameSamples - pendingSamples, inputEnd - inputOffset)
            input.copyInto(pending, pendingSamples, inputOffset, inputOffset + take)
            pendingSamples += take
            inputOffset += take
            capturedSamples = Math.addExact(capturedSamples, take.toLong())
            if (pendingSamples == frameSamples) {
                packets += encodeFrame(pending)
                pendingSamples = 0
            }
        }
        return packets
    }

    override fun flushPending(): List<C12EncodedPacket> {
        check(!closed && !finished) { "Opus encoder is not accepting PCM" }
        return emptyList()
    }

    override fun finish(): C12OpusFinalization {
        check(!closed && !finished) { "Opus encoder was already finalized" }
        val packets = if (pendingSamples == 0) {
            emptyList()
        } else {
            val paddedFrame = ShortArray(frameSamples)
            pending.copyInto(paddedFrame, 0, 0, pendingSamples)
            pendingSamples = 0
            listOf(encodeFrame(paddedFrame))
        }
        finished = true
        val audibleSamples48k = Math.multiplyExact(capturedSamples, C12AudioPolicy.PCM_TO_OPUS_CLOCK.toLong())
        val tailPadding48k = Math.subtractExact(encodedSamples48k, audibleSamples48k)
        require(tailPadding48k >= 0L) { "Pinned libopus produced fewer samples than it accepted" }
        return C12OpusFinalization(
            packets = packets,
            encodedGranulePosition48k = Math.addExact(preSkip48k, encodedSamples48k),
            tailPadding48k = tailPadding48k,
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        if (nativeHandle != 0L) {
            PinnedOpusNative.destroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    private fun encodeFrame(frame: ShortArray): C12EncodedPacket {
        val packet = PinnedOpusNative.encode(nativeHandle, frame)
        val duration48k = OpusPacketDuration.samples48k(packet)
        require(duration48k == (C12AudioPolicy.OPUS_CLOCK_RATE / FRAMES_PER_SECOND).toLong()) {
            "Pinned libopus returned a packet with an unexpected duration"
        }
        encodedSamples48k = Math.addExact(encodedSamples48k, duration48k)
        return C12EncodedPacket(
            bytes = packet,
            granulePosition48k = Math.addExact(preSkip48k, encodedSamples48k),
        )
    }

    private fun createNativeState(): NativeState {
        val handle = PinnedOpusNative.create()
        check(handle != 0L) { "Pinned libopus encoder could not be created" }
        try {
            val libopusVersion = PinnedOpusNative.version()
            check(libopusVersion == EXPECTED_LIBOPUS_VERSION) { "Unexpected libopus binary version" }
            val lookaheadSamples = PinnedOpusNative.lookahead(handle)
            require(lookaheadSamples > 0) { "Pinned libopus returned an invalid lookahead" }
            val preSkip48k = Math.multiplyExact(lookaheadSamples.toLong(), C12AudioPolicy.PCM_TO_OPUS_CLOCK.toLong())
            require(preSkip48k in 1..0xffffL) { "Pinned libopus returned an unsupported pre-skip" }
            return NativeState(
                handle = handle,
                version = "$libopusVersion / OpusSharp.Natives:$PINNED_NATIVE_PACKAGE_VERSION",
                preSkip48k = preSkip48k,
            )
        } catch (failure: Throwable) {
            PinnedOpusNative.destroy(handle)
            throw failure
        }
    }

    private companion object {
        data class NativeState(val handle: Long, val version: String, val preSkip48k: Long)

        const val FRAMES_PER_SECOND = 50
        const val PINNED_NATIVE_PACKAGE_VERSION = "1.6.1.4"
        const val EXPECTED_LIBOPUS_VERSION = "libopus 1.6.1"
    }
}
