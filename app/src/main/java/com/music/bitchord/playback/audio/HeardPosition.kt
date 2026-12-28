package com.music.bitchord.playback.audio

/**
 * Where a sink's song was at one instant, so a reader can carry it forward to now.
 *
 * `ExoPlayer.getCurrentPosition()` is not a clock: it returns the position of the player's last pass, and since
 * Media3 schedules those passes by how full the output buffer is, it stands still between them. On the M6 that is
 * about 250 ms, on a float route with a long buffer more. Anything that compares two players needs this instead.
 */
class HeardPosition(private val positionUs: Long, private val atNanos: Long) {
    /**
     * Song position in ms at [nowNanos], or null when the reading is too far from that instant to
     * carry. The line is straight both ways: an instant before the reading carries backwards by
     * the same rate, so a caller comparing at another player's instant gets that instant's
     * position, not this reading's clamped to now.
     */
    fun msAt(nowNanos: Long, speed: Float): Double? {
        val ageNanos = nowNanos - atNanos
        if (ageNanos > MAX_AGE_NANOS || ageNanos < -MAX_AGE_NANOS) return null
        return positionUs / 1_000.0 + ageNanos / 1_000_000.0 * speed
    }

    private companion object {
        /** The longest pass Media3 plans is half of the longest output buffer, about 2 s. */
        const val MAX_AGE_NANOS = 3_000_000_000L
    }
}
