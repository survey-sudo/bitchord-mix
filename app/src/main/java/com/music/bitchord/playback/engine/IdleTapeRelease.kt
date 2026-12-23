package com.music.bitchord.playback.engine

/** When a paused engine's tape pages are released: one pass per pause, or per seek or skip made while paused. */
internal class IdleTapeRelease(private val delayMs: Long = 30_000L) {
    private var pausedSinceMs = -1L
    private var started = false
    private var done = false
    private var released = 0L

    fun reset() {
        pausedSinceMs = -1L
        started = false
        done = false
        released = 0L
    }

    /** Runs at most one [step] (its argument: begin a new pass). Returns the bytes released when the pass completes. */
    fun poll(paused: Boolean, nowMs: Long, step: (Boolean) -> Long): Long? {
        if (!paused) { reset(); return null }
        if (pausedSinceMs < 0) pausedSinceMs = nowMs
        if (done || nowMs - pausedSinceMs < delayMs) return null
        val bytes = step(!started)
        started = true
        if (bytes >= 0) { released += bytes; return null }
        done = true
        return released
    }
}
