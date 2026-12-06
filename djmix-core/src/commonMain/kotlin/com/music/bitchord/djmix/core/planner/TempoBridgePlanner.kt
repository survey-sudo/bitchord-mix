package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.SharedTempoGlide
import kotlin.math.abs
import kotlin.math.roundToLong

object TempoBridgePlanner {
    const val RATE_PER_BAR = .005
    internal const val MIN_BRIDGE_GRID_CONFIDENCE = .65f

    internal fun isWideGap(out: Double, incoming: Double): Boolean =
        out.isFinite() && incoming.isFinite() && minOf(out, incoming) > 1.0 &&
            abs(incoming * octaveFold(out, incoming) / out - 1) > .18

    internal fun octaveFold(out: Double, incoming: Double): Double =
        if (!out.isFinite() || !incoming.isFinite() || minOf(out, incoming) <= 1.0) 1.0
        else listOf(1.0, 2.0, .5).minBy { abs(out / (incoming * it) - 1) }

    fun sharedGlide(out: Double, incoming: Double, level: DjLevel): SharedTempoGlide? {
        if (!out.isFinite() || !incoming.isFinite() || minOf(out, incoming) <= 1.0) return null
        val fold = octaveFold(out, incoming)
        val aligned = incoming * fold
        val gap = abs(aligned / out - 1)
        val direct = if (level == DjLevel.SUBTLE) .04 else .03
        val shared = when (level) {
            DjLevel.SUBTLE -> if (fold == 1.0) direct else 2 * level.maxStretch
            DjLevel.CLUB, DjLevel.FESTIVAL -> .12
        }
        if (gap > shared + 1e-9) return null
        val bpm = if (gap < direct - 1e-9) out else (out + aligned) / 2
        val outRate = bpm / out
        val inRate = bpm / aligned
        if (maxOf(abs(outRate - 1), abs(inRate - 1)) > level.maxStretch + 1e-9) return null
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
        if (octaveFold(out, incoming) != 1.0 && sharedGlide(out, incoming, request.djLevel) != null) return emptyList()
        val grid = minOf(request.outTrack.gridConfidence, request.inTrack.gridConfidence) >=
            MIN_BRIDGE_GRID_CONFIDENCE
        if (request.djLevel != DjLevel.SUBTLE && isWideGap(out, incoming)) {
            return listOfNotNull(ratioBridge(out, incoming)?.takeIf { grid }?.copy(nativeDrop = true, harmonicWash = true),
                Vc108Choreography(DjTechnique.LOOP_ROLL_DROP_SLAM, nativeDrop = true))
        }
        val direct = incoming / out
        val stretch = request.djLevel.maxStretch
        val approachLimit = if (request.djLevel == DjLevel.FESTIVAL) .18 else stretch
        return buildList {
            if (grid && request.djLevel != DjLevel.SUBTLE) {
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
                if (abs(direct - 1) >= .06 - 1e-9 && abs(direct - 1) <= approachLimit + 1e-9) {
                    val millis = ((12.0 + (abs(direct - 1) - .06) * 100.0) * 1_000).roundToLong()
                    add(Vc108Choreography(DjTechnique.APPROACH_TEMPO_RAMP, direct,
                        approachSeconds = millis.coerceIn(12_000, 24_000) / 1_000.0, beatMatched = true))
                }
            }
            if (request.djLevel == DjLevel.SUBTLE) {
                add(Vc108Choreography(DjTechnique.DUB_ECHO_FREEZE, harmonicWash = true))
            }
        }
    }
}
