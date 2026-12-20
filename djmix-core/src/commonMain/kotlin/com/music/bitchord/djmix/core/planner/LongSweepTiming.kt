package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.SharedTempoGlide
import kotlin.math.roundToLong

/**
 * Sixteen bars in which both songs change speed together in a straight line: four with A alone, eight with both,
 * the landing on bar twelve, and four for B to ease to its own speed.
 */
internal class LongSweepTiming private constructor(val ratio: Double, glide: BlendTempoClock, outBarSec: Double) {
    /** A whole millisecond is a whole sample: B's deck may not start between two of them. */
    val entrySec = (glide.mixTimeAtAdvance(DeckTarget.OUT, LEAD_BARS * outBarSec) * 1000).roundToLong() / 1000.0
    val clock = glide.copy(incomingEntrySeconds = entrySec)
    private val strikeSec = glide.mixTimeAtAdvance(DeckTarget.OUT, LANDING_BARS * outBarSec)
    /** A's deck retires a bar after it falls silent; B keeps easing to its own speed on the same clock. */
    private val releaseSec = glide.mixTimeAtAdvance(DeckTarget.OUT, OUT_BARS * outBarSec)
    val strikeMs = (strikeSec * 1000).roundToLong()
    val releaseMs = (releaseSec * 1000).roundToLong()
    val outLeadMs = (clock.advance(DeckTarget.OUT, strikeSec) * 1000).roundToLong()
    val outSpanMs = (clock.advance(DeckTarget.OUT, releaseSec) * 1000).roundToLong()
    val inLeadMs = (clock.advance(DeckTarget.IN, strikeSec) * 1000).roundToLong()
    val inSpanMs = (clock.advance(DeckTarget.IN, glide.releaseSeconds) * 1000).roundToLong()
    /** The bar the ear counts through the overlap itself. */
    val overlapBarMs = ((strikeSec - entrySec) * 1000 / (LANDING_BARS - LEAD_BARS)).roundToLong()
    val glide = SharedTempoGlide(OUT_BARS * 240 / releaseSec, ratio, 1 / ratio, 0.0, glide.releaseSeconds - releaseSec)

    companion object {
        const val BARS = 16
        const val LEAD_BARS = 4
        const val LANDING_BARS = 12
        const val OUT_BARS = 13

        /** Null when the tempos are close enough for an ordinary blend, or too far apart even for this one. */
        fun of(outBpm: Double, inBpm: Double): LongSweepTiming? {
            val ratio = TempoBridgePlanner.longSweepRatio(outBpm, inBpm) ?: return null
            val bar = 240.0 / outBpm
            // Straight-line speed change: A covers its sixteen bars at the mean of both speeds.
            val settled = BARS * bar / ((1 + ratio) / 2)
            return BlendTempoClock.create(0.0, settled, ratio, 1 / ratio)?.copy(linear = true)?.let { LongSweepTiming(ratio, it, bar) }
        }
    }
}
