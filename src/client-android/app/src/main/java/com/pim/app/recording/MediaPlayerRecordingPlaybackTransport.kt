package com.pim.app.recording

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import java.io.File

internal class MediaPlayerRecordingPlaybackTransport(
    private val listener: RecordingPlaybackTransport.Listener,
) : RecordingPlaybackTransport {
    private var player: MediaPlayer? = null
    private var prepared = false
    private var rate = RecordingPlaybackController.DEFAULT_RATE
    private var seekPending = false
    private var startAfterSeek = false

    internal var pauseCalls: Int = 0
        private set
    internal var lastSeekSamples: Long = 0L
        private set
    internal val appliedSpeed: Float?
        get() = runCatching { player?.playbackParams?.speed }.getOrNull()
    internal val nativeIsPlaying: Boolean
        get() = runCatching { player?.isPlaying == true }.getOrDefault(false)

    override fun load(file: File, startSamples: Long, totalSamples: Long, rate: Float) {
        release()
        this.rate = rate
        lastSeekSamples = startSamples
        val media = MediaPlayer()
        player = media
        try {
            media.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            media.setDataSource(file.absolutePath)
            media.setOnPreparedListener { ready ->
                if (ready !== player) return@setOnPreparedListener
                prepared = true
                if (startSamples > 0L) {
                    seekPending = true
                    runCatching { ready.seekTo(millis(startSamples), MediaPlayer.SEEK_CLOSEST) }
                } else {
                    seekPending = false
                }
                listener.onPrepared(this)
            }
            media.setOnSeekCompleteListener { done ->
                if (done !== player) return@setOnSeekCompleteListener
                seekPending = false
                if (startAfterSeek) {
                    startAfterSeek = false
                    runCatching {
                        done.start()
                        applyRate(done)
                    }
                }
            }
            media.setOnCompletionListener { done ->
                if (done === player) listener.onCompleted(this)
            }
            media.setOnErrorListener { failed, _, _ ->
                if (failed === player) listener.onError(this)
                true
            }
            media.prepareAsync()
        } catch (_: Exception) {
            release()
            listener.onError(this)
        }
    }

    override fun play(rate: Float) {
        this.rate = rate
        val media = player ?: return
        if (!prepared) return
        if (seekPending) {
            startAfterSeek = true
        } else {
            media.start()
            applyRate(media)
        }
    }

    override fun pause() {
        startAfterSeek = false
        runCatching { player?.pause() }
        pauseCalls++
    }

    override fun seekTo(samples: Long) {
        lastSeekSamples = samples
        seekPending = true
        runCatching { player?.seekTo(millis(samples), MediaPlayer.SEEK_CLOSEST) }
    }

    override fun setRate(rate: Float) {
        this.rate = rate
        val media = player ?: return
        if (runCatching { media.isPlaying }.getOrDefault(false)) applyRate(media)
    }

    override fun positionSamples(): Long =
        if (prepared) {
            (player?.currentPosition?.toLong() ?: 0L) * RecordingPolicy.SAMPLE_RATE / 1000L
        } else {
            0L
        }

    override fun release() {
        prepared = false
        seekPending = false
        startAfterSeek = false
        runCatching { player?.release() }
        player = null
    }

    private fun applyRate(media: MediaPlayer) {
        if (!prepared) return
        runCatching { media.setPlaybackParams(PlaybackParams().setSpeed(rate).setPitch(1f)) }
    }

    private fun millis(samples: Long): Long =
        samples * 1000L / RecordingPolicy.SAMPLE_RATE
}
