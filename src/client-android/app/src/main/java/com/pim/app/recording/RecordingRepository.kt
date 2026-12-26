package com.pim.app.recording

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class RecordingRepository internal constructor(
    private val store: RecordingFileStore,
    private val opusEncoderFactory: (() -> C12OpusEncoder)? = null,
) {
    @Inject
    internal constructor(
        @ApplicationContext context: Context,
        encoderFactory: PinnedOpusEncoderFactory,
    ) : this(
        RecordingFileStore(
            File(context.noBackupFilesDir, "recordings"),
            AndroidRecordingEndSignalStore(context),
        ),
        encoderFactory::create,
    )

    constructor(@ApplicationContext context: Context) : this(
        RecordingFileStore(
            File(context.noBackupFilesDir, "recordings"),
            AndroidRecordingEndSignalStore(context),
        ),
    )

    private val mutableState = MutableStateFlow(RecordingState())
    val state = mutableState.asStateFlow()
    private var scanAttempted = false
    private var scanComplete = false
    private var engine: RecordingEngine? = null

    @Synchronized
    fun initialize() {
        if (scanAttempted && scanComplete) return
        val liveSession = engine?.session?.takeIf { it.active }
        val scan = store.archiveScan(recover = true, protectedSession = liveSession)
        // A null listing is "unknown", not "empty": pruning then would permanently delete the
        // system-owned signal for a recording that is merely unreadable for a moment.
        scan.retainIds?.let { store.retainEndSignals(it) }
        val archives = scan.archives.map { archive -> restorePendingOpusTail(archive) }
        val current = liveSession ?: archives.firstOrNull()?.session
        val currentArchive = archives.firstOrNull()
        mutableState.value = RecordingState(
            session = current,
            problem = if (liveSession != null) liveSession.problem else currentArchive?.let {
                if (it.damaged) RecordingProblem.Damaged else it.session?.problem
            },
            archives = archives,
            initialized = scan.retainIds != null,
            recoveryPending = !scan.complete,
        )
        scanAttempted = true
        scanComplete = scan.complete
    }

    @Synchronized
    internal fun start(noteId: String? = null) {
        initialize()
        check(engine?.session?.active != true)
        mutableState.value = mutableState.value.copy(
            preparing = true,
            problem = null,
            peaks = emptyList(),
            autoResumed = false,
            storageNotice = null,
            storageNoticeNoteId = null,
        )
        val format = if (opusEncoderFactory != null) RecordingFormat.Opus else RecordingFormat.Wav
        engine = RecordingEngine(
            store = store,
            noteId = noteId,
            format = format,
            opusEncoderFactory = opusEncoderFactory,
        )
        publish()
    }

    @Synchronized
    internal fun append(samples: ShortArray, count: Int) {
        val peak = checkNotNull(engine).append(samples, count)
        publish((state.value.peaks + peak).takeLast(32))
    }

    @Synchronized
    internal fun pause() { checkNotNull(engine).pause(); publish(emptyList(), autoResumed = false) }

    @Synchronized
    internal fun resume() { checkNotNull(engine).resume(); publish(emptyList(), autoResumed = false) }

    @Synchronized
    internal fun markEndRequested(sessionId: String): Boolean {
        val current = engine?.session ?: return false
        if (!current.active || current.id != sessionId) return false
        return try {
            store.markEndRequested(sessionId)
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    internal fun continueAfterInterruption(automatic: Boolean = false) {
        val current = checkNotNull(engine)
        if (current.session.phase == RecordingPhase.Interrupted) current.reopenInterrupted()
        current.continueAfterInterruption()
        publish(emptyList(), autoResumed = automatic)
    }

    @Synchronized
    internal fun prepareContinue(sessionId: String, noteId: String? = null) {
        initialize()
        check(engine == null) { "Another recording is already prepared" }
        val scan = store.archiveScan(recover = true)
        if (scan.retainIds == null) {
            throw IOException("Recording state is not currently readable; retry after storage recovers")
        }
        val archive = scan.archives
            .map { restorePendingOpusTail(it) }
            .firstOrNull { it.id == sessionId }
            ?: throw IllegalArgumentException("Recording session not found")
        if (archive.unavailable) {
            throw IOException("Recording archive is not currently readable; retry after storage recovers")
        }
        require(!archive.damaged) { "A damaged recording cannot continue" }
        val session = requireNotNull(archive.session) { "A damaged recording cannot continue" }
        require(session.canContinue) { "Only a non-empty interrupted recording can continue" }
        if (session.recoveryPcmSamples > 0L || store.hasUnresolvedOpusRecovery(session.id)) {
            throw IOException("Opus 录音仍有待恢复 PCM，无法安全续录")
        }
        require(noteId == null || session.noteId == noteId) { "Recording belongs to another note" }
        engine = RecordingEngine.reopen(store, session, opusEncoderFactory = opusEncoderFactory)
        mutableState.value = mutableState.value.copy(
            session = session,
            preparing = true,
            problem = null,
            peaks = emptyList(),
            autoResumed = false,
            storageNotice = null,
            storageNoticeNoteId = null,
        )
    }

    @Synchronized
    internal fun finish(problem: RecordingProblem? = null) {
        if (engine == null) {
            report(problem ?: RecordingProblem.Input)
            return
        }
        try {
            engine?.finish(problem)
            publish(emptyList(), autoResumed = false)
            mutableState.value = state.value.copy(archives = store.archives(recover = false))
        } catch (_: Exception) {
            engine?.session?.let { failed ->
                runCatching { store.markFinalSaveFailure(failed.id, RecordingProblem.Storage) }
            }
            mutableState.value = state.value.copy(
                session = engine?.session?.copy(
                    phase = RecordingPhase.Interrupted,
                    problem = RecordingProblem.Storage,
                    finalSavePending = true,
                ),
                preparing = false,
                peaks = emptyList(),
                problem = RecordingProblem.Storage,
                autoResumed = false,
            )
        } finally { engine = null }
    }

    @Synchronized
    internal fun report(
        problem: RecordingProblem,
        storageNotice: RecordingStorageNotice? = null,
        storageNoticeNoteId: String? = null,
    ) {
        mutableState.value = state.value.copy(
            preparing = false,
            problem = problem,
            peaks = emptyList(),
            autoResumed = false,
            storageNotice = storageNotice,
            storageNoticeNoteId = storageNoticeNoteId,
        )
    }

    fun audioFiles(session: RecordingSession): List<File> = session.chunks
        .filter { it.samples > 0 }.map { store.audioFile(session.id, it) }

    @Synchronized
    fun materialSessions(noteId: String): List<RecordingSession> {
        return materialPlan(noteId).included
    }

    @Synchronized
    internal fun materialSavedSessionIds(noteId: String): Set<String> =
        store.materialSavedSessionIds(noteId)

    /** Reads one already-finalized session without rejecting a newer active recording. */
    @Synchronized
    internal fun materialSession(noteId: String, sessionId: String): RecordingSession? {
        initialize()
        val unavailableIds = state.value.archives.filter { it.unavailable }.map { it.id }.toSet()
        return store.archives(recover = false).filterNot { it.unavailable || it.id in unavailableIds }
            .mapNotNull { it.session }
            .firstOrNull { it.id == sessionId && it.noteId == noteId && it.materializable }
    }

    @Synchronized
    internal fun materialPlan(noteId: String): RecordingMaterialPlan {
        initialize()
        check(!state.value.preparing) { "Recording is still starting" }
        check(state.value.session?.let { it.noteId == noteId && it.active } != true) { "Recording is still active" }
        val unavailableIds = state.value.archives.filter { it.unavailable }.map { it.id }.toSet()
        val archives = store.archives(recover = false).map { archive ->
            if (archive.id in unavailableIds && !archive.unavailable) archive.copy(unavailable = true)
            else archive
        }
        val sessions = archives.mapNotNull { it.session }.filter { it.noteId == noteId }
        val ordered = sessions.sortedWith(compareBy({ it.createdAtMillis }, { it.id }))
        val included = ordered.filter { session ->
            archives.firstOrNull { it.id == session.id }?.unavailable != true && session.materializable
        }
        val excluded = ordered.filterNot { it in included }
        return RecordingMaterialPlan(
            included = included,
            excluded = excluded,
            // A manifest can still say Recording/Paused after the final save failed. With no live
            // engine for that session it is stale: keep the raw files, report it as excluded, and
            // never let it block a later supplement or whole-note Finish.
            // Unreadable manifests cannot be attributed safely. Keep their files and report the
            // uncertainty instead of permanently blocking every note in the library.
            unattributableArchives = archives.count { it.session == null },
        )
    }

    private fun publish(peaks: List<Float> = emptyList(), autoResumed: Boolean? = null) {
        val current = engine?.session ?: state.value.session
        mutableState.value = state.value.copy(
            session = current,
            preparing = false,
            peaks = peaks,
            problem = current?.problem,
            autoResumed = autoResumed ?: state.value.autoResumed,
        )
    }

    /**
     * The Ogg checkpoint and the PCM pad are both durable, so a process death can leave a valid
     * prefix plus at most fifteen seconds that never reached the encoder. Once the production
     * pinned Opus factory is available, seal that prefix and encode the pad as a deterministic next
     * Ogg logical stream before allowing the user to continue the session. An uncheckpointed
     * partial is discarded first because its PCM pad contains the complete replayable window.
     */
    private fun restorePendingOpusTail(archive: RecordingArchive): RecordingArchive {
        val factory = opusEncoderFactory ?: return archive
        if (archive.damaged) return archive
        val session = archive.session ?: return archive
        if (session.recoveryPcmSamples == 0L) return archive
        return try {
            val pending = session.chunks.asSequence()
                .filter { it.format == RecordingFormat.Opus }
                .map { chunk -> chunk to PcmRecoveryPad(store.opusRecoveryPadFile(session.id, chunk)) }
                .mapNotNull { (chunk, pad) ->
                    val samples = pad.samples
                    if (samples == 0L) null else Triple(chunk, pad, samples)
                }
                .toList()
            require(pending.isNotEmpty()) { "Opus recovery PCM is recorded but its source pad is missing" }
            val sourceCandidates = pending
                .filter { (chunk, pad, _) -> pad.startSample == chunk.samples }
                .groupBy { it.first.segment }
                .values
                .map { candidates -> candidates.minBy { it.first.index } }
                .sortedWith(compareBy({ it.first.segment }, { it.first.index }))
            if (sourceCandidates.isEmpty()) {
                val alreadySealed = pending.all { (chunk, pad, _) ->
                    pad.startSample != chunk.samples && store.audioFile(session.id, chunk).isFile
                }
                require(!store.hasUnsealedOpusPartial(session.id)) {
                    "Opus recovery has an unsealed target partial"
                }
                require(alreadySealed) { "Opus recovery PCM has no source checkpoint" }
                pending.forEach { (_, pad, _) -> pad.clear() }
                val finalizationPending = store.hasFinalizationIntentForRecovery(session.id)
                val restored = session.copy(
                    phase = RecordingPhase.Interrupted,
                    problem = if (finalizationPending) RecordingProblem.Storage else RecordingProblem.ProcessEnded,
                    finalSavePending = finalizationPending,
                    recoveryPcmSamples = 0L,
                    recoveryPcmSegment = null,
                )
                store.save(restored)
                return RecordingArchive(archive.id, restored, damaged = false, unavailable = false)
            }
            require(sourceCandidates.sumOf { it.third } <= session.recoveryPcmSamples) {
                "Opus recovery PCM does not match the recording manifest"
            }

            val sourceFileNames = sourceCandidates.map { it.first.fileName }.toSet()
            val uncheckpointedPartials = store.uncheckpointedOpusPartials(session.id)
            val discardedPartials = uncheckpointedPartials.mapNotNull { chunk ->
                chunk.takeIf {
                    store.discardUncheckpointedOpusPartial(
                        session.id,
                        it,
                        discardRecoveryPad = it.fileName !in sourceFileNames,
                    )
                }
            }
            if (store.hasUnsealedOpusPartial(session.id)) return archive
            val discardedFileNames = discardedPartials.map { it.fileName }.toSet()
            var restored = session.copy(
                chunks = session.chunks.filterNot { chunk ->
                    chunk.fileName in discardedFileNames &&
                        chunk.fileName !in sourceFileNames &&
                        !store.audioFile(session.id, chunk).isFile
                },
            )
            val padsToClear = pending.map { it.second }.toMutableList()
            for ((sourceChunk, pad, samples) in sourceCandidates) {
                val pcm = pad.read()
                require(pcm.size.toLong() == samples)
                val waveformPeaks = RecordingWaveform.peaks(pcm)
                val sourceWasReplayed = !store.audioFile(restored.id, sourceChunk).isFile &&
                    (sourceChunk.fileName in discardedFileNames || sourceChunk.samples == 0L)
                val existingTarget = restored.chunks
                    .firstOrNull { chunk ->
                        chunk.format == RecordingFormat.Opus &&
                            chunk.segment == sourceChunk.segment &&
                            chunk.index == sourceChunk.index + 1 &&
                            chunk.samples == samples &&
                            store.audioFile(restored.id, chunk).isFile
                    }
                if (sourceWasReplayed && existingTarget != null) {
                    store.discardOpusOutputArtifacts(restored.id, existingTarget)
                    restored = restored.copy(
                        chunks = restored.chunks.filterNot { it.fileName == existingTarget.fileName },
                    )
                }
                val nextIndex = restored.chunks
                    .filter { it.format == RecordingFormat.Opus && it.segment == sourceChunk.segment }
                    .maxOfOrNull { it.index }
                    ?.plus(1) ?: 1
                val target = if (sourceWasReplayed) {
                    RecordingChunk(
                        segment = sourceChunk.segment,
                        index = sourceChunk.index,
                        format = RecordingFormat.Opus,
                    )
                } else {
                    existingTarget ?: RecordingChunk(
                        segment = sourceChunk.segment,
                        index = nextIndex,
                        format = RecordingFormat.Opus,
                    )
                }
                val targetFile = store.audioFile(restored.id, target)
                val recoveredChunk = if (targetFile.isFile) {
                    val existing = RecordingChunk.fromFileName(targetFile.name)
                        ?: error("Invalid Opus recovery target name")
                    val reconciled = OpusOggFile.reconcile(
                        targetFile,
                        existing,
                        C12OggCheckpointJournal(store.opusCheckpointFile(restored.id, existing)).readOrNull(),
                    )
                    require(reconciled.samples == samples) {
                        "Existing Opus recovery target has an unexpected sample count"
                    }
                    reconciled
                } else {
                    val recoveryPad = PcmRecoveryPad(store.opusRecoveryPadFile(restored.id, target))
                    recoveryPad.clear()
                    val writer = C12OpusOggChunkWriter(
                        audioFile = targetFile,
                        checkpointFile = store.opusCheckpointFile(restored.id, target),
                        pad = recoveryPad,
                        encoder = factory(),
                        segment = target.segment,
                        index = target.index,
                    )
                    try {
                        writer.append(pcm, 0, pcm.size)
                        writer.seal().copy(waveformPeaks = waveformPeaks)
                    } finally {
                        writer.close()
                    }.also { padsToClear += recoveryPad }
                }.copy(waveformPeaks = waveformPeaks)
                restored = restored.copy(
                    chunks = (restored.chunks.filterNot { it.fileName == recoveredChunk.fileName } + recoveredChunk).sortedWith(
                        compareBy({ it.segment }, { it.index }),
                    ),
                )
            }
            val finalizationPending = store.hasFinalizationIntentForRecovery(session.id)
            val terminalProblem = if (finalizationPending) RecordingProblem.Storage else RecordingProblem.ProcessEnded
            restored = restored.copy(
                phase = RecordingPhase.Interrupted,
                problem = terminalProblem,
                finalSavePending = finalizationPending,
                recoveryPcmSamples = 0L,
                recoveryPcmSegment = null,
            )
            store.save(restored)
            padsToClear.forEach { it.clear() }
            RecordingArchive(archive.id, restored, damaged = false, unavailable = false)
        } catch (_: Exception) {
            archive
        }
    }
}
