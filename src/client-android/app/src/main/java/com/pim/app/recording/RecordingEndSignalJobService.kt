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

    override fun onStartJob(params: JobParameters): Boolean {
        val reconcile = (platform ?: AndroidRecordingEndSignalJobPlatform(this)).reconcile(params)
        // Keeping the job pending when the alternate slot could not be re-registered makes the
        // failure observable to the platform instead of silently losing the durable signal.
        return reconcile == EndSignalJobReconcile.Retry
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
