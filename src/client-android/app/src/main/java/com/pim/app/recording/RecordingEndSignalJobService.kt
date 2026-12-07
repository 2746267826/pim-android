package com.pim.app.recording

import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService

/**
 * Keeps the persisted end-signal job pending if the system ever executes it.
 *
 * The job normally runs ten years after the end action. Re-registering the same extras in the
 * alternate slot before this job is retired avoids losing the signal merely because the platform
 * decided to execute the long-latency job.
 */
class RecordingEndSignalJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val ids = AndroidRecordingEndSignalStore.sessionIds(params.extras)
        if (ids.isNotEmpty()) {
            runCatching {
                getSystemService(JobScheduler::class.java)?.schedule(
                    AndroidRecordingEndSignalStore.buildJob(
                        this,
                        AndroidRecordingEndSignalStore.alternateJobId(params.jobId),
                        ids,
                    ),
                )
            }
        }
        return false
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
