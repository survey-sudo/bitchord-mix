package com.music.bitchord.playback.djmix

import androidx.annotation.MainThread

/**
 * The track the player screen has composed. The engine names B at the takeover, but the screen hears
 * of it through the media session a little later (about 0.2 s on a phone).
 */
@MainThread
internal object ShownTrack {
    var mediaId: String? = null
        private set
    var sinceMs = 0L
        private set

    fun report(id: String?, nowMs: Long) {
        if (id == mediaId) return
        mediaId = id
        sinceMs = nowMs
    }
}

/**
 * Holds a landed cover dissolve on B until the screen has changed to B. The player's cover, backdrop
 * and Canvas all drop the pair when the dissolve completes and then draw the screen's own track, so
 * completing while that is still A flashes A's cover between B and B.
 */
internal class MixLanding(private val outId: String, private val inId: String, private val startedMs: Long) {
    enum class Step { HOLD, COMPLETE, CANCEL }

    private var named = false

    /** [playingId] is the player's current item, [shownId] the screen's since [shownSinceMs]. */
    fun next(playingId: String?, shownId: String?, shownSinceMs: Long, nowMs: Long): Step {
        // The dissolve can land a poll before the player names B, so A counts as "back" only after B.
        if (playingId == inId) named = true
        return when {
            named && playingId == outId && outId != inId -> Step.CANCEL
            nowMs - startedMs >= TIMEOUT_MS -> Step.COMPLETE
            // A detached or stale composition cannot acknowledge the new player item.
            // A skip straight through B to C is valid once the screen also names C.
            playingId != null && playingId != outId && shownId == playingId &&
                nowMs - shownSinceMs >= SETTLE_MS -> Step.COMPLETE
            else -> Step.HOLD
        }
    }

    private companion object {
        /** A few frames, so the backdrop and Canvas have seen the new track too. */
        const val SETTLE_MS = 100L
        /** No player screen is composing, or it never took B: do not hold the pair for ever. */
        const val TIMEOUT_MS = 1_500L
    }
}
