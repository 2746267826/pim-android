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

    private sealed interface State {
        data class Known(
            val slots: Map<Int, Slot>,
            val generation: Long?,
            val ids: Set<String>,
        ) : State

        data object Unknown : State
    }

    @Synchronized
    override fun mark(sessionId: String) {
        require(validSessionId(sessionId)) { "Invalid recording session identity" }
        val current = requireKnown()
        if (sessionId in current.ids) return
        if (current.ids.size >= MAX_SESSIONS) {
            throw IOException("Recording end signal store is full")
        }
        write(current.ids + sessionId)
    }

    @Synchronized
    override fun contains(sessionId: String): Boolean = when (val state = readState()) {
        is State.Known -> sessionId in state.ids
        State.Unknown -> false
    }

    @Synchronized
    override fun clear(sessionId: String) {
        val current = requireKnown()
        if (sessionId !in current.ids) return
        write(current.ids - sessionId)
    }

    @Synchronized
    override fun retain(sessionIds: Set<String>) {
        val current = requireKnown()
        val retained = current.ids.intersect(sessionIds)
        if (retained == current.ids) return
        write(retained)
    }

    @Synchronized
    override fun snapshot(): RecordingEndSignalSnapshot = when (val state = readState()) {
        is State.Known -> RecordingEndSignalSnapshot.Known(state.ids)
        State.Unknown -> RecordingEndSignalSnapshot.Unknown
    }

    @Synchronized
    internal fun clearAll() {
        cancelJobs()
    }

    @Synchronized
    internal fun reconcileExecutedJob(
        jobId: Int,
        generation: Long?,
        ids: Set<String>?,
    ): EndSignalJobReconcile {
        // The callback's own extras are deliberately ignored: a slot may have been executed after a
        // newer generation changed the signal, so replaying its ids could resurrect a cleared id.
        val state = readState()
        if (state is State.Unknown) return EndSignalJobReconcile.Retry
        state as State.Known
        if (state.slots.isEmpty()) return EndSignalJobReconcile.Done
        return try {
            write(state.ids)
            EndSignalJobReconcile.Done
        } catch (_: Exception) {
            EndSignalJobReconcile.Retry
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
            val job = try {
                jobScheduler.pending(jobId)
            } catch (_: Exception) {
                return State.Unknown
            } ?: continue
            slots[jobId] = Slot(sessionIds(job.extras), generation(job.extras) ?: 0L)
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
     * Writes the exact set at a new generation. Success requires both slots to hold that generation
     * and exactly that set; a single slot landing is reported as a failure even though a reader can
     * already see the new set through the slot that did commit. An empty set is written as an empty
     * generation instead of being cancelled, so a stale executed callback cannot resurrect an id
     * after the logical signal became empty.
     */
    private fun write(ids: Set<String>) {
        val jobScheduler = scheduler ?: throw IOException("JobScheduler is unavailable")
        val current = requireKnown()
        val generation = (current.generation ?: 0L) + 1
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
    }

    companion object {
        internal const val JOB_ID = 0x434F0531
        internal const val JOB_ID_BACKUP = 0x434F0532
        internal val JOB_IDS = intArrayOf(JOB_ID, JOB_ID_BACKUP)
        internal const val KEY_SESSION_IDS = "com.pim.app.recording.endSignal.sessions"
        internal const val KEY_GENERATION = "com.pim.app.recording.endSignal.generation"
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

        internal fun validSessionId(value: String): Boolean =
            runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    }
}
