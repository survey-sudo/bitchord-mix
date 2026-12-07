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
) {
    init {
        require(holdSeconds.isFinite() && holdSeconds >= 0.0)
        require(releaseSeconds.isFinite() && releaseSeconds > holdSeconds)
        require(outgoingEndRate in .75..1.35 && incomingStartRate in .75..1.35)
        require(abs(outgoingEndRate * incomingStartRate - 1.0) <= 1e-9)
    }

    fun rate(deck: DeckTarget, mixSeconds: Double): Double = TempoGlideCurve.rate(
        if (deck == DeckTarget.OUT) 1.0 else incomingStartRate,
        if (deck == DeckTarget.OUT) outgoingEndRate else 1.0,
        (mixSeconds - holdSeconds) / (releaseSeconds - holdSeconds),
    )

    /** Source seconds since the frozen cue; B is held until its audible entry. */
    fun advance(deck: DeckTarget, mixSeconds: Double): Double {
        val outgoing = deck == DeckTarget.OUT
        val start = if (outgoing) 1.0 else incomingStartRate
        val end = if (outgoing) outgoingEndRate else 1.0
        val duration = releaseSeconds - holdSeconds
        return (if (outgoing) minOf(mixSeconds, holdSeconds) else 0.0) +
            TempoGlideCurve.advance(start, end, duration, mixSeconds - holdSeconds) +
            (mixSeconds - releaseSeconds).coerceAtLeast(0.0) * end
    }

    /** Monotone inverse for projecting analyzed source beats onto the shared clock. */
    fun mixTimeAtAdvance(deck: DeckTarget, sourceSeconds: Double): Double {
        val initial = if (deck == DeckTarget.OUT) holdSeconds else 0.0
        if (sourceSeconds <= initial) return if (deck == DeckTarget.OUT) sourceSeconds else holdSeconds
        val released = advance(deck, releaseSeconds)
        if (sourceSeconds >= released) return releaseSeconds + (sourceSeconds - released) /
            (if (deck == DeckTarget.OUT) outgoingEndRate else 1.0)
        var lo = holdSeconds
        var hi = releaseSeconds
        repeat(48) {
            val mid = (lo + hi) / 2.0
            if (advance(deck, mid) < sourceSeconds) lo = mid else hi = mid
        }
        return (lo + hi) / 2.0
    }

    /** Dense integral anchors also keep native knot interpolation below one source sample. */
    fun knotTimes(endSeconds: Double): List<Double> {
        val duration = releaseSeconds - holdSeconds
        val count = maxOf(256, ceil(duration / .020).toInt())
        return (listOf(0.0, endSeconds) + (0..count).map { holdSeconds + duration * it / count })
            .filter { it in 0.0..endSeconds }.distinct().sorted()
    }

    companion object {
        /** Loops and intentional ratio clocks retain their established source mapping. */
        fun from(plan: TransitionPlanV1): BlendTempoClock? {
            val move = plan.choreography ?: return null
            return move.blendTempoClock?.takeIf {
                move.beatMatched && move.tempoGlide != null && move.family != DjArchetypeFamily.TEMPO_BRIDGE &&
                    move.outgoingLoopStartSec == null && move.incomingLoopStartSec == null &&
                    move.bedCarry == null && !move.splitTimelineLoopCarry &&
                    move.technique != DjTechnique.LOOP_ROLL_DROP_SLAM &&
                    !(move.technique == DjTechnique.HARMONIC_RISER && plan.recipeParams["beatRollSafe"] == 1.0)
            }
        }
    }
}
