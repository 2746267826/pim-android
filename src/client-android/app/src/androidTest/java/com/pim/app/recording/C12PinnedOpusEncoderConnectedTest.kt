package com.pim.app.recording

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class C12PinnedOpusEncoderConnectedTest {
    @Test
    fun pinnedLibOpusEncodesTwentyMillisecondPacketsAndMapsFinalPcmExactly() {
        val encoder = PinnedOpusEncoder()
        try {
            assertEquals("libopus 1.6.1 / OpusSharp.Natives:1.6.1.4", encoder.version)
            assertEquals(16_000, encoder.sampleRate)
            assertEquals(1, encoder.channels)
            assertEquals(24_000, encoder.bitrate)
            assertEquals(312L, encoder.preSkip48k)

            val source = ShortArray(1_234) { index -> if (index % 2 == 0) 2_000 else -2_000 }
            val packets = encoder.encode(source, 0, source.size)
            assertEquals(3, packets.size)
            packets.forEach { packet ->
                assertEquals(960L, OpusPacketDuration.samples48k(packet.bytes))
            }

            val finalization = encoder.finish()
            assertEquals(1, finalization.packets.size)
            assertEquals(960L, OpusPacketDuration.samples48k(finalization.packets.single().bytes))
            assertEquals(138L, finalization.tailPadding48k)
            assertEquals(
                source.size.toLong(),
                OpusPcmTiming(
                    encoder.preSkip48k,
                    finalization.encodedGranulePosition48k,
                    finalization.tailPadding48k,
                ).pcmSamples(),
            )
        } finally {
            encoder.close()
        }
    }

    @Test
    fun pinnedLibOpusSealsAndValidatesTheProductionOggWriterOutput() {
        val root = File(
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "c12-pinned-opus-${System.nanoTime()}",
        )
        assertTrue(root.mkdirs())
        try {
            val store = RecordingFileStore(root)
            val session = store.create(100L)
            val chunk = RecordingChunk(segment = 1, index = 1, format = RecordingFormat.Opus)
            val audioFile = store.audioFile(session.id, chunk)
            val pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, chunk))
            val writer = C12OpusOggChunkWriter(
                audioFile = audioFile,
                checkpointFile = store.opusCheckpointFile(session.id, chunk),
                pad = pad,
                encoder = PinnedOpusEncoder(),
                segment = chunk.segment,
                index = chunk.index,
            )
            try {
                val checkpointPcm = ShortArray(C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()) { index ->
                    if (index % 2 == 0) 2_000 else -2_000
                }
                writer.append(checkpointPcm, 0, checkpointPcm.size)
                assertEquals(C12AudioPolicy.CHECKPOINT_SAMPLES, writer.checkpoint())
                writer.clearCommittedPad()
                val recoveryTail = ShortArray(1_234) { index -> if (index % 2 == 0) 2_000 else -2_000 }
                writer.append(recoveryTail, 0, recoveryTail.size)

                val sealedChunk = writer.seal()
                assertTrue(audioFile.isFile)
                assertEquals(checkpointPcm.size.toLong() + recoveryTail.size, sealedChunk.samples)
                assertEquals(RecordingFormat.Opus, sealedChunk.format)
                assertEquals("audio/ogg", sealedChunk.mimeType)
                assertTrue(sealedChunk.sha256!!.matches(Regex("[0-9a-f]{64}")))
                validateRecordingAudio(audioFile, sealedChunk)
                assertTrue(pad.samples <= C12AudioPolicy.MAX_RECOVERY_PAD_SAMPLES)
                pad.discardThrough(sealedChunk.samples)
                assertEquals(0L, pad.samples)
            } finally {
                writer.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
