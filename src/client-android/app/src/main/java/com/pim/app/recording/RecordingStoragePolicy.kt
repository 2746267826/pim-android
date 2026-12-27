package com.pim.app.recording

import android.util.Log
import java.io.IOException

internal object RecordingStoragePolicy {
    const val MIN_START_BYTES = 64L * 1024 * 1024
    const val MIN_CONTINUE_BYTES = MIN_START_BYTES

    fun canStart(availableBytes: Long): Boolean = availableBytes >= MIN_START_BYTES
    fun canContinue(availableBytes: Long): Boolean = canStart(availableBytes)

    fun problemFor(error: Throwable): RecordingProblem = when (error) {
        is SecurityException -> RecordingProblem.Permission
        is IOException -> {
            Log.e("PimRecording", "Recording file write failed (${error.javaClass.simpleName})")
            RecordingProblem.Storage
        }
        else -> RecordingProblem.Input
    }
}

data class RecordingStorageNotice(
    val availableBytes: Long,
    val requiredBytes: Long = RecordingStoragePolicy.MIN_START_BYTES,
)
