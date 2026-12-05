package com.music.bitchord.playback.maestro

/**
 * Single render-thread writer. Extends the unsigned AudioTrack head without a wall clock or
 * producer ticks. The track is never stopped or flushed in this clock's lifetime; a replacement
 * track gets a new clock. A stale or implausibly far-ahead reading cannot advance it.
 */
internal class MaestroOutputClock {
    private var lastRawHead = 0L

    @Volatile
    var submittedFrames = 0L
        private set

    @Volatile
    var heardFrames = 0L
        private set

    fun recordWrite(frames: Int) {
        submittedFrames += frames
    }

    fun updatePlaybackHead(rawHead: Int) {
        val raw = rawHead.toLong() and UINT_MASK
        val delta = (raw - lastRawHead) and UINT_MASK
        if (delta <= submittedFrames - heardFrames) {
            lastRawHead = raw
            heardFrames += delta
        }
    }

    private companion object {
        const val UINT_MASK = 0xffff_ffffL
    }
}
