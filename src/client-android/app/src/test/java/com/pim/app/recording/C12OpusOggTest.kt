package com.pim.app.recording

import com.pim.app.TestPimApp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class C12OpusOggTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun timingMapsGranulePreSkipAndTailPaddingToExactPcmSamples() {
        val timing = OpusPcmTiming(
            preSkip48k = 312,
            encodedGranulePosition48k = 312 + 3 * 16_000 + 240,
            tailPadding48k = 240,
        )

        assertEquals(16_000L, timing.pcmSamples())
        assertEquals(16_000L, timing.pcmOffsetForGranule(312 + 3 * 16_000))
    }

    @Test fun mediaCodecPacketDurationFollowsTheOpusTocDurationTable() {
        val expected = mapOf(
            0 to 480L,
            1 to 960L,
            2 to 1_920L,
            3 to 2_880L,
            4 to 480L,
            7 to 2_880L,
            8 to 480L,
            11 to 2_880L,
            12 to 120L,
            13 to 240L,
            14 to 480L,
            15 to 960L,
            16 to 120L,
            19 to 960L,
            31 to 960L,
        )

        expected.forEach { (config, duration) ->
            assertEquals(duration, MediaCodecOpusEncoder.opusPacketDuration48k(byteArrayOf((config shl 3).toByte())))
        }
    }

    @Test fun liveOpusWaveformUsesPersistedPcmPeaksBeforeTheChunkIsSealed() {
        val session = RecordingSession(
            id = "waveform-session",
            createdAtMillis = 100,
            chunks = listOf(
                RecordingChunk(
                    segment = 1,
                    index = 1,
                    samples = C12AudioPolicy.CHUNK_SAMPLES,
                    format = RecordingFormat.Opus,
                    waveformPeaks = List(64) { index -> if (index == 32) 0.9f else 0.1f },
                ),
            ),
        )

        val peaks = RecordingWaveform.peaks(session, emptyList())

        assertEquals(64, peaks.size)
        assertEquals(0.9f, peaks[32], 0f)
    }

    @Test fun opusEngineSealsOggAndClearsCommittedRecoveryPad() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { FakeEncoder(tailPadding48k = 240) },
        )

        engine.append(ShortArray(31) { if (it == 30) Short.MAX_VALUE else it.toShort() }, 31)
        engine.finish()

        val chunk = engine.session.chunks.single()
        val file = store.audioFile(engine.session.id, chunk)
        assertEquals(RecordingFormat.Opus, chunk.format)
        assertEquals(31L, chunk.samples)
        assertEquals(240L, chunk.tailPadding48k)
        assertEquals(405L, chunk.granulePosition48k)
        assertEquals("audio/ogg", chunk.mimeType)
        assertEquals(64, chunk.waveformPeaks?.size)
        assertTrue(chunk.waveformPeaks!!.any { it > 0.8f })
        assertTrue(RecordingWaveform.peaks(engine.session, listOf(file)).last() > 0.8f)
        assertTrue(chunk.sha256!!.matches(Regex("[0-9a-f]{64}")))
        assertTrue(file.name.endsWith(".opus"))
        OpusOggFile.validate(file, chunk)
        assertFalse(store.opusRecoveryPadFile(engine.session.id, chunk).exists())
        assertFalse(File(file.path + ".partial").exists())
    }

    @Test fun pauseAndResumeKeepOneSessionAcrossSeparateOggLogicalStreams() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { FakeEncoder() },
        )
        val sessionId = engine.session.id

        engine.append(shortArrayOf(1, 2, 3), 3)
        engine.pause()
        engine.resume()
        engine.append(shortArrayOf(4, 5, 6, 7), 4)
        engine.finish()

        assertEquals(sessionId, engine.session.id)
        assertEquals(7L, engine.session.samples)
        assertEquals(2, engine.session.chunks.size)
        assertTrue(engine.session.chunks.all { it.format == RecordingFormat.Opus && it.sha256 != null })
    }

    @Test fun recoveryPadRejectsMoreThanTheConfirmedFifteenSecondWindow() {
        val pad = PcmRecoveryPad(File(folder.root, "tail.pcm"))
        val maxSamples = C12AudioPolicy.MAX_RECOVERY_PAD_SAMPLES.toInt()
        pad.append(ShortArray(maxSamples), 0, maxSamples)

        assertEquals(maxSamples.toLong(), pad.samples)
        assertThrows(IllegalArgumentException::class.java) {
            pad.append(shortArrayOf(1), 0, 1)
        }
    }

    @Test fun opusCheckpointRunsAtFifteenSecondsAndClearsOnlyCommittedPad() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { FakeEncoder() },
        )
        engine.append(ShortArray(C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()), C12AudioPolicy.CHECKPOINT_SAMPLES.toInt())

        val chunk = engine.session.chunks.single()
        assertFalse(store.opusRecoveryPadFile(engine.session.id, chunk).exists())
        assertTrue(File(store.audioFile(engine.session.id, chunk).path + ".partial").isFile)
        assertEquals(
            C12AudioPolicy.CHECKPOINT_SAMPLES,
            C12OggCheckpointJournal(store.opusCheckpointFile(engine.session.id, chunk)).read().pcmSamples,
        )
        engine.finish()
    }

    @Test fun sealedOpusIsReconciledWhenManifestSaveStoppedBeforeFinalMetadata() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { FakeEncoder() },
        )
        engine.append(ShortArray(31), 31)
        engine.finish()
        val stale = engine.session.copy(
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.ProcessEnded,
            chunks = engine.session.chunks.map { chunk ->
                chunk.copy(
                    samples = 0,
                    codec = null,
                    container = null,
                    mimeType = null,
                    encoderVersion = null,
                    bitrate = null,
                    preSkip48k = null,
                    granulePosition48k = null,
                    tailPadding48k = null,
                    sha256 = null,
                )
            },
        )
        store.save(stale)

        val recovered = store.archives(recover = true).single().session!!
        assertEquals(31L, recovered.samples)
        assertEquals(RecordingFormat.Opus, recovered.chunks.single().format)
        assertTrue(recovered.chunks.single().sha256!!.matches(Regex("[0-9a-f]{64}")))
    }

    @Test fun recoverySealsOnlyCheckpointedPagesAndKeepsThePcmTailPending() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val chunk = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, chunk),
            checkpointFile = store.opusCheckpointFile(session.id, chunk),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, chunk)),
            encoder = FakeEncoder(),
            segment = chunk.segment,
            index = chunk.index,
            serialNumber = 7,
        )
        writer.append(ShortArray(15_000), 0, 15_000)
        writer.checkpoint()
        writer.clearCommittedPad()
        store.save(session.copy(chunks = listOf(chunk.copy(samples = 15_000))))
        writer.append(shortArrayOf(10, 20, 30, 40, 50, 60, 70), 0, 7)
        writer.close()

        val recovered = store.archives(recover = true).single().session!!
        val sealedChunk = recovered.chunks.single()
        assertEquals(15_007L, recovered.samples)
        assertEquals(15_000L, sealedChunk.samples)
        assertEquals(7L, recovered.recoveryPcmSamples)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        OpusOggFile.validate(store.audioFile(recovered.id, sealedChunk), sealedChunk)
        assertTrue(store.hasUnresolvedOpusRecovery(recovered.id))
        assertThrows(IllegalArgumentException::class.java) { RecordingEngine.reopen(store, recovered) }
    }

    @Test fun recoveryRemovesPcmAlreadyCommittedByTheLastCheckpoint() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val chunk = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, chunk),
            checkpointFile = store.opusCheckpointFile(session.id, chunk),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, chunk)),
            encoder = FakeEncoder(),
            segment = chunk.segment,
            index = chunk.index,
            serialNumber = 8,
        )
        writer.append(ShortArray(15_000) { 23 }, 0, 15_000)
        writer.checkpoint()
        writer.close()
        store.save(session.copy(chunks = listOf(chunk.copy(samples = 15_000))))

        val recovered = store.archives(recover = true).single().session!!
        assertEquals(15_000L, recovered.samples)
        assertEquals(0L, recovered.recoveryPcmSamples)
        assertEquals(15_000L, recovered.chunks.single().samples)
        assertFalse(store.opusRecoveryPadFile(recovered.id, recovered.chunks.single()).exists())
        OpusOggFile.validate(store.audioFile(recovered.id, recovered.chunks.single()), recovered.chunks.single())
    }

    @Test fun recoveryKeepsTheEntirePcmPadWhenTheOggCheckpointHasNoAudioPages() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val chunk = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val input = shortArrayOf(101, -202, 303, -404, 505, -606, 707)
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, chunk),
            checkpointFile = store.opusCheckpointFile(session.id, chunk),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, chunk)),
            encoder = FakeEncoder(),
            segment = chunk.segment,
            index = chunk.index,
            serialNumber = 9,
        )
        writer.append(input, 0, input.size)
        writer.close()
        store.save(session.copy(chunks = listOf(chunk)))

        val recovered = store.archives(recover = true).single().session!!
        assertEquals(input.size.toLong(), recovered.samples)
        assertEquals(input.size.toLong(), recovered.recoveryPcmSamples)
        assertEquals(0L, recovered.chunks.single().samples)
        assertTrue(store.hasUnresolvedOpusRecovery(recovered.id))
        assertFalse(store.audioFile(recovered.id, chunk).exists())
        assertTrue(File(store.audioFile(recovered.id, chunk).path + ".partial").isFile)
        assertTrue(PcmRecoveryPad(store.opusRecoveryPadFile(recovered.id, chunk)).read().contentEquals(input))
    }

    @Test fun recoveryKeepsARecordedPcmTailWhenItsPadIsEmpty() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100).copy(
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.ProcessEnded,
            recoveryPcmSamples = 7,
            recoveryPcmSegment = 1,
        )
        val chunk = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        store.save(session)
        assertTrue(store.opusRecoveryPadFile(session.id, chunk).createNewFile())

        val recovered = store.archives(recover = true).single().session!!

        assertEquals(7L, recovered.recoveryPcmSamples)
        assertEquals(RecordingProblem.Storage, recovered.problem)
        assertTrue(recovered.finalSavePending)
    }

    @Test fun productionRepositoryRestoresTheCommittedOpusTailIntoANewLogicalStream() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val source = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, source),
            checkpointFile = store.opusCheckpointFile(session.id, source),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)),
            encoder = FakeEncoder(),
            segment = source.segment,
            index = source.index,
            serialNumber = 10,
        )
        writer.append(ShortArray(C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()), 0, C12AudioPolicy.CHECKPOINT_SAMPLES.toInt())
        writer.checkpoint()
        writer.clearCommittedPad()
        writer.close()
        val tail = shortArrayOf(11, -22, 33, -44, 55, -66, 77)
        PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)).append(
            tail,
            0,
            tail.size,
            C12AudioPolicy.CHECKPOINT_SAMPLES.toLong(),
        )
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                chunks = listOf(source.copy(samples = C12AudioPolicy.CHECKPOINT_SAMPLES.toLong())),
                recoveryPcmSamples = tail.size.toLong(),
                recoveryPcmSegment = 1,
            ),
        )

        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val recovered = repository.state.value.archives.single().session!!
        assertEquals(C12AudioPolicy.CHECKPOINT_SAMPLES + tail.size, recovered.samples)
        assertEquals(2, recovered.chunks.size)
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertEquals(0L, recovered.recoveryPcmSamples)
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        assertTrue(recovered.chunks.last().waveformPeaks!!.any { it > 0f })
        OpusOggFile.validate(store.audioFile(recovered.id, recovered.chunks.last()), recovered.chunks.last())
    }

    @Test fun productionRepositoryPrepareContinueRestoresAQueuedOpusTailBeforeReopening() {
        val store = RecordingFileStore(folder.root)
        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val session = store.create(100)
        val source = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, source),
            checkpointFile = store.opusCheckpointFile(session.id, source),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)),
            encoder = FakeEncoder(),
            segment = source.segment,
            index = source.index,
            serialNumber = 16,
        )
        writer.append(ShortArray(C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()), 0, C12AudioPolicy.CHECKPOINT_SAMPLES.toInt())
        writer.checkpoint()
        writer.clearCommittedPad()
        writer.close()

        val tail = shortArrayOf(5, -8, 13)
        PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)).append(
            tail,
            0,
            tail.size,
            C12AudioPolicy.CHECKPOINT_SAMPLES.toLong(),
        )
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                chunks = listOf(source.copy(samples = C12AudioPolicy.CHECKPOINT_SAMPLES.toLong())),
                recoveryPcmSamples = tail.size.toLong(),
                recoveryPcmSegment = 1,
            ),
        )

        repository.prepareContinue(session.id)

        val prepared = repository.state.value.session!!
        assertTrue(repository.state.value.preparing)
        assertEquals(0L, prepared.recoveryPcmSamples)
        assertEquals(C12AudioPolicy.CHECKPOINT_SAMPLES + tail.size, prepared.samples)
        assertFalse(store.hasUnresolvedOpusRecovery(session.id))

        repository.continueAfterInterruption()
        repository.append(shortArrayOf(21, 34), 2)
        repository.finish()
        assertEquals(RecordingPhase.Completed, repository.state.value.session!!.phase)
    }

    @Test fun productionRepositoryDoesNotDuplicateARecoveredTailAfterAProcessDeath() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val source = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val sourceWriter = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, source),
            checkpointFile = store.opusCheckpointFile(session.id, source),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)),
            encoder = FakeEncoder(),
            segment = source.segment,
            index = source.index,
            serialNumber = 11,
        )
        sourceWriter.append(ShortArray(C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()), 0, C12AudioPolicy.CHECKPOINT_SAMPLES.toInt())
        sourceWriter.checkpoint()
        sourceWriter.clearCommittedPad()
        sourceWriter.close()

        val tail = shortArrayOf(11, -22, 33, -44)
        PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)).append(
            tail,
            0,
            tail.size,
            C12AudioPolicy.CHECKPOINT_SAMPLES.toLong(),
        )
        val target = RecordingChunk(1, 2, format = RecordingFormat.Opus)
        val targetWriter = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, target),
            checkpointFile = store.opusCheckpointFile(session.id, target),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, target)),
            encoder = FakeEncoder(),
            segment = target.segment,
            index = target.index,
            serialNumber = 12,
        )
        val recoveredTarget = targetWriter.run {
            append(tail, 0, tail.size)
            seal()
        }
        targetWriter.close()
        PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)).clear()
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                chunks = listOf(source.copy(samples = C12AudioPolicy.CHECKPOINT_SAMPLES.toLong()), recoveredTarget),
                recoveryPcmSamples = tail.size.toLong(),
                recoveryPcmSegment = 1,
            ),
        )

        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val recovered = repository.state.value.archives.single().session!!
        assertEquals(2, recovered.chunks.size)
        assertEquals(listOf(1, 2), recovered.chunks.map { it.index })
        val expectedSamples = C12AudioPolicy.CHECKPOINT_SAMPLES + tail.size
        check(recovered.samples == expectedSamples) {
            "recoveredSamples=${recovered.samples}, expected=$expectedSamples, " +
                "chunkSamples=${recovered.chunks.map { it.samples }}, recovery=${recovered.recoveryPcmSamples}"
        }
        assertFalse(store.audioFile(recovered.id, RecordingChunk(1, 3, format = RecordingFormat.Opus)).exists())
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        assertFalse(store.opusRecoveryPadFile(recovered.id, target).exists())
    }

    @Test fun productionRepositoryDiscardsAnUncheckpointedRecoveryTargetBeforeReplayingItsSourcePad() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val source = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val sourceWriter = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, source),
            checkpointFile = store.opusCheckpointFile(session.id, source),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)),
            encoder = FakeEncoder(),
            segment = source.segment,
            index = source.index,
            serialNumber = 14,
        )
        sourceWriter.append(ShortArray(C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()), 0, C12AudioPolicy.CHECKPOINT_SAMPLES.toInt())
        sourceWriter.checkpoint()
        sourceWriter.clearCommittedPad()
        sourceWriter.close()

        val tail = shortArrayOf(19, -31, 43, -59)
        PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)).append(
            tail,
            0,
            tail.size,
            C12AudioPolicy.CHECKPOINT_SAMPLES.toLong(),
        )
        val target = RecordingChunk(1, 2, format = RecordingFormat.Opus)
        val targetWriter = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, target),
            checkpointFile = store.opusCheckpointFile(session.id, target),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, target)),
            encoder = FakeEncoder(),
            segment = target.segment,
            index = target.index,
            serialNumber = 15,
        )
        targetWriter.append(tail, 0, tail.size)
        targetWriter.close()
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                chunks = listOf(source.copy(samples = C12AudioPolicy.CHECKPOINT_SAMPLES.toLong())),
                recoveryPcmSamples = tail.size.toLong(),
                recoveryPcmSegment = 1,
            ),
        )

        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val recovered = repository.state.value.archives.single().session!!
        assertEquals(C12AudioPolicy.CHECKPOINT_SAMPLES + tail.size, recovered.samples)
        assertEquals(listOf(1, 2), recovered.chunks.map { it.index })
        assertFalse(File(store.audioFile(recovered.id, target).path + ".partial").exists())
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        OpusOggFile.validate(store.audioFile(recovered.id, recovered.chunks.last()), recovered.chunks.last())
    }

    @Test fun productionRepositoryReplaysAnUncheckpointedPcmPadAfterAProcessDeath() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val source = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, source),
            checkpointFile = store.opusCheckpointFile(session.id, source),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)),
            encoder = FakeEncoder(),
            segment = source.segment,
            index = source.index,
            serialNumber = 13,
        )
        val tail = shortArrayOf(17, -29, 41)
        writer.append(tail, 0, tail.size)
        writer.close()
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                chunks = listOf(source),
                recoveryPcmSamples = tail.size.toLong(),
                recoveryPcmSegment = 1,
            ),
        )

        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val recovered = repository.state.value.archives.single().session!!
        assertEquals(1, recovered.chunks.size)
        assertEquals(1, recovered.chunks.single().index)
        assertEquals(tail.size.toLong(), recovered.samples)
        assertFalse(File(store.audioFile(recovered.id, source).path + ".partial").exists())
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        OpusOggFile.validate(store.audioFile(recovered.id, recovered.chunks.single()), recovered.chunks.single())
    }

    private class FakeEncoder(private val tailPadding48k: Long = 0) : C12OpusEncoder {
        override val version: String = "test-fixed"
        override val sampleRate: Int = C12AudioPolicy.SAMPLE_RATE
        override val channels: Int = C12AudioPolicy.CHANNELS
        override val bitrate: Int = C12AudioPolicy.BITRATE
        override val preSkip48k: Long = 312
        private var encodedSamples = 0L

        override fun encode(input: ShortArray, offset: Int, count: Int): List<C12EncodedPacket> {
            require(offset >= 0 && count > 0 && offset + count <= input.size)
            encodedSamples += count
            return listOf(C12EncodedPacket(byteArrayOf(1, 2, 3), encodedSamples * 3 + preSkip48k))
        }

        override fun flushPending(): List<C12EncodedPacket> = emptyList()

        override fun finish(): C12OpusFinalization {
            val encodedGranulePosition = encodedSamples * 3 + preSkip48k + tailPadding48k
            val paddingPacket = if (tailPadding48k > 0) {
                listOf(C12EncodedPacket(byteArrayOf(3, 2, 1), encodedGranulePosition))
            } else {
                emptyList()
            }
            return C12OpusFinalization(
                packets = paddingPacket,
                encodedGranulePosition48k = encodedGranulePosition,
                tailPadding48k = tailPadding48k,
            )
        }

        override fun close() = Unit
    }
}
