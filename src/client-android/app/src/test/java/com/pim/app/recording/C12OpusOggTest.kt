package com.pim.app.recording

import com.pim.app.TestPimApp
import com.pim.app.notes.materialDigest
import java.io.File
import java.io.IOException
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
            5 to 960L,
            6 to 1_920L,
            7 to 2_880L,
            8 to 480L,
            9 to 960L,
            10 to 1_920L,
            11 to 2_880L,
            12 to 480L,
            13 to 960L,
            14 to 480L,
            15 to 960L,
            16 to 120L,
            17 to 240L,
            18 to 480L,
            19 to 960L,
            20 to 120L,
            21 to 240L,
            22 to 480L,
            23 to 960L,
            24 to 120L,
            25 to 240L,
            26 to 480L,
            27 to 960L,
            28 to 120L,
            29 to 240L,
            30 to 480L,
            31 to 960L,
        )

        expected.forEach { (config, duration) ->
            assertEquals(duration, OpusPacketDuration.samples48k(byteArrayOf((config shl 3).toByte())))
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

    @Test fun sealedOpusMaterialCleanupValidatesOggAndRemovesItsCheckpoint() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { FakeEncoder() },
        )
        engine.append(shortArrayOf(1, 2, 3), 3)
        engine.finish()
        val chunk = engine.session.chunks.single()
        val audio = store.audioFile(engine.session.id, chunk)
        val checkpoint = store.opusCheckpointFile(engine.session.id, chunk)
        assertTrue(audio.isFile)
        assertTrue(checkpoint.isFile)
        val committedCheckpoint = C12OggCheckpointJournal(checkpoint).read()
        val scan = OggPageScanner.scan(audio.readBytes())
        assertEquals(chunk.fileName, committedCheckpoint.fileName)
        assertEquals(audio.length(), committedCheckpoint.byteCount)
        assertEquals(scan.pages.size.toLong(), committedCheckpoint.pageSequence)
        assertTrue(scan.isComplete)
        assertFalse(store.hasUnresolvedOpusRecovery(engine.session.id))

        store.deleteMaterialPath(engine.session.id, chunk.fileName)

        assertFalse(audio.exists())
        assertFalse(checkpoint.exists())
    }

    @Test fun receiptPinnedManifestCleanupCanFinishAfterAnOpusChunkWasRemoved() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { FakeEncoder() },
        )
        engine.append(shortArrayOf(1, 2, 3), 3)
        engine.finish()

        val session = engine.session
        val chunk = session.chunks.single()
        val manifestFile = File(folder.root, "${session.id}/manifest.json")
        val manifestBytes = manifestFile.readBytes()
        val manifestSha256 = manifestBytes.inputStream().use { materialDigest(it) }
        store.deleteMaterialPath(session.id, chunk.fileName)

        val releasedManifestBytes = store.deleteMaterialPath(
            id = session.id,
            relativePath = "manifest.json",
            expectedChunk = null,
            expectedSha256 = manifestSha256,
            expectedSizeBytes = manifestBytes.size.toLong(),
            expectedManifestSha256 = manifestSha256,
            expectedManifestSizeBytes = manifestBytes.size.toLong(),
        )

        assertEquals(manifestBytes.size.toLong(), releasedManifestBytes)
        assertFalse(manifestFile.exists())
        assertFalse(store.audioFile(session.id, chunk).exists())
        assertFalse(store.opusCheckpointFile(session.id, chunk).exists())
    }

    @Test fun unsealedOpusCheckpointAndPartialAreRetainedByMaterialCleanup() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { FakeEncoder() },
        )
        engine.append(ShortArray(C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()), C12AudioPolicy.CHECKPOINT_SAMPLES.toInt())
        val chunk = engine.session.chunks.single()
        val partial = File(store.audioFile(engine.session.id, chunk).path + ".partial")
        val checkpoint = store.opusCheckpointFile(engine.session.id, chunk)
        assertThrows(IOException::class.java) {
            store.deleteMaterialPath(engine.session.id, chunk.fileName)
        }
        assertTrue(partial.isFile)
        assertTrue(checkpoint.isFile)
        engine.finish()
    }

    @Test fun pendingOpusRecoveryPadPreventsDeletingTheSealedChunk() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { OneFrameLookaheadEncoder() },
        )
        engine.append(ShortArray(C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()), C12AudioPolicy.CHECKPOINT_SAMPLES.toInt())
        val chunk = engine.session.chunks.single()
        val pad = store.opusRecoveryPadFile(engine.session.id, chunk)
        assertTrue(pad.isFile)
        assertThrows(IOException::class.java) {
            store.deleteMaterialPath(engine.session.id, chunk.fileName)
        }
        assertTrue(pad.isFile)
        engine.finish()
    }

    @Test fun emptyOpusRecoveryPadIsRetainedAsUnknownRecoveryState() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { FakeEncoder() },
        )
        engine.append(shortArrayOf(1, 2, 3), 3)
        engine.finish()
        val chunk = engine.session.chunks.single()
        val pad = store.opusRecoveryPadFile(engine.session.id, chunk)
        assertTrue(pad.createNewFile())

        assertThrows(IOException::class.java) {
            store.deleteMaterialPath(engine.session.id, chunk.fileName)
        }
        assertTrue(pad.isFile)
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

    @Test fun checkpointKeepsPcmThatThePlatformEncoderHasNotEmittedYet() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val chunk = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, chunk))
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, chunk),
            checkpointFile = store.opusCheckpointFile(session.id, chunk),
            pad = pad,
            encoder = OneFrameLookaheadEncoder(),
            segment = chunk.segment,
            index = chunk.index,
            serialNumber = 18,
        )
        val first = ShortArray(640) { it.toShort() }
        writer.append(first, 0, first.size)
        writer.checkpoint()
        val checkpoint = C12OggCheckpointJournal(store.opusCheckpointFile(session.id, chunk)).read()

        assertEquals(320L, checkpoint.pcmSamples)
        writer.clearCommittedPad()
        assertEquals(320L, pad.startSample)
        assertEquals(320L, pad.samples)
        assertTrue(pad.read().contentEquals(first.copyOfRange(320, 640)))

        val second = ShortArray(320) { (1_000 + it).toShort() }
        writer.append(second, 0, second.size)
        writer.checkpoint()
        assertEquals(640L, C12OggCheckpointJournal(store.opusCheckpointFile(session.id, chunk)).read().pcmSamples)
        writer.clearCommittedPad()
        assertEquals(640L, pad.startSample)
        assertEquals(320L, pad.samples)
        assertTrue(pad.read().contentEquals(second))

        val sealed = writer.seal()
        writer.close()
        assertEquals(960L, sealed.samples)
        assertEquals(320L, pad.samples)
        pad.discardThrough(sealed.samples)
        assertEquals(0L, pad.samples)
        OpusOggFile.validate(store.audioFile(session.id, chunk), sealed)
    }

    @Test fun recordingManifestTracksEncoderLookaheadAsPendingPcmAtCheckpoint() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { OneFrameLookaheadEncoder() },
        )
        val checkpointSamples = C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()

        engine.append(ShortArray(checkpointSamples), checkpointSamples)

        val checkpointed = engine.session
        val chunk = checkpointed.chunks.single()
        assertEquals(checkpointSamples.toLong() - LOOKAHEAD_SAMPLES, chunk.samples)
        assertEquals(LOOKAHEAD_SAMPLES, checkpointed.recoveryPcmSamples)
        assertEquals(chunk.segment, checkpointed.recoveryPcmSegment)
        assertEquals(checkpointSamples.toLong(), checkpointed.samples)
        val pad = PcmRecoveryPad(store.opusRecoveryPadFile(checkpointed.id, chunk))
        assertEquals(chunk.samples, pad.startSample)
        assertEquals(checkpointed.recoveryPcmSamples, pad.samples)

        engine.finish()
        assertEquals(checkpointSamples.toLong(), engine.session.samples)
        assertEquals(0L, engine.session.recoveryPcmSamples)
        assertEquals(0L, pad.samples)
    }

    @Test fun recordingEngineKeepsTheRecoveryPadWithinItsLimitAcrossEncoderLookahead() {
        val store = RecordingFileStore(folder.root)
        val engine = RecordingEngine(
            store = store,
            format = RecordingFormat.Opus,
            opusEncoderFactory = { OneFrameLookaheadEncoder() },
        )
        val checkpointSamples = C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()
        val input = ShortArray(checkpointSamples)

        engine.append(input, input.size)
        engine.append(input, input.size)

        val chunk = engine.session.chunks.single()
        val pad = PcmRecoveryPad(store.opusRecoveryPadFile(engine.session.id, chunk))
        val totalSamples = checkpointSamples.toLong() * 2
        val pendingSamples = LOOKAHEAD_SAMPLES * 2
        assertEquals(totalSamples, engine.session.samples)
        assertEquals(pendingSamples, pad.samples)
        assertTrue(pad.samples <= C12AudioPolicy.MAX_RECOVERY_PAD_SAMPLES)
        assertEquals(
            totalSamples - pendingSamples,
            C12OggCheckpointJournal(store.opusCheckpointFile(engine.session.id, chunk)).read().pcmSamples,
        )

        engine.finish()

        assertEquals(totalSamples, engine.session.samples)
        assertEquals(0L, pad.samples)
    }

    @Test fun productionRepositoryReplaysPcmBeyondTheLatestEncodedCheckpointAfterProcessDeath() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val chunk = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, chunk),
            checkpointFile = store.opusCheckpointFile(session.id, chunk),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, chunk)),
            encoder = OneFrameLookaheadEncoder(),
            segment = chunk.segment,
            index = chunk.index,
            serialNumber = 19,
        )
        val input = ShortArray(640) { it.toShort() }
        writer.append(input, 0, input.size)
        val committedSamples = writer.checkpoint()
        val pendingSamples = writer.samples - committedSamples
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                chunks = listOf(chunk.copy(samples = committedSamples)),
                recoveryPcmSamples = pendingSamples,
                recoveryPcmSegment = 1,
            ),
        )
        writer.close()

        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val recovered = repository.state.value.archives.single().session!!
        assertEquals(input.size.toLong(), recovered.samples)
        assertEquals(listOf(1, 2), recovered.chunks.map { it.index })
        assertEquals(0L, recovered.recoveryPcmSamples)
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        recovered.chunks.forEach { chunk ->
            OpusOggFile.validate(store.audioFile(recovered.id, chunk), chunk)
        }
    }

    @Test fun productionRepositoryRecoversAnOpusCaptureThatDiedBeforeItsFirstCheckpoint() {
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
            serialNumber = 18,
        )
        val input = shortArrayOf(7, -11, 19, -23)
        writer.append(input, 0, input.size)
        writer.close()
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                chunks = listOf(source.copy(samples = input.size.toLong())),
                recoveryPcmSamples = 0L,
                recoveryPcmSegment = null,
            ),
        )

        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val recovered = repository.state.value.archives.single().session!!
        assertEquals(RecordingProblem.ProcessEnded, recovered.problem)
        assertEquals(input.size.toLong(), recovered.samples)
        assertEquals(1, recovered.chunks.size)
        assertEquals(input.size.toLong(), recovered.chunks.single().samples)
        assertEquals(0L, recovered.recoveryPcmSamples)
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        OpusOggFile.validate(store.audioFile(recovered.id, recovered.chunks.single()), recovered.chunks.single())
    }

    @Test fun sealedSourceChunkCommitsItsPendingTailBeforeTheManifestReplacement() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val chunk = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, chunk),
            checkpointFile = store.opusCheckpointFile(session.id, chunk),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, chunk)),
            encoder = OneFrameLookaheadEncoder(),
            segment = chunk.segment,
            index = chunk.index,
            serialNumber = 20,
        )
        val input = ShortArray(640) { it.toShort() }
        writer.append(input, 0, input.size)
        val checkpointSamples = writer.checkpoint()
        val sealedChunk = writer.seal()
        writer.close()
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                chunks = listOf(chunk.copy(samples = checkpointSamples)),
                recoveryPcmSamples = input.size.toLong() - checkpointSamples,
                recoveryPcmSegment = chunk.segment,
            ),
        )
        assertEquals(input.size.toLong(), sealedChunk.samples)

        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val recovered = repository.state.value.archives.single().session!!
        assertEquals(input.size.toLong(), recovered.samples)
        assertEquals(1, recovered.chunks.size)
        assertEquals(input.size.toLong(), recovered.chunks.single().samples)
        assertEquals(0L, recovered.recoveryPcmSamples)
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        OpusOggFile.validate(store.audioFile(recovered.id, recovered.chunks.single()), recovered.chunks.single())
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
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                // The process died after the target was sealed, before its manifest commit and
                // before either source or target PCM pad could be cleared.
                chunks = listOf(source.copy(samples = C12AudioPolicy.CHECKPOINT_SAMPLES.toLong())),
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
        assertEquals(expectedSamples, recovered.samples)
        assertFalse(store.audioFile(recovered.id, RecordingChunk(1, 3, format = RecordingFormat.Opus)).exists())
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        assertFalse(store.opusRecoveryPadFile(recovered.id, source).exists())
        assertFalse(store.opusRecoveryPadFile(recovered.id, target).exists())
    }

    @Test fun productionRepositoryDoesNotDuplicateATailWhenManifestCommitPrecedesPadCleanup() {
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
            serialNumber = 16,
        )
        sourceWriter.append(ShortArray(C12AudioPolicy.CHECKPOINT_SAMPLES.toInt()), 0, C12AudioPolicy.CHECKPOINT_SAMPLES.toInt())
        sourceWriter.checkpoint()
        sourceWriter.clearCommittedPad()
        sourceWriter.close()

        val tail = shortArrayOf(13, -27, 39, -51, 63)
        PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)).append(
            tail,
            0,
            tail.size,
            C12AudioPolicy.CHECKPOINT_SAMPLES,
        )
        val target = RecordingChunk(1, 2, format = RecordingFormat.Opus)
        val targetWriter = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, target),
            checkpointFile = store.opusCheckpointFile(session.id, target),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, target)),
            encoder = FakeEncoder(),
            segment = target.segment,
            index = target.index,
            serialNumber = 17,
        )
        val sealedTarget = targetWriter.run {
            append(tail, 0, tail.size)
            seal()
        }
        targetWriter.close()
        store.save(
            session.copy(
                phase = RecordingPhase.Interrupted,
                problem = RecordingProblem.ProcessEnded,
                chunks = listOf(source.copy(samples = C12AudioPolicy.CHECKPOINT_SAMPLES), sealedTarget),
                // Simulates process death after the manifest replacement and before pad cleanup.
                recoveryPcmSamples = 0L,
                recoveryPcmSegment = null,
            ),
        )

        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val recovered = repository.state.value.archives.single().session!!
        assertEquals(C12AudioPolicy.CHECKPOINT_SAMPLES + tail.size, recovered.samples)
        assertEquals(listOf(1, 2), recovered.chunks.map { it.index })
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        assertFalse(store.opusRecoveryPadFile(recovered.id, source).exists())
        assertFalse(store.opusRecoveryPadFile(recovered.id, target).exists())
        OpusOggFile.validate(store.audioFile(recovered.id, recovered.chunks.last()), recovered.chunks.last())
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

        val scannedBeforeCleanup = store.archiveScan(recover = true).archives.single().session!!
        assertEquals(tail.size.toLong(), scannedBeforeCleanup.recoveryPcmSamples)
        assertTrue(scannedBeforeCleanup.chunks.any { it.fileName == target.fileName })
        assertTrue(
            store.discardUncheckpointedOpusPartial(
                session.id,
                target,
                discardRecoveryPad = true,
            ),
        )
        assertFalse(store.opusRecoveryPadFile(session.id, target).exists())
        assertFalse(File(store.audioFile(session.id, target).path + ".partial").exists())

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

    @Test fun productionRepositoryReplaysThePadWhenItsSourcePartialWasAlreadyRemoved() {
        val store = RecordingFileStore(folder.root)
        val session = store.create(100)
        val source = RecordingChunk(1, 1, format = RecordingFormat.Opus)
        val tail = shortArrayOf(23, -37, 49, -61)
        val writer = C12OpusOggChunkWriter(
            audioFile = store.audioFile(session.id, source),
            checkpointFile = store.opusCheckpointFile(session.id, source),
            pad = PcmRecoveryPad(store.opusRecoveryPadFile(session.id, source)),
            encoder = FakeEncoder(),
            segment = source.segment,
            index = source.index,
            serialNumber = 18,
        )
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

        assertTrue(store.discardUncheckpointedOpusPartial(session.id, source))
        assertFalse(File(store.audioFile(session.id, source).path + ".partial").exists())
        val scanned = store.archiveScan(recover = true).archives.single()
        assertFalse(scanned.damaged)
        assertEquals(tail.size.toLong(), scanned.session!!.recoveryPcmSamples)

        val repository = RecordingRepository(store) { FakeEncoder() }
        repository.initialize()

        val recovered = repository.state.value.archives.single().session!!
        assertEquals(1, recovered.chunks.size)
        assertEquals(source.fileName, recovered.chunks.single().fileName)
        assertEquals(tail.size.toLong(), recovered.samples)
        assertFalse(store.hasUnresolvedOpusRecovery(recovered.id))
        OpusOggFile.validate(store.audioFile(recovered.id, recovered.chunks.single()), recovered.chunks.single())
    }

    private class OneFrameLookaheadEncoder : C12OpusEncoder {
        override val version: String = "test-lookahead"
        override val sampleRate: Int = C12AudioPolicy.SAMPLE_RATE
        override val channels: Int = C12AudioPolicy.CHANNELS
        override val bitrate: Int = C12AudioPolicy.BITRATE
        override val preSkip48k: Long = 312
        private var queuedSamples = 0L
        private var emittedSamples = 0L

        override fun encode(input: ShortArray, offset: Int, count: Int): List<C12EncodedPacket> {
            require(offset >= 0 && count > 0 && offset + count <= input.size)
            queuedSamples += count.toLong()
            val completeFrameSamples = queuedSamples - queuedSamples % FRAME_SAMPLES
            return packetsThrough((completeFrameSamples - FRAME_SAMPLES).coerceAtLeast(0L))
        }

        override fun flushPending(): List<C12EncodedPacket> = emptyList()

        override fun finish(): C12OpusFinalization {
            val encodedSamples = if (queuedSamples == 0L) 0L else {
                Math.multiplyExact(
                    Math.addExact(queuedSamples, FRAME_SAMPLES - 1) / FRAME_SAMPLES,
                    FRAME_SAMPLES,
                )
            }
            val packets = packetsThrough(encodedSamples)
            return C12OpusFinalization(
                packets = packets,
                encodedGranulePosition48k = preSkip48k + encodedSamples * C12AudioPolicy.PCM_TO_OPUS_CLOCK,
                tailPadding48k = (encodedSamples - queuedSamples) * C12AudioPolicy.PCM_TO_OPUS_CLOCK,
            )
        }

        override fun close() = Unit

        private fun packetsThrough(targetSamples: Long): List<C12EncodedPacket> {
            val packets = mutableListOf<C12EncodedPacket>()
            while (emittedSamples < targetSamples) {
                emittedSamples += FRAME_SAMPLES
                packets += C12EncodedPacket(
                    bytes = byteArrayOf(8),
                    granulePosition48k = preSkip48k + emittedSamples * C12AudioPolicy.PCM_TO_OPUS_CLOCK,
                )
            }
            return packets
        }

        companion object {
            private const val FRAME_SAMPLES = 320L
        }
    }

    private companion object {
        const val LOOKAHEAD_SAMPLES = 320L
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
