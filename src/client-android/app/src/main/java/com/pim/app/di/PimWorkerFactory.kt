package com.pim.app.di

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.pim.app.mobile.sync.MobileSyncWorker
import com.pim.app.notifications.NotificationActionWorker
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PimWorkerFactory @Inject constructor(
    private val mobileSyncWorkerFactory: MobileSyncWorker.Factory,
    private val notificationActionWorkerFactory: NotificationActionWorker.Factory,
    private val noteUploadWorkerFactory: com.pim.app.notes.NoteUploadWorker.Factory,
    private val noteAutoSubmitWorkerFactory: com.pim.app.notes.NoteAutoSubmitWorker.Factory,
) : WorkerFactory() {

    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): ListenableWorker? {
        return when (workerClassName) {
            MobileSyncWorker::class.java.name ->
                mobileSyncWorkerFactory.create(appContext, workerParameters)
            NotificationActionWorker::class.java.name ->
                notificationActionWorkerFactory.create(appContext, workerParameters)
            com.pim.app.notes.NoteUploadWorker::class.java.name -> noteUploadWorkerFactory.create(appContext, workerParameters)
            com.pim.app.notes.NoteAutoSubmitWorker::class.java.name -> noteAutoSubmitWorkerFactory.create(appContext, workerParameters)
            com.pim.app.notes.NoteMaterialCleanupWorker::class.java.name ->
                com.pim.app.notes.NoteMaterialCleanupWorker(appContext, workerParameters)
            else -> null
        }
    }
}
