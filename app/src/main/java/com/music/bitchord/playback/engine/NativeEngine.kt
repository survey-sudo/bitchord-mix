package com.music.bitchord.playback.engine

internal object NativeEngine {
    init { System.loadLibrary("bitchord_loopmix") }
    /** Frames the renderer may run ahead of the playhead (the native ring depth, 48 kHz). */
    external fun ringFrames(): Int
    external fun create(): Long
    external fun destroy(handle: Long)
    /** Sets the persistent bus limiter ceiling in dBTP; -1.0 is the default. */
    external fun setLimiterCeiling(handle: Long, ceilingDbtp: Float)
    /** Sets the protective output-bus high-pass in Hz (phone speaker); <= 0 disables (bit-exact bypass). */
    external fun setTransducerHighPassHz(handle: Long, hz: Float)
    /** Batch 10C bus trims: mono-bass <300 Hz, presence/mid-dip/high-shelf dB (0 = bypass). */
    external fun setTransducerBusTrim(handle: Long, monoBass: Boolean, presenceDb: Float, midDipDb: Float, highShelfDb: Float)
    external fun evict(path: String): Boolean
    /** Progressive tape writer: only the decode thread that created a handle may use it. */
    external fun tapeCreate(path: String, capacityFrames: Long, key: ByteArray): Long
    external fun tapeAppend(handle: Long, interleaved: FloatArray, frames: Int): Boolean
    external fun tapeFinish(handle: Long, actualFrames: Long): Boolean
    external fun tapeClose(handle: Long, keep: Boolean)
    /** Frames of a complete tape at [path]; 0 when missing, still being written or not a tape. */
    external fun tapeComplete(path: String): Long
    /** Deletes a tape whose writer died; true when it was one. */
    external fun tapeReap(path: String): Boolean
    /**
     * Every deck load carries a [token]: the player's monotonic id of that load. A seek or a script only
     * takes the deck it was made for, so one song queued twice in a row ([A, A], one path) is two decks.
     */
    external fun move(handle: Long, path: String, source: Long, skip: Boolean, gain: Float, token: Long): Long
    external fun seekActive(handle: Long, expectedPath: String, source: Long, gain: Float, keptArmed: BooleanArray, token: Long): Long
    external fun next(handle: Long, path: String, source: Long, gain: Float, token: Long): Boolean
    external fun withdraw(handle: Long, generation: Long, clearNext: Boolean): Boolean
    external fun arm(handle: Long, renderer: Long, id: String, generation: Long, base: Long,
                     handover: Double, incoming: Double, a: String, b: String, outGain: Float, inGain: Float,
                     outToken: Long, inToken: Long): Boolean
    /** Safety-net fade from A's [start] over [length] frames into the standby deck; a planned mix always wins. */
    external fun fallbackFade(handle: Long, generation: Long, start: Long, length: Long): Boolean
    external fun stop(handle: Long)
    external fun run(handle: Long)
    external fun incoming(handle: Long): Long
    external fun advance(handle: Long, head: Long): Long
    external fun read(handle: Long, cursor: Long, dest: FloatArray): Int
    external fun collect(handle: Long): Int
    /**
     * Control worker only: one bounded step (up to 2 MiB) of giving back the tape pages a paused engine will
     * not read soon. [restart] begins a new pass. Returns the bytes released, 0 when the pass goes on
     * without having released anything, -1 when it is complete.
     */
    external fun releaseIdleTapes(handle: Long, restart: Boolean): Long
    /** Evicts a tape file from the page cache unless an engine in this process maps it. False when it does. */
    external fun tapeEvictUnmapped(path: String): Boolean
    /** Tightest render-ahead in ms since the last call (-1 if none); resets on read. */
    external fun lead(handle: Long): Int
    /**
     * QA/G4 diagnostics on the control/QA thread. [out] length 10 preserves the legacy histogram,
     * lostEvents and ERB view; length >= 14 appends soloRingHits, soloDirectFallbacks,
     * preRenderFallbackBlocks and preRenderWaitEvents. No callback histogram is reset.
     */
    external fun callbackStats(handle: Long, out: LongArray)
    /** QA flavor only: slow render block evidence, layout in render_probe.h. 0 when compiled out (prod). */
    external fun renderProbe(handle: Long, out: LongArray): Int
    /** QA flavor only: produce() entry-gap vs execution-duration maximums (5 values in render_probe.h). */
    external fun callbackGapProbe(handle: Long, out: LongArray): Int
    /**
     * QA flavor only: the AudioTrack writer notes frames still in flight (frames written to the track
     * minus its playback head) for the render probe's window minimum and slowest-block values.
     * No-op in prod builds, where the probe side is compiled out.
     */
    external fun noteAudioTrackInflight(handle: Long, frames: Long)
    external fun poll(handle: Long, data: LongArray): String?
    /**
     * The mix the native engine holds right now, into [data] (9 values): state (0 none, 1 armed,
     * 2 committed, 3 running, 4 safety-net armed, 5 safety-net running), generation, FNV-1a 64 of the
     * script id, then origin, end, B first heard, takeover, A gone (engine frames) and B's own frame at
     * the takeover. State, not an event: a seek or re-plan moves it in place.
     */
    external fun live(handle: Long, data: LongArray)
}
