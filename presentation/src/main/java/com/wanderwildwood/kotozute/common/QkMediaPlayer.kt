package com.wanderwildwood.kotozute.common

import android.media.MediaPlayer
import android.media.PlaybackParams

// singleton class for a media player that can be re-used throughout the app
// because we probably don't ever want to play multiple media files at the
// same time
object QkMediaPlayer : MediaPlayer() {
    private var onCompletionListener: OnCompletionListener? = null

    enum class PlayingState {
        None,
        Stopped,
        Playing,
        Paused
    }
    private var playingState = PlayingState.Stopped

    /**
     * How fast to play, for the sound loaded now; the next one starts at 1 again unless it
     * asks. Kept here and given to the platform only once it plays: setting it on a paused
     * player starts it.
     */
    var speed: Float = 1f
        set(value) {
            field = value
            if (playingState == PlayingState.Playing) applySpeed()
        }

    /** Whether the platform was ever told a speed. Until then there is nothing to put back. */
    private var speedTold = false

    private fun applySpeed() {
        if (speed == 1f && !speedTold) return
        // A platform that will not change it plays on at the speed it had.
        runCatching { playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f) }
        speedTold = true
    }

    override fun start() {
        playingState = PlayingState.Playing
        super.start()
        applySpeed()
    }

    override fun pause() {
        playingState = PlayingState.Paused
        super.pause()
    }

    override fun reset() {
        if (playingState != PlayingState.Stopped)
            stop()
        onCompletionListener = null
        speed = 1f
        // An error listener belongs to whoever set it up for the sound before; the next user
        // sets its own.
        super.setOnErrorListener(null)
        super.reset()
    }

    override fun stop() {
        playingState = PlayingState.Stopped
        super.stop()
        onCompletionListener?.onCompletion(this)    // and manually call on completion handler
    }

    override fun setOnCompletionListener(listener: OnCompletionListener?) {
        onCompletionListener = listener
        super.setOnCompletionListener(listener)
    }
}