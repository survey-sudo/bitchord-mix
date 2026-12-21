package com.music.bitchord.playback.engine

/**
 * One atomic reading of the audio presentation clock: the device playback head and the deck
 * frames it maps to, taken in a single writer pass together with the wall-clock instant that
 * pass read the head ([EngineOutput] account()). [incomingFrames] is -1 when no next deck is
 * sounding.
 */
internal data class AudioPresentation(
    val headFrames: Long,
    val sourceFrames: Long,
    val incomingFrames: Long,
    val wallNanos: Long,
)

/**
 * The shown-position clock controllers extrapolate from.
 *
 * Media3 publishes `(position, eventTimeMs)` pairs: the position is whatever the player's
 * supplier returns when the session builds state, the timestamp is the session's own
 * `SystemClock.elapsedRealtime()` at that same build. A controller then runs the position
 * forward at the shown speed until the next publish. For the pair to be honest, the position
 * must describe the audio instant the timestamp describes — so the supplier extrapolates the
 * writer's last [AudioPresentation] forward to the build instant (nominal 48 frames/ms; the
 * writer republishes every audio block, so the extrapolation span, and with it any DAC-rate
 * error, stays at block scale) instead of returning the writer's older raw frames beside a
 * newer timestamp.
 *
 * Between publishes the controller free-runs on wall clock while the DAC runs on its own
 * rate (a few hundred ppm apart), so steady playback re-publishes whenever the extrapolated
 * controller position and the actual shown position drift apart by more than
 * [REFRESH_DRIFT_MS]: the error a reader can ever see stays inside that bound plus the
 * sub-ms build skew, however long the track plays.
 */
internal object ShownPositionClock {

    /** Frames per wall-clock millisecond at the fixed 48 kHz engine rate. */
    const val FRAMES_PER_MS = 48L

    /** Drift between the controller's extrapolation and the actual shown position that forces a re-publish. */
    const val REFRESH_DRIFT_MS = 10L

    /**
     * [snapshot] advanced to [nowNanos] at the nominal rate. Not advanced while paused or
     * when the clock has not moved: a paused writer stops publishing and the position must
     * stand still with it.
     */
    fun extrapolate(snapshot: AudioPresentation, nowNanos: Long, playing: Boolean): AudioPresentation {
        if (!playing) return snapshot
        val elapsedNs = nowNanos - snapshot.wallNanos
        if (elapsedNs <= 0L) return snapshot
        val deltaFrames = elapsedNs * FRAMES_PER_MS / 1_000_000L
        if (deltaFrames == 0L) return snapshot
        return snapshot.copy(
            headFrames = snapshot.headFrames + deltaFrames,
            sourceFrames = snapshot.sourceFrames + deltaFrames,
            incomingFrames = if (snapshot.incomingFrames >= 0L) snapshot.incomingFrames + deltaFrames else snapshot.incomingFrames,
        )
    }

    /** Where a controller that last saw ([publishedMs] at [publishedWallMs]) extrapolates to at [nowWallMs]. */
    fun extrapolatedMs(publishedMs: Long, publishedWallMs: Long, nowWallMs: Long, speed: Float): Long {
        val elapsedMs = (nowWallMs - publishedWallMs).coerceAtLeast(0L)
        return publishedMs + (elapsedMs * speed).toLong()
    }

    /** Whether the controller's extrapolation of the last publish has drifted from [actualMs] past the bound. */
    fun needsRefresh(
        actualMs: Long,
        publishedMs: Long,
        publishedWallMs: Long,
        nowWallMs: Long,
        speed: Float,
        boundMs: Long = REFRESH_DRIFT_MS,
    ): Boolean {
        val extrapolated = extrapolatedMs(publishedMs, publishedWallMs, nowWallMs, speed)
        return kotlin.math.abs(actualMs - extrapolated) > boundMs
    }
}
