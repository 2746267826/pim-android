package com.pim.app.recording

import android.app.job.JobParameters
import android.app.job.JobService

internal interface RecordingEndSignalJobPlatform {
    fun reconcile(params: JobParameters): EndSignalJobReconcile
    fun finished(params: JobParameters, wantsReschedule: Boolean)
}

private class AndroidRecordingEndSignalJobPlatform(
    private val service: JobService,
) : RecordingEndSignalJobPlatform {
    override fun reconcile(params: JobParameters): EndSignalJobReconcile = try {
        AndroidRecordingEndSignalStore(service).reconcileExecutedJob(
            jobId = params.jobId,
            generation = AndroidRecordingEndSignalStore.generation(params.extras),
            ids = AndroidRecordingEndSignalStore.sessionIds(params.extras),
        )
    } catch (_: Exception) {
        EndSignalJobReconcile.Retry
    }

    override fun finished(params: JobParameters, wantsReschedule: Boolean) {
        service.jobFinished(params, wantsReschedule)
    }
}

/**
 * Keeps the persisted end-signal job pending if the system ever executes it.
 *
 * The job normally runs ten years after the end action. Re-registering the same extras in the
 * alternate slot before this job is retired avoids losing the signal merely because the platform
 * decided to execute the long-latency job.
 */
class RecordingEndSignalJobService : JobService() {
    internal var platform: RecordingEndSignalJobPlatform? = null
    @Volatile private var retryOutstanding = false

    override fun onStartJob(params: JobParameters): Boolean {
        val target = platform ?: AndroidRecordingEndSignalJobPlatform(this)
        val reconcile = target.reconcile(params)
        if (reconcile != EndSignalJobReconcile.Retry) {
            retryOutstanding = false
            return false
        }
        retryOutstanding = true
        // Retry must be expressed through the platform contract. Returning true without finishing
        // leaves Android waiting until timeout; jobFinished(params, true) asks for a replacement.
        return try {
            target.finished(params, true)
            true
        } catch (_: Exception) {
            true
        }
    }

    override fun onStopJob(params: JobParameters): Boolean = retryOutstanding
}
