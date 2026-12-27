package com.music.bitchord.playback.engine

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * AutoMix off in the middle of a song: ExoPlayer starts silently under the playing engine, is brought to the
 * position the listener hears, and only then takes the sound over in one short fade. The mirror image of
 * [EngineMidSongSwitch]. Without it ExoPlayer starts only after the engine stopped, which the M6 showed as
 * 360 to 450 ms of missing song.
 *
 * Holds no player and no clock of its own, so its timing can be tested to the sample. [run] returns null once
 * ExoPlayer is the one sounding; the caller must then make it the owner in the same main-thread turn. Any other
 * result is a reason: the engine is at full gain again, ExoPlayer is silent, and nothing was handed over.
 */
internal class AlignedHandBack(
    /** What the listener hears from the engine now, in ms of the song; null when there is no fresh reading. */
    private val engineHeardMs: () -> Double?,
    /** What ExoPlayer sounds now, in ms of the song; null while it is not playing. */
    private val exoHeardMs: () -> Double?,
    /** Moves ExoPlayer there and lets it run, still silent. */
    private val startExoAt: (Long) -> Unit,
    /** Gains of the engine and ExoPlayer, 0 to 1. */
    private val gains: (engine: Float, exo: Float) -> Unit,
    /** Null while the hand-back is still wanted and possible, else why not. */
    private val stopReason: () -> String?,
    private val nowMs: () -> Long,
    private val sleep: suspend (Long) -> Unit,
) {
    /** ExoPlayer minus engine in ms, one per attempt. For telemetry. */
    val offsets = ArrayList<Long>()

    /** The same difference every 100 ms, with -9999 where an attempt starts: how a phone's clocks really behave. */
    val trace = ArrayList<Long>()

    suspend fun run(): String? {
        val deadline = nowMs() + BUDGET_MS
        // ExoPlayer needs time to sound after a seek. The first aim is a guess. A landing falls on a codec frame,
        // so one alone is off by chance: aim for the average of what they all asked for, not for the last one.
        var aheadMs = FIRST_AHEAD_MS
        var asked = 0.0
        for (attempt in 0 until ATTEMPTS) {
            stopReason()?.let { return it }
            val heard = engineHeardMs() ?: return "engine_position_unknown"
            val target = (heard + aheadMs).roundToLong().coerceAtLeast(0L)
            startExoAt(target)
            val offset = settledOffsetMs(target, deadline) ?: return stopReason() ?: "exo_not_steady"
            offsets += offset.roundToLong()
            if (abs(offset) <= (if (attempt < TIGHT_ATTEMPTS) TIGHT_MS else LOOSE_MS)) return fade()
            asked += aheadMs - offset
            aheadMs = (asked / (attempt + 1)).coerceIn(0.0, MAX_AHEAD_MS)
        }
        return "position_not_aligned"
    }

    /**
     * ExoPlayer minus engine once ExoPlayer's clock can be trusted. After a seek it first counts written frames,
     * then moves to the device's timestamps and spreads the correction over about a second, so an early reading can
     * be tens of ms wrong while looking calm. On the M6 it also wanders by 10 to 20 ms for seconds. So: wait, take
     * long windows, and believe two neighbours that agree. The listener hears the engine all along.
     */
    private suspend fun settledOffsetMs(target: Long, deadline: Long): Double? {
        var previous: Double? = null
        val window = ArrayList<Double>(WINDOW)
        var samples = 0
        trace += -9_999L
        while (nowMs() < deadline) {
            if (stopReason() != null) return null
            val exo = exoHeardMs()
            val engine = engineHeardMs()
            if (exo != null && engine != null && samples++ % TRACE_EVERY == 0) trace += (exo - engine).roundToLong()
            if (exo != null && engine != null && exo - target >= SETTLE_MS) {
                window += exo - engine
                if (window.size == WINDOW) {
                    window.sort()
                    val median = window[WINDOW / 2]
                    if (previous != null && abs(median - previous) <= STEADY_MS) return median
                    previous = median
                    window.clear()
                }
            }
            sleep(SAMPLE_MS)
        }
        return null
    }

    /** Linear on both sides: it is the same song on both players, so the gains must add up to one. */
    private suspend fun fade(): String? {
        for (step in 1..FADE_STEPS) {
            stopReason()?.let { gains(1f, 0f); return it }
            val exo = step.toFloat() / FADE_STEPS
            gains(1f - exo, exo)
            sleep(FADE_STEP_MS)
        }
        stopReason()?.let { gains(1f, 0f); return it }
        return null
    }

    companion object {
        /** Longest the listener waits for the change. The song goes on untouched meanwhile. */
        const val BUDGET_MS = 25_000L
        const val ATTEMPTS = 5
        const val TIGHT_ATTEMPTS = 3
        const val TIGHT_MS = 8.0
        const val LOOSE_MS = 20.0
        const val FIRST_AHEAD_MS = 120.0
        const val MAX_AHEAD_MS = 1_500.0
        const val SETTLE_MS = 1_500.0
        const val WINDOW = 81
        const val SAMPLE_MS = 10L
        const val STEADY_MS = 4.0
        const val TRACE_EVERY = 10
        const val FADE_STEPS = 5
        const val FADE_STEP_MS = 5L
    }
}
