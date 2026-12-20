package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.MIX_MAX_PER_DECK_STRETCH
import com.music.bitchord.djmix.core.contracts.MIX_MAX_STRETCH
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.SharedTempoGlide
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToLong
import kotlin.math.sqrt

object TempoBridgePlanner {
    const val RATE_PER_BAR = .005
    internal const val MIN_BRIDGE_GRID_CONFIDENCE = .65f

    internal fun isWideGap(out: Double, incoming: Double): Boolean =
        out.isFinite() && incoming.isFinite() && minOf(out, incoming) > 1.0 &&
            abs(incoming * octaveFold(out, incoming) / out - 1) > .18

    internal fun octaveFold(out: Double, incoming: Double): Double =
        if (!out.isFinite() || !incoming.isFinite() || minOf(out, incoming) <= 1.0) 1.0
        else listOf(1.0, 2.0, .5).minBy { abs(out / (incoming * it) - 1) }

    /** Widest folded tempo gap the long sweep may bridge: about 33% faster or 25% slower, inside the deck's rate window. */
    const val LONG_SWEEP_MAX_GAP = .287

    /** B's half/normal/double-time tempo on A's scale over A's own, or null beyond [LONG_SWEEP_MAX_GAP]. */
    fun longSweepRatio(out: Double, incoming: Double): Double? {
        if (!out.isFinite() || !incoming.isFinite() || minOf(out, incoming) <= 1.0) return null
        return listOf(1.0, 2.0, .5).map { incoming * it / out }.minBy { abs(ln(it)) }
            .takeIf { abs(ln(it)) <= LONG_SWEEP_MAX_GAP }
    }

    @Suppress("UNUSED_PARAMETER")
    fun sharedGlide(out: Double, incoming: Double, level: DjLevel): SharedTempoGlide? = sharedGlide(out, incoming)

    fun sharedGlide(out: Double, incoming: Double, minGridConfidence: Float = 1f): SharedTempoGlide? {
        if (!out.isFinite() || !incoming.isFinite() || minOf(out, incoming) <= 1.0) return null
        val fold = octaveFold(out, incoming)
        val aligned = incoming * fold
        val gap = abs(aligned / out - 1)
        if (gap > MIX_MAX_STRETCH + 1e-9 && (!minGridConfidence.isFinite() || minGridConfidence < MIN_BRIDGE_GRID_CONFIDENCE)) {
            return null
        }
        val bpm = when {
            gap < .03 - 1e-9 -> out
            gap <= MIX_MAX_STRETCH + 1e-9 -> (out + aligned) / 2
            else -> sqrt(out * aligned)
        }
        val outRate = bpm / out
        val inRate = bpm / aligned
        if (maxOf(abs(outRate - 1), abs(inRate - 1)) > MIX_MAX_PER_DECK_STRETCH + 1e-9) return null
        return SharedTempoGlide(bpm, outRate, inRate,
            abs(outRate - 1) / RATE_PER_BAR * 240 / out,
            abs(inRate - 1) / RATE_PER_BAR * 240 / incoming)
    }

    internal fun ratioBridge(out: Double, incoming: Double): Vc108Choreography? {
        if (!out.isFinite() || !incoming.isFinite() || minOf(out, incoming) <= 1) return null
        val ratio = incoming / out
        val pulseRatio = pulseRatio(ratio)
        val octave = if (ratio >= 1) ratio / 2 else 2 * ratio
        val rate = pulseRatio?.let { ratio / it } ?: octave.takeIf { abs(it - 1) <= .045 } ?: return null
        return Vc108Choreography(DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE, rate,
            approachSeconds = abs(rate - 1) / RATE_PER_BAR * 240 / out,
            echoBeats = pulseRatio?.let { (1.0 / it).toFloat() } ?: 1f,
            beatMatched = pulseRatio == null)
    }

    fun tripletRate(outgoingBpm: Double, incomingBpm: Double): Double? {
        if (outgoingBpm <= 1.0 || incomingBpm <= 1.0) return null
        val direct = incomingBpm / outgoingBpm
        return pulseRatio(direct)?.let { direct / it }
    }

    private fun pulseRatio(direct: Double): Double? = listOf(1.5, 2.0 / 3.0, .75, 4.0 / 3.0)
        .filter { abs(direct / it - 1.0) <= .045 }
        .minByOrNull { abs(direct / it - 1.0) }

    fun candidates(request: PlannerRequest): List<Vc108Choreography> {
        val out = request.outTrack.bpm
        val incoming = request.inTrack.bpm
        if (out <= 1.0 || incoming <= 1.0) return emptyList()
        val gridConfidence = minOf(request.outTrack.gridConfidence, request.inTrack.gridConfidence)
        if (octaveFold(out, incoming) != 1.0 && sharedGlide(out, incoming, gridConfidence) != null) return emptyList()
        val grid = gridConfidence >= MIN_BRIDGE_GRID_CONFIDENCE
        if (isWideGap(out, incoming)) {
            return listOfNotNull(ratioBridge(out, incoming)?.takeIf { grid }?.copy(nativeDrop = true, harmonicWash = true),
                Vc108Choreography(DjTechnique.LOOP_ROLL_DROP_SLAM, nativeDrop = true))
        }
        val direct = incoming / out
        val stretch = MIX_MAX_STRETCH
        return buildList {
            if (grid) {
                val tripletRate = tripletRate(out, incoming)
                if (tripletRate != null && abs(tripletRate - 1) <= stretch) {
                    pulseRatio(direct)?.let { pulse ->
                        add(Vc108Choreography(DjTechnique.POLYRHYTHMIC_ECHO_LOCK, tripletRate,
                            approachSeconds = 12.0, echoBeats = (1.0 / pulse).toFloat(),
                            beatMatched = false, harmonicWash = true))
                    }
                }
                val octaveRate = if (incoming >= out) direct / 2.0 else direct * 2.0
                if (abs(octaveRate - 1) <= stretch) {
                    add(Vc108Choreography(DjTechnique.HALF_DOUBLE_TIME_LOCK, octaveRate,
                        approachSeconds = if (abs(octaveRate - 1) > 1e-6) 12.0 else 0.0,
                        beatMatched = true, harmonicWash = true))
                }
                if (abs(direct - 1) >= .06 - 1e-9 && abs(direct - 1) <= stretch + 1e-9) {
                    val millis = ((12.0 + (abs(direct - 1) - .06) * 100.0) * 1_000).roundToLong()
                    add(Vc108Choreography(DjTechnique.APPROACH_TEMPO_RAMP, direct,
                        approachSeconds = millis.coerceIn(12_000, 24_000) / 1_000.0, beatMatched = true))
                }
            }
            add(Vc108Choreography(DjTechnique.DUB_ECHO_FREEZE, harmonicWash = true))
        }
    }
}
