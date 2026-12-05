package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.SharedTempoGlide
import kotlin.math.abs
import kotlin.math.roundToLong

object TempoBridgePlanner {
    const val RATE_PER_BAR = .005

    /**
     * Fold [incoming] across standard DJ octave multiples {1:1, 2:1, 1:2} to find
     * the nearest metrical equivalent to [out] (e.g. 72.6 BPM half-time <-> 151.9 BPM).
     */
    internal fun foldedIncomingBpm(out: Double, incoming: Double): Double {
        if (!out.isFinite() || !incoming.isFinite() || out <= 1.0 || incoming <= 1.0) return incoming
        return listOf(incoming, incoming * 2.0, incoming * 0.5)
            .minBy { abs(it / out - 1.0) }
    }

    internal fun isWideGap(out: Double, incoming: Double): Boolean {
        if (!out.isFinite() || !incoming.isFinite() || minOf(out, incoming) <= 1.0) return false
        val folded = foldedIncomingBpm(out, incoming)
        return abs(folded / out - 1.0) > .18
    }

    fun sharedGlide(out: Double, incoming: Double, level: DjLevel): SharedTempoGlide? {
        if (!out.isFinite() || !incoming.isFinite() || minOf(out, incoming) <= 1.0) return null
        val folded = foldedIncomingBpm(out, incoming)
        val gap = abs(folded / out - 1.0)
        val direct = if (level == DjLevel.SUBTLE) .04 else .03
        val shared = when (level) { DjLevel.SUBTLE -> direct; DjLevel.CLUB, DjLevel.FESTIVAL -> .12 }
        if (gap > shared + 1e-9) return null
        val bpm = if (gap < direct - 1e-9) out else (out + folded) / 2.0
        val outRate = bpm / out
        val inRate = bpm / folded
        return SharedTempoGlide(bpm, outRate, inRate,
            abs(outRate - 1.0) / RATE_PER_BAR * 240.0 / out,
            abs(inRate - 1.0) / RATE_PER_BAR * 240.0 / folded)
    }

    /**
     * Open-format polyrhythmic metric bridges: 3:2 / 2:3 (triplet), 4:3 / 3:4
     * (dotted/three-quarter pulse, e.g. 132 -> 100 BPM via 3:4 = 99 BPM), and 2:1 / 1:2.
     */
    internal fun ratioBridge(out: Double, incoming: Double): Vc108Choreography? {
        if (!out.isFinite() || !incoming.isFinite() || minOf(out, incoming) <= 1.0) return null
        val direct = incoming / out
        val candidates = listOf(
            // (targetRatio, echoBeats, beatMatched)
            Triple(if (incoming >= out) direct / 1.5 else direct * 1.5, .75f, false),      // 3:2 / 2:3
            Triple(if (incoming >= out) direct / (4.0 / 3.0) else direct * (4.0 / 3.0), .75f, false), // 4:3 / 3:4
            Triple(if (direct >= 1.0) direct / 2.0 else direct * 2.0, 1f, true),           // 2:1 / 1:2
        ).filter { abs(it.first - 1.0) <= .05 }
        val best = candidates.minByOrNull { abs(it.first - 1.0) } ?: return null
        val rate = best.first
        return Vc108Choreography(DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE, rate,
            approachSeconds = abs(rate - 1.0) / RATE_PER_BAR * 240.0 / out,
            echoBeats = best.second, beatMatched = best.third)
    }

    fun tripletRate(outgoingBpm: Double, incomingBpm: Double): Double? {
        if (outgoingBpm <= 1.0 || incomingBpm <= 1.0) return null
        val direct = incomingBpm / outgoingBpm
        val ratio = if (incomingBpm >= outgoingBpm) direct / 1.5 else direct * 1.5
        return ratio.takeIf { abs(it - 1.0) <= .045 }
    }

    fun quarterTripletRate(outgoingBpm: Double, incomingBpm: Double): Double? {
        if (outgoingBpm <= 1.0 || incomingBpm <= 1.0) return null
        val direct = incomingBpm / outgoingBpm
        val ratio = if (incomingBpm >= outgoingBpm) direct / (4.0 / 3.0) else direct * (4.0 / 3.0)
        return ratio.takeIf { abs(it - 1.0) <= .05 }
    }

    fun candidates(request: PlannerRequest): List<Vc108Choreography> {
        val out = request.outTrack.bpm
        val incoming = request.inTrack.bpm
        if (out <= 1.0 || incoming <= 1.0) return emptyList()
        if (request.djLevel != DjLevel.SUBTLE && isWideGap(out, incoming)) {
            return listOfNotNull(ratioBridge(out, incoming)?.copy(nativeDrop = true, harmonicWash = true),
                Vc108Choreography(DjTechnique.LOOP_ROLL_DROP_SLAM, nativeDrop = true))
        }
        val direct = incoming / out
        val grid = minOf(request.outTrack.gridConfidence, request.inTrack.gridConfidence) >=
            TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD
        val stretch = request.djLevel.maxStretch
        val approachLimit = if (request.djLevel == DjLevel.FESTIVAL) .18 else stretch
        return buildList {
            if (grid && request.djLevel != DjLevel.SUBTLE) {
                val tripletRate = tripletRate(out, incoming)
                if (tripletRate != null && abs(tripletRate - 1) <= stretch) {
                    add(Vc108Choreography(DjTechnique.POLYRHYTHMIC_ECHO_LOCK, tripletRate,
                        approachSeconds = 12.0, echoBeats = .75f, beatMatched = false, harmonicWash = true))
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
