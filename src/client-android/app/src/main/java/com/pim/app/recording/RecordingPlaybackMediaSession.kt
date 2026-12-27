package com.pim.app.recording

import android.content.Context
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.SystemClock

/**
 * Exposes the in-page recorder player to Android's lock-screen and system media controls. The
 * playback controller remains the single source of truth for file boundaries and PCM positions.
 */
internal class RecordingPlaybackMediaSession(
    context: Context,
    private val controller: RecordingPlaybackController,
) {
    private val session = MediaSession(context, "PIM录音回放")
    private var released = false

    init {
        session.setFlags(
            MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
        )
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                if (controller.state.value.phase == RecordingPlaybackPhase.Paused) controller.resume()
            }

            override fun onPause() {
                controller.pause()
            }

            override fun onStop() {
                controller.stop()
            }

            override fun onSeekTo(pos: Long) {
                controller.seekToCurrent(pos * RecordingPolicy.SAMPLE_RATE / 1000L)
            }
        })
    }

    fun publish(state: RecordingPlaybackState) {
        if (released) return
        val playbackState = when (state.phase) {
            RecordingPlaybackPhase.Preparing -> PlaybackState.STATE_BUFFERING
            RecordingPlaybackPhase.Playing -> PlaybackState.STATE_PLAYING
            RecordingPlaybackPhase.Paused -> PlaybackState.STATE_PAUSED
            RecordingPlaybackPhase.Ended -> PlaybackState.STATE_STOPPED
            RecordingPlaybackPhase.Failed,
            RecordingPlaybackPhase.Idle -> PlaybackState.STATE_NONE
        }
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(
                    playbackState,
                    state.positionMillis,
                    if (state.playing) state.rate else 0f,
                    SystemClock.elapsedRealtime(),
                )
                .build(),
        )
        val metadata = android.media.MediaMetadata.Builder()
            .putString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID, state.sessionId ?: "")
            .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, "录音回放")
            .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, state.durationMillis)
            .build()
        session.setMetadata(metadata)
        session.isActive = state.active
    }

    fun release() {
        if (released) return
        released = true
        session.isActive = false
        session.release()
    }
}
