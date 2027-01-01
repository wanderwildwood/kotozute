package com.wanderwildwood.kotozute.moving

/** When a message is answered by itself because the phone is on the move. No Android in here. */
object MovingReply {

    /** 15 mph, in meters a second: faster than walking, running or an easy bicycle ride. */
    const val MOVING_SPEED = 6.7f

    /** A position wider than this is not one to take a speed from. */
    const val WIDEST_FIX_METERS = 100f

    /** Nobody is answered by itself twice within this. Two phones doing this to each other stop here. */
    const val ONCE_PER = 60 * 60 * 1000L

    /** A message older than this when it gets here (the phone was off) is not answered. */
    const val TOO_OLD = 10 * 60 * 1000L

    /** After a look that found the phone standing still, the next look waits this long: GPS costs battery. */
    const val LOOK_AGAIN_AFTER = 3 * 60 * 1000L

    private const val KEPT = 200

    fun isMoving(hasSpeed: Boolean, speed: Float, accuracyMeters: Float?, speedAccuracy: Float?): Boolean {
        if (!hasSpeed || speed < MOVING_SPEED) return false
        if (accuracyMeters != null && accuracyMeters > WIDEST_FIX_METERS) return false
        // A speed that may be half wrong is a guess, and indoors GPS makes those.
        return speedAccuracy == null || speedAccuracy < speed / 2
    }

    fun isFresh(messageDate: Long, now: Long) = now - messageDate <= TOO_OLD

    fun mayLook(lastStill: Long, now: Long) = lastStill > now || now - lastStill >= LOOK_AGAIN_AFTER

    /** [log] is "time key" lines. */
    fun answeredLately(log: String, key: String, now: Long): Boolean =
        entries(log).any { (time, who) -> who == key && now - time in 0 until ONCE_PER }

    fun noteAnswered(log: String, key: String, now: Long): String =
        (entries(log).filter { (time, who) -> who != key && now - time in 0 until ONCE_PER } + (now to key))
            .joinToString("\n") { (time, who) -> "$time $who" }

    /** The messages sent by themselves, for the words under them: "date key" lines, the newest kept. */
    fun noteSent(log: String, key: String, date: Long): String =
        (entries(log) + (date to key)).takeLast(KEPT).joinToString("\n") { (time, who) -> "$time $who" }

    fun wasSentByItself(log: String, key: String, date: Long): Boolean =
        log.isNotEmpty() && entries(log).any { it.first == date && it.second == key }

    private fun entries(log: String): List<Pair<Long, String>> = log.lineSequence().mapNotNull { line ->
        val time = line.substringBefore(' ').toLongOrNull() ?: return@mapNotNull null
        line.substringAfter(' ', "").takeIf { it.isNotEmpty() }?.let { time to it }
    }.toList()

    fun textKey(threadId: Long) = "text:$threadId"
}
