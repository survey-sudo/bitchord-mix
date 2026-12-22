package com.music.bitchord.djmix.core.learning

/**
 * Rapid-browsing burst filter (§4.2): `≥ [SKIP_COUNT]` skips inside a sliding
 * [WINDOW_MS] window are browsing, not transition rejection, so their negative
 * taste reward is discounted to `0.0` (callers suppress the update entirely).
 *
 * Deterministic and clock-free: callers pass monotonic timestamps. A suppressed
 * skip is still recorded, exactly as the original inline guard behaved, so a
 * burst keeps suppressing until the whole window slides past. Backward seeks
 * are discounted by the same rule via [isSuppressed] without counting as skips.
 * Explicit remix rejections never pass through this filter.
 */
class RapidBrowseFilter {

    private val skipTimesMs = ArrayDeque<Long>()

    /** Records one skip at [atMs]; returns true when it must be suppressed (burst). */
    fun recordSkip(atMs: Long): Boolean {
        prune(atMs)
        skipTimesMs.addLast(atMs)
        return skipTimesMs.size >= SKIP_COUNT
    }

    /** True when [atMs] falls inside a burst; never records. */
    fun isSuppressed(atMs: Long): Boolean {
        prune(atMs)
        return skipTimesMs.size >= SKIP_COUNT
    }

    fun reset() {
        skipTimesMs.clear()
    }

    private fun prune(atMs: Long) {
        while (skipTimesMs.firstOrNull()?.let { atMs - it > WINDOW_MS } == true) {
            skipTimesMs.removeFirst()
        }
    }

    companion object {
        const val WINDOW_MS = 10_000L
        const val SKIP_COUNT = 3

        /** Pure burst check over remembered skip times, with no recording. */
        fun isBurstAt(timesMs: List<Long>, atMs: Long): Boolean =
            timesMs.count { it <= atMs && atMs - it <= WINDOW_MS } >= SKIP_COUNT
    }
}
