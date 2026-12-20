package com.music.bitchord.djmix.core.contracts

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.ceil

/** Frozen shared tempo, in seconds. A starts native; B reaches native at dry release. */
@Serializable
data class BlendTempoClock(
    val holdSeconds: Double,
    val releaseSeconds: Double,
    val outgoingEndRate: Double,
    val incomingStartRate: Double,
    /**
     * When B's deck starts, if that is after the shared tempo has begun to move: A changes speed alone first.
     * Null starts B with the glide, at [holdSeconds].
     */
    val incomingEntrySeconds: Double? = null,
    /** A straight-line speed change, for long blends where an S-curve would crowd it into the overlap. */
    val linear: Boolean = false,
) {
    init {
        require(valid(holdSeconds, releaseSeconds, outgoingEndRate, incomingStartRate))
        require(incomingEntrySeconds == null || incomingEntrySeconds >= holdSeconds && incomingEntrySeconds < releaseSeconds)
    }

    private val incomingEntry: Double get() = incomingEntrySeconds ?: holdSeconds

    fun rate(deck: DeckTarget, mixSeconds: Double): Double {
        val start = if (deck == DeckTarget.OUT) 1.0 else incomingStartRate
        val end = if (deck == DeckTarget.OUT) outgoingEndRate else 1.0
        val progress = (mixSeconds - holdSeconds) / (releaseSeconds - holdSeconds)
        return if (linear) start + (end - start) * progress.coerceIn(0.0, 1.0)
            else TempoGlideCurve.rate(start, end, progress)
    }

    private fun glideAdvance(start: Double, end: Double, elapsed: Double): Double {
        val duration = releaseSeconds - holdSeconds
        if (!linear) return TempoGlideCurve.advance(start, end, duration, elapsed)
        val u = (elapsed / duration).coerceIn(0.0, 1.0)
        return duration * (start * u + (end - start) * u * u / 2.0)
    }

    /** Source seconds since the frozen cue; B is held until its audible entry. */
    fun advance(deck: DeckTarget, mixSeconds: Double): Double {
        val outgoing = deck == DeckTarget.OUT
        val start = if (outgoing) 1.0 else incomingStartRate
        val end = if (outgoing) outgoingEndRate else 1.0
        if (!outgoing && mixSeconds <= incomingEntry) return 0.0
        return (if (outgoing) minOf(mixSeconds, holdSeconds) else -glideAdvance(start, end, incomingEntry - holdSeconds)) +
            glideAdvance(start, end, mixSeconds - holdSeconds) +
            (mixSeconds - releaseSeconds).coerceAtLeast(0.0) * end
    }

    /** Monotone inverse for projecting analyzed source beats onto the shared clock. */
    fun mixTimeAtAdvance(deck: DeckTarget, sourceSeconds: Double): Double {
        val initial = if (deck == DeckTarget.OUT) holdSeconds else 0.0
        if (sourceSeconds <= initial) return if (deck == DeckTarget.OUT) sourceSeconds else incomingEntry
        val released = advance(deck, releaseSeconds)
        if (sourceSeconds >= released) return releaseSeconds + (sourceSeconds - released) /
            (if (deck == DeckTarget.OUT) outgoingEndRate else 1.0)
        var lo = if (deck == DeckTarget.OUT) holdSeconds else incomingEntry
        var hi = releaseSeconds
        repeat(48) {
            val mid = (lo + hi) / 2.0
            if (advance(deck, mid) < sourceSeconds) lo = mid else hi = mid
        }
        return (lo + hi) / 2.0
    }

    /** Sample the slower shared pulse, including half/double-time subdivisions. */
    fun coincidenceTimes(outgoingBeatSeconds: Double, incomingBeatSeconds: Double, fromSeconds: Double): Sequence<Double> {
        val sourceStep = maxOf(outgoingBeatSeconds, incomingBeatSeconds * outgoingEndRate)
        if (!sourceStep.isFinite() || sourceStep <= 0.0 || !fromSeconds.isFinite()) return emptySequence()
        return generateSequence(advance(DeckTarget.OUT, fromSeconds)) { it + sourceStep }
            .map { mixTimeAtAdvance(DeckTarget.OUT, it) }
    }

    /** Dense integral anchors also keep native knot interpolation below one source sample. */
    fun knotTimes(endSeconds: Double): List<Double> {
        val duration = releaseSeconds - holdSeconds
        val count = maxOf(256, ceil(duration / .020).toInt())
        return (listOfNotNull(0.0, endSeconds, incomingEntrySeconds) + (0..count).map { holdSeconds + duration * it / count })
            .filter { it in 0.0..endSeconds }.distinct().sorted()
    }

    companion object {
        private fun valid(hold: Double, release: Double, outRate: Double, inRate: Double): Boolean =
            hold.isFinite() && hold >= 0.0 && release.isFinite() && release > hold &&
                outRate in .75..1.35 && inRate in .75..1.35 && abs(outRate * inRate - 1.0) <= 1e-9

        /** Unsupported endpoints retain the candidate's legacy placement. */
        fun create(holdSeconds: Double, releaseSeconds: Double, outgoingEndRate: Double, incomingStartRate: Double): BlendTempoClock? =
            if (valid(holdSeconds, releaseSeconds, outgoingEndRate, incomingStartRate))
                BlendTempoClock(holdSeconds, releaseSeconds, outgoingEndRate, incomingStartRate) else null

        /** Loops and intentional ratio clocks retain their established source mapping. */
        fun from(plan: TransitionPlanV1): BlendTempoClock? {
            val move = plan.choreography ?: return null
            return move.blendTempoClock?.takeIf {
                move.beatMatched && move.tempoGlide != null && move.family != DjArchetypeFamily.TEMPO_BRIDGE &&
                    (move.outgoingLoopStartSec == null || move.craft?.move == CraftMove.PHRASE_LOOP_CARRY ||
                        move.craft?.move == CraftMove.HOOK_BUILD_DROP) && move.incomingLoopStartSec == null &&
                    move.bedCarry == null && !move.splitTimelineLoopCarry &&
                    move.technique != DjTechnique.LOOP_ROLL_DROP_SLAM &&
                    !(move.technique == DjTechnique.HARMONIC_RISER && plan.recipeParams["beatRollSafe"] == 1.0)
            }
        }
    }
}
