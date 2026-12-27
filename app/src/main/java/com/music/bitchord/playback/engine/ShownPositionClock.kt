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
    val queuedFrames: Long,
    /**
     * The head frame that left the speaker at [heardAtNanos] ([System.nanoTime]). Smooth where the head moves in
     * device steps, so it may pass [headFrames]. Below the output's start frame until the audio after a flush sounds.
     */
    val heardFrames: Long = headFrames,
    val heardAtNanos: Long = 0L,
    /** False when no timestamp was available and [heardFrames] is the stepped head minus the reported latency. */
    val heardFromTimestamp: Boolean = false,
)

/**
 * The shown-position clock, read through a separate pull channel.
 *
 * Media3 publishes `(position, eventTimeMs)` pairs: the position is whatever the player's
 * supplier returns when the session builds state, the timestamp is the session's own
 * `SystemClock.elapsedRealtime()` at that same build. For the pair to be honest, the position
 * must describe the audio instant the timestamp describes — so the supplier extrapolates the
 * writer's last [AudioPresentation] forward to the read instant (nominal 48 frames/ms; the
 * writer republishes every audio block, so the extrapolation span, and with it any DAC-rate
 * error, stays at block scale) instead of returning the writer's older raw frames beside a
 * newer timestamp.
 *
 * Readers pull this pair on demand: the UI poll reads `currentPosition` live, and the session
 * reads it at its own publish instants. Position freshness never drives a transport-state
 * emission — no poll invalidates state for drift, and building state never evaluates the
 * supplier eagerly. Transport-state publishes, ordering and dedup stay exactly the
 * event-driven behaviour the playback invariants describe; the screen stays honest because
 * every pull extrapolates the one atomic audio-clock reading to the pull instant.
 */
internal object ShownPositionClock {

    /** Frames per wall-clock millisecond at the fixed 48 kHz engine rate. */
    const val FRAMES_PER_MS = 48L

    /**
     * [snapshot] advanced to [nowNanos] at the nominal rate. Not advanced while paused or
     * when the clock has not moved: a paused writer stops publishing and the position must
     * stand still with it.
     */
    fun extrapolate(snapshot: AudioPresentation, nowNanos: Long, playing: Boolean): AudioPresentation {
        if (!playing) return snapshot
        val elapsedNs = nowNanos - snapshot.wallNanos
        if (elapsedNs <= 0L) return snapshot
        // The writer normally samples at least once per block. A stall, a paused
        // device or an empty queue gives no evidence of continued playback.
        val horizon = minOf(snapshot.queuedFrames, OutputBuffering.BLOCK_FRAMES.toLong())
        val maxNs = horizon * 1_000_000L / FRAMES_PER_MS
        val deltaFrames = if (elapsedNs >= maxNs) horizon else elapsedNs * FRAMES_PER_MS / 1_000_000L
        if (deltaFrames == 0L) return snapshot
        return snapshot.copy(
            queuedFrames = snapshot.queuedFrames - deltaFrames,
            wallNanos = nowNanos,
            headFrames = snapshot.headFrames + deltaFrames,
            sourceFrames = snapshot.sourceFrames + deltaFrames,
            incomingFrames = if (snapshot.incomingFrames >= 0L) snapshot.incomingFrames + deltaFrames else snapshot.incomingFrames,
        )
    }
}
