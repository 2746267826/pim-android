package com.pim.app.recording

import java.io.IOException

/**
 * A durable "the user requested the end of this recording" signal.
 *
 * The production implementation is owned by the Android system rather than by app-private
 * files, so it remains readable after the recording process dies even when the manifest,
 * finalization intents and every failure marker cannot be written.
 */
interface RecordingEndSignalStore {
    @Throws(IOException::class)
    fun mark(sessionId: String)

    fun contains(sessionId: String): Boolean

    @Throws(IOException::class)
    fun clear(sessionId: String)

    fun retain(sessionIds: Set<String>) = Unit

    object None : RecordingEndSignalStore {
        override fun mark(sessionId: String) = Unit
        override fun contains(sessionId: String) = false
        override fun clear(sessionId: String) = Unit
    }
}
