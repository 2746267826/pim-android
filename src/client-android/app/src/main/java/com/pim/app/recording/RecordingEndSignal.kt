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
 * Two persisted jobs carry the same session set. The jobs live in the system's job store, not in
 * app-private files, and [JobInfo.Builder.setExtras] documents that the extras are persisted.
 * Keeping a second slot means an executed job cannot make the signal unreadable while the system
 * retires that job. The store reads through the binder every time, so a completely new app process
 * or a fresh store instance sees the same signal.
 */
internal class AndroidRecordingEndSignalStore(
    context: Context,
    private val scheduler: RecordingEndSignalScheduler? =
        context.applicationContext.getSystemService(JobScheduler::class.java)
            ?.let(::SystemRecordingEndSignalScheduler),
) : RecordingEndSignalStore {
    private val appContext = context.applicationContext

    @Synchronized
    override fun mark(sessionId: String) {
        require(validSessionId(sessionId)) { "Invalid recording session identity" }
        val current = readIds()
        if (sessionId in current) return
        if (current.size >= MAX_SESSIONS) {
            throw IOException("Recording end signal store is full")
        }
        write(current + sessionId)
    }

    @Synchronized
    override fun contains(sessionId: String): Boolean = sessionId in readIds()

    @Synchronized
    override fun clear(sessionId: String) {
        val current = readIds()
        if (sessionId !in current) return
        writeOrCancel(current - sessionId)
    }

    @Synchronized
    override fun retain(sessionIds: Set<String>) {
        val current = readIds()
        val retained = current.intersect(sessionIds)
        if (retained == current) return
        writeOrCancel(retained)
    }

    @Synchronized
    override fun snapshot(): RecordingEndSignalSnapshot =
        RecordingEndSignalSnapshot.Known(readIds())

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
        if (ids.isNullOrEmpty()) return EndSignalJobReconcile.Done
        val jobScheduler = scheduler ?: return EndSignalJobReconcile.Retry
        val scheduled = runCatching {
            jobScheduler.schedule(
                buildJob(appContext, alternateJobId(jobId), ids, generation ?: 0L),
            )
        }.getOrNull() == JobScheduler.RESULT_SUCCESS
        return if (scheduled) EndSignalJobReconcile.Done else EndSignalJobReconcile.Retry
    }

    private fun readIds(): Set<String> {
        val jobScheduler = scheduler ?: return emptySet()
        val ids = linkedSetOf<String>()
        for (jobId in JOB_IDS) {
            val job = runCatching { jobScheduler.pending(jobId) }.getOrNull() ?: continue
            ids += sessionIds(job.extras)
        }
        return ids
    }

    private fun writeOrCancel(ids: Set<String>) {
        if (ids.isEmpty()) cancelJobs() else write(ids)
    }

    private fun write(ids: Set<String>) {
        val jobScheduler = scheduler ?: throw IOException("JobScheduler is unavailable")
        var firstFailure: Exception? = null
        var scheduled = 0
        for (jobId in JOB_IDS) {
            try {
                val result = jobScheduler.schedule(buildJob(appContext, jobId, ids))
                if (result != JobScheduler.RESULT_SUCCESS) {
                    throw IOException("Recording end signal job was not scheduled: $result")
                }
                scheduled += 1
            } catch (error: Exception) {
                if (firstFailure == null) firstFailure = error else firstFailure.addSuppressed(error)
            }
        }
        if (scheduled == 0) {
            throw IOException("Recording end signal jobs could not be scheduled", firstFailure)
        }
        if (!readIds().containsAll(ids)) {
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
        if (readIds().isNotEmpty()) {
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
