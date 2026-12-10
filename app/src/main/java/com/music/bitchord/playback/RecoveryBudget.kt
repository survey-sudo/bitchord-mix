package com.music.bitchord.playback

/**
 * How many times each track has been picked up off the floor, so a stream that
 * fails the same way every time stops rather than loops.
 *
 * The budget exists to stop *looping*, not to hold a grudge: a failure that
 * comes after the previous retry has played on for [progressRefillsMs] is a new
 * failure of a track that is playing, not the same one coming back, so it gets
 * a full budget again. Without that, a long track that stalls three times over
 * five minutes — each time recovering and playing on for a minute or more —
 * used up [PlaybackService.MAX_RECOVERIES] and was left stopped for good
 * (phone session 2026-12-10: three `StuckPlayerException`s on one track, the
 * third left the player in STATE_IDLE with the queue untouched).
 *
 * Progress is measured on the track's own position, so a failure that repeats
 * at the same place — the case the budget is for — never refills it.
 */
internal class RecoveryBudget(private val progressRefillsMs: Long = PROGRESS_REFILLS_MS) {
    private val attempts = mutableMapOf<String, Int>()
    private val lastFailureMs = mutableMapOf<String, Long>()

    /**
     * Records a failure of [mediaId] at [positionMs] and returns which attempt
     * this is, counting from 1.
     */
    fun record(mediaId: String, positionMs: Long): Int {
        val previous = lastFailureMs.put(mediaId, positionMs)
        if (previous != null && positionMs - previous >= progressRefillsMs) attempts.remove(mediaId)
        val attempt = attempts.getOrDefault(mediaId, 0) + 1
        attempts[mediaId] = attempt
        return attempt
    }

    fun remove(mediaId: String) {
        attempts.remove(mediaId)
        lastFailureMs.remove(mediaId)
    }

    fun clear() {
        attempts.clear()
        lastFailureMs.clear()
    }

    companion object {
        /** Playing this far past the previous failure counts as having recovered. */
        const val PROGRESS_REFILLS_MS = 15_000L
    }
}
