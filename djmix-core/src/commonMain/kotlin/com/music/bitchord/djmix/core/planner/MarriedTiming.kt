package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.SharedTempoGlide
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToLong

/**
 * A married blend in time: B plays under A for [teaseBars], lands on a phrase of its own, and A carries under it for
 * [carryBars]. Both songs change speed together in one straight line over exactly those bars: A starts at its own
 * speed and B ends at its own, so with 8+8 they meet halfway at the landing. B starts with A (no solo lead).
 */
internal class MarriedTiming private constructor(
    val ratio: Double, val teaseBars: Int, val carryBars: Int, val clock: BlendTempoClock, outBarSec: Double, outBpm: Double,
) {
    private val strikeSec = clock.mixTimeAtAdvance(DeckTarget.OUT, teaseBars * outBarSec)
    val strikeMs = if (carryBars == 0) kotlin.math.ceil(strikeSec * 1000 - 1e-7).toLong() else (strikeSec * 1000).roundToLong()
    val releaseMs = kotlin.math.ceil(clock.releaseSeconds * 1000 - 1e-7).toLong()
    /** Source time each deck covers from the start to the landing, and to the end of the blend. */
    val outLeadMs = (clock.advance(DeckTarget.OUT, strikeSec) * 1000).roundToLong()
    val outSpanMs = (clock.advance(DeckTarget.OUT, clock.releaseSeconds) * 1000).roundToLong()
    val inLeadMs = (clock.advance(DeckTarget.IN, strikeSec) * 1000).roundToLong()
    val inSpanMs = (clock.advance(DeckTarget.IN, clock.releaseSeconds) * 1000).roundToLong()
    /** The bar the ear counts through the blend. */
    val barMs = releaseMs / (teaseBars + carryBars)
    val glide = SharedTempoGlide(outBpm * (1 + ratio) / 2, ratio, 1 / ratio, 0.0, 0.0)

    enum class Tier { TIGHT, STANDARD, WIDE }

    companion object {
        const val TIGHT_GAP = .08
        const val STANDARD_GAP = .16
        private val EIGHT_EIGHT = 8 to 8
        private val EIGHT_FOUR = 8 to 4
        private val FOUR_FOUR = 4 to 4

        /** Folded log tempo gap between the songs, or null beyond what one straight line can bridge. */
        fun gap(outBpm: Double, inBpm: Double): Double? =
            TempoBridgePlanner.longSweepRatio(outBpm, inBpm)?.let { abs(ln(it)) }

        fun tier(gap: Double) = when {
            gap <= TIGHT_GAP -> Tier.TIGHT
            gap <= STANDARD_GAP -> Tier.STANDARD
            else -> Tier.WIDE
        }

        /** Longest first. The wider the gap, the more bars it needs to change speed gently. */
        fun lengths(gap: Double): List<Pair<Int, Int>> = when (tier(gap)) {
            Tier.TIGHT -> listOf(EIGHT_EIGHT, EIGHT_FOUR, FOUR_FOUR)
            Tier.STANDARD -> listOf(EIGHT_EIGHT, EIGHT_FOUR)
            Tier.WIDE -> listOf(EIGHT_EIGHT)
        }

        /** Null when the tempos are too far apart for [teaseBars] + [carryBars] to bridge. */
        fun of(outBpm: Double, inBpm: Double, teaseBars: Int, carryBars: Int, thinTease: Boolean = false): MarriedTiming? {
            val ratio = TempoBridgePlanner.longSweepRatio(outBpm, inBpm) ?: return null
            val drop = teaseBars == 8 && carryBars == 0 && abs(ln(ratio)) <= TIGHT_GAP
            if (!drop && !(thinTease && teaseBars == 4 && carryBars == 4) &&
                (teaseBars to carryBars) !in lengths(abs(ln(ratio)))) return null
            val bar = 240.0 / outBpm
            // Straight-line speed change: A covers all its bars at the mean of both speeds. Under about .5% apart the
            // line is nearly flat and the clock stays valid as it is.
            val settled = (teaseBars + carryBars) * bar / ((1 + ratio) / 2)
            return BlendTempoClock.create(0.0, settled, ratio, 1 / ratio)?.copy(linear = true)
                ?.let { MarriedTiming(ratio, teaseBars, carryBars, it, bar, outBpm) }
        }

        /**
         * Hook-and-drop timing with a muffled pre-roll: B enters [prerollBars] before A's loop
         * repeats start, then the loop rides [loopBars] to B's drop. The mix clock spans both
         * phases (strike at loopBars+prerollBars), so leads/spans count the pre-roll; the loop
         * start inside the overlap is stamped separately by the planner. Tight gaps only, like
         * every other zero-carry drop.
         */
        fun hookPreroll(outBpm: Double, inBpm: Double, loopBars: Int, prerollBars: Int): MarriedTiming? {
            val ratio = TempoBridgePlanner.longSweepRatio(outBpm, inBpm) ?: return null
            if (abs(ln(ratio)) > TIGHT_GAP) return null
            val totalBars = loopBars + prerollBars
            val bar = 240.0 / outBpm
            val settled = totalBars * bar / ((1 + ratio) / 2)
            return BlendTempoClock.create(0.0, settled, ratio, 1 / ratio)?.copy(linear = true)
                ?.let { MarriedTiming(ratio, totalBars, 0, it, bar, outBpm) }
        }

        /**
         * Riser-chop repeat lengths in beats for a build of [totalBeats]: whole bars through
         * the first half, half bars to three quarters, single beats to seven eighths, then
         * half beats, always leaving the final beat open (no repeat scheduled into it). At
         * 32 beats: 4x4 + 4x2 + 4x1 + 6x0.5, repeats covering 31 beats. Every repeat restarts
         * at the loop attack, so the loop audibly speeds up with the incoming build.
         */
        fun riserChopLensBeats(totalBeats: Int): List<Double> {
            if (totalBeats < 8) return emptyList()
            val out = ArrayList<Double>()
            var elapsed = 0.0
            while (elapsed < totalBeats - 1.0) {
                val len = when {
                    elapsed < totalBeats * .5 -> 4.0
                    elapsed < totalBeats * .75 -> 2.0
                    elapsed < totalBeats * .875 -> 1.0
                    else -> .5
                }
                val capped = minOf(len, totalBeats - 1.0 - elapsed)
                if (capped <= 0.0) break
                out += capped
                elapsed += capped
            }
            return out
        }
    }
}
