package com.pim.app.recording

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * A durable "the user requested the end of this recording" signal.
 *
 * The production implementation is owned by the Android system rather than by app-private
 * files, so it remains readable after the recording process dies even when the manifest,
 * finalization intents and every failure marker cannot be written.
 */
sealed interface RecordingEndSignalSnapshot {
    data class Known(val sessionIds: Set<String>) : RecordingEndSignalSnapshot
    data object Unknown : RecordingEndSignalSnapshot
}

interface RecordingEndSignalStore {
    @Throws(IOException::class)
    fun mark(sessionId: String)

    fun contains(sessionId: String): Boolean

    @Throws(IOException::class)
    fun clear(sessionId: String)

    fun retain(sessionIds: Set<String>) = Unit

    fun snapshot(): RecordingEndSignalSnapshot = RecordingEndSignalSnapshot.Known(emptySet())

    object None : RecordingEndSignalStore {
        override fun mark(sessionId: String) = Unit
        override fun contains(sessionId: String) = false
        override fun clear(sessionId: String) = Unit
    }
}

internal enum class EndSignalJobReconcile { Done, Retry }

internal interface RecordingEndSignalScheduler {
    fun schedule(job: JobInfo): Int
    fun cancel(jobId: Int)
    fun pending(jobId: Int): JobInfo?
}

private class SystemRecordingEndSignalScheduler(
    private val scheduler: JobScheduler,
) : RecordingEndSignalScheduler {
    override fun schedule(job: JobInfo): Int = scheduler.schedule(job)
    override fun cancel(jobId: Int) = scheduler.cancel(jobId)
    override fun pending(jobId: Int): JobInfo? = scheduler.getPendingJob(jobId)
}

private object RecordingEndSignalProcessMutex

/**
 * The system-held production implementation.
 *
 * Two persisted jobs carry the same session set and a monotonically increasing generation. The jobs
 * live in the system's job store, not in app-private files, and [JobInfo.Builder.setExtras]
 * documents that the extras are persisted. Keeping a second slot means an executed job cannot make
 * the signal unreadable while the system retires that job, and the generation lets a reader ignore
 * a slot that a callback did not manage to update. The store reads through the binder every time,
 * so a completely new app process or a fresh store instance sees the same signal.
 */
internal class AndroidRecordingEndSignalStore(
    context: Context,
    private val scheduler: RecordingEndSignalScheduler? =
        context.applicationContext.getSystemService(JobScheduler::class.java)
            ?.let(::SystemRecordingEndSignalScheduler),
) : RecordingEndSignalStore {
    private val appContext = context.applicationContext

    private data class Slot(val ids: Set<String>, val generation: Long)

    private sealed interface SlotQuery {
        data class Found(val job: JobInfo) : SlotQuery
        data object Absent : SlotQuery
        data object Unknown : SlotQuery
    }

    private sealed interface State {
        data class Known(
            val slots: Map<Int, Slot>,
            val generation: Long?,
            val ids: Set<String>,
        ) : State {
            fun fullyCommitted(ids: Set<String>): Boolean =
                if (generation == null) {
                    slots.isEmpty() && ids.isEmpty()
                } else {
                    JOB_IDS.all { jobId ->
                        slots[jobId]?.let { it.generation == generation && it.ids == ids } == true
                    }
                }
        }

        data object Unknown : State
    }

    override fun mark(sessionId: String) {
        require(validSessionId(sessionId)) { "Invalid recording session identity" }
        synchronized(RecordingEndSignalProcessMutex) {
            val current = requireKnown()
            val target = current.ids + sessionId
            if (target.size > MAX_SESSIONS) {
                throw IOException("Recording end signal store is full")
            }
            if (current.fullyCommitted(target)) return
            write(target)
        }
    }

    override fun contains(sessionId: String): Boolean = synchronized(RecordingEndSignalProcessMutex) {
        when (val state = readState()) {
            is State.Known -> sessionId in state.ids
            State.Unknown -> false
        }
    }

    override fun clear(sessionId: String) {
        synchronized(RecordingEndSignalProcessMutex) {
            val current = requireKnown()
            val target = current.ids - sessionId
            if (current.fullyCommitted(target)) return
            write(target)
        }
    }

    override fun retain(sessionIds: Set<String>) {
        synchronized(RecordingEndSignalProcessMutex) {
            val current = requireKnown()
            val retained = current.ids.intersect(sessionIds)
            if (current.fullyCommitted(retained)) return
            write(retained)
        }
    }

    override fun snapshot(): RecordingEndSignalSnapshot = synchronized(RecordingEndSignalProcessMutex) {
        when (val state = readState()) {
            is State.Known -> RecordingEndSignalSnapshot.Known(state.ids)
            State.Unknown -> RecordingEndSignalSnapshot.Unknown
        }
    }

    internal fun clearAll() {
        synchronized(RecordingEndSignalProcessMutex) {
            cancelJobs()
        }
    }

    internal fun reconcileExecutedJob(
        jobId: Int,
        generation: Long?,
        ids: Set<String>?,
    ): EndSignalJobReconcile = synchronized(RecordingEndSignalProcessMutex) {
        // The callback's own extras are deliberately ignored: a slot may have been executed after a
        // newer generation changed the signal, so replaying its ids could resurrect a cleared id.
        when (val state = readState()) {
            State.Unknown -> EndSignalJobReconcile.Retry
            is State.Known -> {
                if (state.slots.isEmpty()) return@synchronized EndSignalJobReconcile.Done
                try {
                    write(state.ids)
                    EndSignalJobReconcile.Done
                } catch (_: Exception) {
                    EndSignalJobReconcile.Retry
                }
            }
        }
    }

    private fun requireKnown(): State.Known = when (val state = readState()) {
        is State.Known -> state
        State.Unknown -> throw IOException("Recording end signal state is unreadable")
    }

    /**
     * Reads both slots. A query failure is not an empty signal: it says nothing about the slot's
     * contents, so callers must fail closed instead of pruning or overwriting it.
     */
    private fun readState(): State {
        val jobScheduler = scheduler ?: return State.Unknown
        val slots = linkedMapOf<Int, Slot>()
        for (jobId in JOB_IDS) {
            when (val query = querySlot(jobScheduler, jobId)) {
                SlotQuery.Unknown -> return State.Unknown
                SlotQuery.Absent -> Unit
                is SlotQuery.Found ->
                    slots[jobId] = Slot(sessionIds(query.job.extras), generation(query.job.extras) ?: 0L)
            }
        }
        val newest = slots.values.maxOfOrNull { it.generation }
        val ids = if (newest == null) {
            emptySet()
        } else {
            slots.values.filter { it.generation == newest }.flatMap { it.ids }.toSet()
        }
        return State.Known(slots, newest, ids)
    }

    /**
     * Android 14's public JobSchedulerImpl converts a failed binder call into `null`, exactly like
     * a slot that is not pending. A persisted probe job is the cross-signal that distinguishes a
     * confirmed absence from an unreadable system store. The probe is established through the same
     * public API, so a binder failure yields a failed schedule and therefore Unknown, never empty.
     */
    private fun querySlot(jobScheduler: RecordingEndSignalScheduler, jobId: Int): SlotQuery {
        if (!probeReadable(jobScheduler)) return SlotQuery.Unknown
        val job = try {
            jobScheduler.pending(jobId)
        } catch (_: Exception) {
            return SlotQuery.Unknown
        }
        if (job != null) return SlotQuery.Found(job)
        return if (probeReadable(jobScheduler)) SlotQuery.Absent else SlotQuery.Unknown
    }

    private fun probeReadable(jobScheduler: RecordingEndSignalScheduler): Boolean {
        val existing = try {
            jobScheduler.pending(PROBE_JOB_ID)
        } catch (_: Exception) {
            return false
        }
        if (existing != null) return probeToken(existing.extras) == PROBE_TOKEN

        val result = try {
            jobScheduler.schedule(buildProbeJob(appContext))
        } catch (_: Exception) {
            return false
        }
        if (result != JobScheduler.RESULT_SUCCESS) return false
        val repaired = try {
            jobScheduler.pending(PROBE_JOB_ID)
        } catch (_: Exception) {
            return false
        }
        return repaired != null && probeToken(repaired.extras) == PROBE_TOKEN
    }

    /**
     * Writes the exact set at a new generation. Success requires both slots to hold that generation
     * and exactly that set; a single slot landing is reported as a failure even though a reader can
     * already see the new set through the slot that did commit. An empty set is written as an empty
     * generation instead of being cancelled, so a stale executed callback cannot resurrect an id
     * after the logical signal became empty.
     */
    private fun write(ids: Set<String>) {
        val jobScheduler = scheduler ?: throw IOException("JobScheduler is unavailable")
        val current = requireKnown()
        val generation = nextGeneration(current.generation)
        var firstFailure: Exception? = null
        for (jobId in JOB_IDS) {
            try {
                val result = jobScheduler.schedule(buildJob(appContext, jobId, ids, generation))
                if (result != JobScheduler.RESULT_SUCCESS) {
                    throw IOException("Recording end signal job was not scheduled: $result")
                }
            } catch (error: Exception) {
                if (firstFailure == null) firstFailure = error else firstFailure.addSuppressed(error)
            }
        }
        val verified = readState()
        val committed = verified is State.Known &&
            verified.generation == generation &&
            JOB_IDS.all { jobId ->
                verified.slots[jobId]?.let { it.generation == generation && it.ids == ids } == true
            }
        if (!committed) {
            throw IOException("Recording end signal jobs were not committed", firstFailure)
        }
    }

    private fun nextGeneration(current: Long?): Long {
        val generation = current ?: 0L
        if (generation == Long.MAX_VALUE) {
            throw IOException("Recording end signal generation is exhausted")
        }
        return generation + 1
    }

    private fun cancelJobs() {
        val jobScheduler = scheduler ?: throw IOException("JobScheduler is unavailable")
        var firstFailure: Exception? = null
        for (jobId in JOB_IDS) {
            try {
                jobScheduler.cancel(jobId)
                if (jobScheduler.pending(jobId) != null) {
                    throw IOException("Recording end signal job was not cancelled")
                }
            } catch (error: Exception) {
                if (firstFailure == null) firstFailure = error else firstFailure.addSuppressed(error)
            }
        }
        val state = readState()
        if (state is State.Known && state.ids.isNotEmpty()) {
            throw IOException("Recording end signal jobs were not cancelled", firstFailure)
        }
        runCatching { jobScheduler.cancel(PROBE_JOB_ID) }
    }

    companion object {
        internal const val JOB_ID = 0x434F0531
        internal const val JOB_ID_BACKUP = 0x434F0532
        private const val PROBE_JOB_ID = 0x434F0533
        internal val JOB_IDS = intArrayOf(JOB_ID, JOB_ID_BACKUP)
        internal const val KEY_SESSION_IDS = "com.pim.app.recording.endSignal.sessions"
        internal const val KEY_GENERATION = "com.pim.app.recording.endSignal.generation"
        private const val KEY_PROBE_TOKEN = "com.pim.app.recording.endSignal.probe"
        private const val PROBE_TOKEN = "readable"
        internal val LATENCY_MILLIS: Long = TimeUnit.DAYS.toMillis(3650)
        private const val MAX_SESSIONS = 32

        internal fun buildJob(
            context: Context,
            jobId: Int,
            ids: Collection<String>,
            generation: Long = 0L,
        ): JobInfo {
            val extras = PersistableBundle().apply {
                putStringArray(KEY_SESSION_IDS, ids.sorted().toTypedArray())
                putLong(KEY_GENERATION, generation)
            }
            return JobInfo.Builder(
                jobId,
                ComponentName(context, RecordingEndSignalJobService::class.java),
            )
                .setPersisted(true)
                .setMinimumLatency(LATENCY_MILLIS)
                .setExtras(extras)
                .build()
        }

        private fun buildProbeJob(context: Context): JobInfo =
            JobInfo.Builder(
                PROBE_JOB_ID,
                ComponentName(context, RecordingEndSignalJobService::class.java),
            )
                .setPersisted(true)
                .setMinimumLatency(LATENCY_MILLIS)
                .setExtras(
                    PersistableBundle().apply {
                        putString(KEY_PROBE_TOKEN, PROBE_TOKEN)
                    },
                )
                .build()

        internal fun alternateJobId(jobId: Int): Int =
            if (jobId == JOB_ID) JOB_ID_BACKUP else JOB_ID

        internal fun sessionIds(extras: PersistableBundle?): Set<String> = runCatching {
            extras?.getStringArray(KEY_SESSION_IDS)
                .orEmpty()
                .filter(::validSessionId)
                .toSet()
        }.getOrDefault(emptySet())

        internal fun generation(extras: PersistableBundle?): Long? = runCatching {
            extras?.getLong(KEY_GENERATION)
        }.getOrNull()

        private fun probeToken(extras: PersistableBundle?): String? = runCatching {
            extras?.getString(KEY_PROBE_TOKEN)
        }.getOrNull()

        internal fun validSessionId(value: String): Boolean =
            runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    }
}
