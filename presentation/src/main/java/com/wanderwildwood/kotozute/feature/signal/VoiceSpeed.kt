package com.wanderwildwood.kotozute.feature.signal

/** How fast a voice message can play. */
object VoiceSpeed {

    /** Upstream's four, in the order its button goes through them (`PlaybackSpeedToggleTextView`). */
    private val ALL = listOf(1f, 1.5f, 2f, 0.5f)

    /** [speed] if it is one of them, and as it was spoken if not. */
    fun orNormal(speed: Float): Float = if (speed in ALL) speed else 1f

    fun after(speed: Float): Float = ALL[(ALL.indexOf(speed) + 1) % ALL.size]
}
