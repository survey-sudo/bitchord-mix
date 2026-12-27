package com.music.bitchord.playback.engine

import android.media.AudioTrack
import com.music.bitchord.playback.AudioRouting

/**
 * Sizes for the AudioTrack the engine writes to. The device format is fixed: 48 kHz, stereo, float.
 *
 * The device buffer is the only thing that rides out a late writer thread, so request room for the whole native
 * render ring (see `OutputRing::kFrames`). A 100 ms buffer, the platform's minimum for the deep-buffer output, drained whenever the
 * writer or the audio server was held up for longer than that, and a screen-off phone does hold threads up.
 */
internal object OutputBuffering {
    private const val RATE = 48_000
    private const val FRAME_BYTES = 8
    const val BLOCK_FRAMES = 480 // OutputRing::kBlock

    /** AudioTrack.Builder only places a plain track on the deep-buffer output when asked for at least this much. */
    const val DEEP_BUFFER_MIN_FRAMES = RATE / 10

    /** The buffer to request: all of the render ring, never under the deep-buffer threshold or the platform minimum. */
    fun deviceBufferBytes(ringFrames: Int, platformMinBytes: Int): Int =
        maxOf(maxOf(ringFrames, DEEP_BUFFER_MIN_FRAMES) * FRAME_BYTES, platformMinBytes)

    /** The head can pause mid-block. The producer publishes only whole blocks and needs the head to move
     * before it can fill the last partial block of space. Never require that block to restart playback. */
    fun maxStartFrames(ringFrames: Int): Int = (ringFrames - BLOCK_FRAMES).coerceAtLeast(1)

    /**
     * Frames to queue in a fresh or rebuilt AudioTrack before calling play(): the start threshold, capped to
     * the track's actual buffer. The writer primes the stopped track up to this many frames itself rather than
     * relying on the platform's start-threshold handling, which is not applied when a flushed track restarts
     * from the paused state.
     */
    fun startThresholdFrames(ringFrames: Int, bufferFrames: Int): Int {
        if (bufferFrames <= 0) return 0
        if (bufferFrames <= BLOCK_FRAMES) return bufferFrames
        return maxStartFrames(minOf(ringFrames.coerceAtLeast(1), bufferFrames)).coerceIn(1, bufferFrames)
    }

    /** Upper bound on waiting for the renderer to fill [startThresholdFrames] before playing anyway, so a
     *  short tape or a stalled producer still starts instead of hanging. */
    const val PRIME_TIMEOUT_MS = 250L

    /** Real-time budget for priming a fresh or rebuilt track before starting playback with less than its threshold. */
    const val PRIME_FALLBACK_NS = PRIME_TIMEOUT_MS * 1_000_000L

    /** Post-DSP samples kept for a route rewrite: everything queued but not yet heard, which is at most one ring. */
    fun retainedFloats(ringFrames: Int): Int = ringFrames * 2

    /** Native render ring capacity (OutputRing::kFrames = 24,000 frames = 500 ms @ 48 kHz). */
    const val DEFAULT_RING_FRAMES = 24_000

    /** Bluetooth keeps the deep-buffer/power-saving path with enough room to ride out codec and scheduling jitter. */
    const val BLUETOOTH_TARGET_FRAMES = 3_840 // 80.0 ms @ 48 kHz

    /** Direct/wired/speaker/USB output floor before applying the render-ring floor. */
    const val DIRECT_TARGET_FRAMES = 2_048 // ~42.67 ms @ 48 kHz

    /** Typical HAL burst for 48 kHz stereo output; two bursts are 80 ms at 1_920 frames. */
    const val DEFAULT_HAL_FRAMES = 1_920 // 40.0 ms @ 48 kHz

    /** Continuous-play frames after a flush before head-minus-heard reads as the true output latency
     *  (500 ms of output: covers latencies up to the 400 ms aim cap, and Media3's timestamp patience). */
    const val LATENCY_STRETCH_FRAMES = 24_000L // 500 ms @ 48 kHz

    /** Stretch from which the head-minus-heard delta is sampled as the latency estimate (it then follows the delta up to convergence). */
    const val LATENCY_SAMPLE_FRAMES = 4_800L // 100 ms @ 48 kHz

    /** Some phones move the playback head 2,048 frames at a time; heard audio may be this far past a reading of it. */
    const val MAX_HEAD_STEP_FRAMES = 4_096L

    data class TrackProfile(val performanceMode: Int, val targetFrames: Int, val bufferBytes: Int)

    /**
     * Picks the AudioTrack performance mode and buffer sizing for the active route.
     *
     * Bluetooth uses [AudioTrack.PERFORMANCE_MODE_POWER_SAVING] and direct routes use
     * [AudioTrack.PERFORMANCE_MODE_NONE], while both request at least [ringFrames] (500 ms for the
     * 24,000-frame native render ring) so screen-off throttling, GC pauses, or analysis bursts never
     * drain an 85 ms mixer buffer into underruns.
     */
    fun trackProfileFor(
        routeKind: AudioRouting.Kind,
        platformMinBytes: Int,
        halFrames: Int = DEFAULT_HAL_FRAMES,
        ringFrames: Int = DEFAULT_RING_FRAMES,
    ): TrackProfile {
        val floor = platformMinBytes.coerceAtLeast(0)
        val ringFloor = ringFrames.coerceAtLeast(0)
        return if (routeKind == AudioRouting.Kind.BLUETOOTH) {
            val target = maxOf(ringFloor, BLUETOOTH_TARGET_FRAMES, 2 * halFrames.coerceAtLeast(BLOCK_FRAMES))
            TrackProfile(
                performanceMode = AudioTrack.PERFORMANCE_MODE_POWER_SAVING,
                targetFrames = target,
                bufferBytes = maxOf(target * FRAME_BYTES, floor),
            )
        } else {
            val target = maxOf(ringFloor, DIRECT_TARGET_FRAMES)
            TrackProfile(
                performanceMode = AudioTrack.PERFORMANCE_MODE_NONE,
                targetFrames = target,
                bufferBytes = maxOf(target * FRAME_BYTES, floor),
            )
        }
    }
}

/**
 * Underruns heard on the engine's AudioTrack. The track outlives its writer thread (a seek or skip starts a new
 * writer on the same track), and [android.media.AudioTrack.getUnderrunCount] counts since the track was created,
 * so the baseline belongs here and not to the writer loop: a restarted writer must not count the track's earlier
 * underruns again. A rebuilt track starts again from zero.
 */
internal class UnderrunLedger {
    @Volatile var total = 0
        private set
    private var seen = 0

    /** [deviceCount] is the track's cumulative count; returns how many underruns are new since the last call. */
    fun observe(deviceCount: Int): Int {
        val fresh = (deviceCount - seen).coerceAtLeast(0)
        seen = deviceCount
        total += fresh
        return fresh
    }

    /** A new AudioTrack replaced the old one; its count starts at zero. */
    fun newDevice() { seen = 0 }
}
