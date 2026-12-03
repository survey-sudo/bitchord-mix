package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import kotlin.math.abs
import kotlin.math.roundToLong

object TempoBridgePlanner {
    fun tripletRate(outgoingBpm: Double, incomingBpm: Double): Double? {
        if (outgoingBpm <= 1.0 || incomingBpm <= 1.0) return null
        val direct = incomingBpm / outgoingBpm
        val ratio = if (incomingBpm >= outgoingBpm) direct / 1.5 else direct * 1.5
        return ratio.takeIf { abs(it - 1.0) <= .045 }
    }

    fun candidates(request: PlannerRequest): List<Vc108Choreography> {
        val out = request.outTrack.bpm
        val incoming = request.inTrack.bpm
        if (out <= 1.0 || incoming <= 1.0) return emptyList()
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
                        approachSeconds = 12.0, echoBeats = .75f, beatMatched = true, harmonicWash = true))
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
            add(Vc108Choreography(DjTechnique.DUB_ECHO_FREEZE, harmonicWash = true))
        }
    }
}
