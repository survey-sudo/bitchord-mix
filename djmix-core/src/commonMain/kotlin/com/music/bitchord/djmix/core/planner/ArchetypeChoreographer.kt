package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.InstrumentalBedCarry
import com.music.bitchord.djmix.core.contracts.LinkedBassEdge
import com.music.bitchord.djmix.core.contracts.EnergyGainPoint
import kotlin.math.abs
import kotlin.math.roundToLong

object ArchetypeChoreographer {
    fun shouldSwapBass(request: PlannerRequest, plan: TransitionPlanV1): Boolean {
        val beat = TrackSignalOps.beatDurationMs(request.inTrack)
        val span = plan.overlapDurationMs.coerceIn(1, 120_000)
        val audible = plan.approachMs.roundToLong().coerceIn(0, span - 1)
        val swap = (plan.swapDownbeatMs - plan.frozenExitMs).coerceIn(audible, span - 1)
        fun comparable(time: Long): Boolean {
            val out = request.outTrack.bassAt(plan.outgoingAt(time.toDouble())) ?: return false
            val incoming = request.inTrack.bassAt(plan.incomingAt(time.toDouble())) ?: return false
            return minOf(out, incoming) > -55.0 && abs(out - incoming) <= 12.0
        }
        return comparable(swap) && (audible until span step beat).let { samples ->
            samples.count(::comparable) * 2 >= samples.count()
        }
    }

    private fun bestPitch(request: PlannerRequest, plan: TransitionPlanV1): Int {
        val baseline = averageRoughness(request, plan) ?: return 0
        return listOf(-1, 1, -2, 2).mapNotNull { shift ->
            averageRoughness(request, plan.copy(outgoingPitchSemitones = shift))?.let { shift to it }
        }.minByOrNull { it.second }?.takeIf { it.second < baseline - .15 }?.first ?: 0
    }

    private fun averageRoughness(request: PlannerRequest, plan: TransitionPlanV1): Double? =
        ((plan.approachMs.toLong()) until plan.overlapDurationMs step TrackSignalOps.beatDurationMs(request.inTrack))
            .mapNotNull { acousticRoughness(request, plan, it.toDouble()) }.takeIf { it.isNotEmpty() }?.average()

    internal fun repair(
        request: PlannerRequest,
        plan: TransitionPlanV1,
        report: AcousticVerificationReport,
        actions: MutableList<String>,
    ): TransitionPlanV1? {
        var candidate = plan
        var move = plan.choreography ?: return null
        val beat = TrackSignalOps.beatDurationMs(request.inTrack)
        val vocalStem = !request.preferNoStemVariant && plan.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS }
        if (report.gates[AcousticGate.G1_PHRASE] == false) {
            val current = move.outgoingVocalMuteMs ?: move.vocalFinishOffsetMs ?: plan.overlapDurationMs
            val phrase = request.outgoingPhraseAt(plan.outgoingAt(current.toDouble()))
            val maxOut = minOf(TrackSignalOps.safeOutEndMs(request.outTrack), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE)
            val cutAt = plan.outgoingAt(current.toDouble())
            val safeEnds = request.outTrack.breathPocketsMs.filter { it.endMs - it.startMs >= 40 }.map { it.startMs } +
                request.outTrack.lyricSpans.map { it.endMs } + request.lyricsOut.map { it.endMs }
            val offsets = safeEnds.filter { it > cutAt && it <= cutAt + 4 * plan.barDurationMs }.map { it - cutAt }.sorted()
            val shift = (offsets + if (report.source != com.music.bitchord.djmix.core.contracts.AcousticProbeSource.NATIVE_PCM)
                (1L..4L).map { it * plan.barDurationMs } else emptyList()).firstOrNull { offset ->
                plan.outgoingAt(plan.overlapDurationMs.toDouble()) + offset <= maxOut &&
                    !request.outgoingPhraseAt(plan.outgoingAt(current.toDouble()) + offset).exitBlocked
            }
            if (shift != null) {
                candidate = candidate.copy(frozenExitMs = candidate.frozenExitMs + shift,
                    swapDownbeatMs = candidate.swapDownbeatMs + shift,
                    tempoKnots = candidate.tempoKnots.map { knot -> knot.copy(trackPosMs = knot.trackPosMs + shift,
                        exactTrackPosSec = knot.exactTrackPosSec?.plus(shift / 1000.0)) })
                actions += "G1: moved exit by $shift ms to breath pocket / lyric phrase end"
            } else if (vocalStem && phrase.phraseFinishMs != null) {
                val finish = ((phrase.phraseFinishMs - plan.frozenExitMs) / move.outgoingRate).roundToLong()
                if (plan.outgoingAt(finish + 450.0) <= maxOut && finish != move.vocalFinishOffsetMs) {
                    move = move.copy(hardVocalCut = false, vocalFinishOffsetMs = finish, outgoingVocalMuteMs = null)
                    actions += "G1: retained the unlooped vocal through its phrase finish"
                }
            }
        }
        if (report.gates[AcousticGate.G2_DUAL_VOCAL] == false) {
            val clean = (minOf(plan.overlapDurationMs - beat, move.vocalFinishOffsetMs ?: plan.overlapDurationMs / 2))
                .coerceAtLeast(0)
            val delay = maxOf(move.incomingVocalDelayMs + beat, clean + beat).coerceAtMost(plan.overlapDurationMs)
            move = move.copy(incomingVocalDelayMs = delay,
                outgoingVocalMuteMs = clean.takeUnless { request.outgoingPhraseAt(plan.outgoingAt(it.toDouble())).exitBlocked })
            if (!vocalStem || plan.requiredStems.none { it.deck == DeckTarget.IN && it.stem == StemKind.VOCALS }) {
                candidate = candidate.copy(recipeParams = candidate.recipeParams + ("incomingHoldSec" to delay / 1000.0))
            }
            actions += "G2: Mosaikbox vocal relay; delayed incoming vocal until $delay ms"
        }
        if (report.gates[AcousticGate.G3_SUB_BASS] == false) {
            val a = report.metrics["outSubBassDbfs"] ?: request.outTrack.bassAt(candidate.swapDownbeatMs) ?: -120.0
            val b = report.metrics["inSubBassDbfs"] ?: request.inTrack.bassAt(candidate.frozenEntryMs) ?: -120.0
            val single = abs(a - b) > 12
            val swapMs = (candidate.swapDownbeatMs - candidate.frozenExitMs).coerceIn(20, candidate.overlapDurationMs - 20)
            move = move.copy(bassSwap = !single, bassEdges = if (single) emptyList() else listOf(LinkedBassEdge(swapMs, DeckTarget.IN)),
                soleBassOwner = if (single) if (a > b) DeckTarget.OUT else DeckTarget.IN else null)
            candidate = candidate.copy(recipeParams = candidate.recipeParams + ("clubEngine" to 1.0))
            actions += if (single) "G3: kept the sole bass owner open" else "G3: linked LR4 lane 20 bass swap, 20 ms cross-edge"
        }
        if (report.gates[AcousticGate.G4_ENERGY] == false || report.energyCorrection.isNotEmpty()) {
            if (report.energyCorrection.isNotEmpty()) {
                val previous = move.energyGain
                fun previousAt(time: Long): Double {
                    if (previous.isEmpty()) return 0.0
                    val right = previous.indexOfFirst { it.mixMs >= time }
                    if (right < 0) return previous.last().gainDb
                    if (right == 0) return previous.first().gainDb
                    val a = previous[right - 1]; val b = previous[right]
                    return a.gainDb + (b.gainDb - a.gainDb) * (time - a.mixMs).toDouble() / (b.mixMs - a.mixMs)
                }
                move = move.copy(energyGain = report.energyCorrection.map { point ->
                    EnergyGainPoint(point.mixMs, (previousAt(point.mixMs) + point.gainDb).coerceIn(-18.0, 12.0))
                })
                actions += "G4: measured local energy compensation; retained phrase geometry and source clock"
            } else {
                val dip = report.metrics["energyDipLu"] ?: 0.0
                val spike = report.metrics["energySpikeLu"] ?: 0.0
                val trim = (request.outTrack.loudSectionP90Lufs - request.inTrack.loudSectionP90Lufs)
                    .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
                move = move.copy(deckBAutoTrimDb = trim)
                if (dip > 5.0) {
                    val start = (candidate.approachMs.roundToLong() + 16 * beat).coerceAtMost(candidate.overlapDurationMs - beat)
                    move = move.copy(bedCarry = InstrumentalBedCarry(start.coerceAtLeast(0), 16))
                    candidate = candidate.copy(recipeParams = candidate.recipeParams + ("clubEngine" to 1.0))
                    actions += "G4: Auto-Loop-Bed Rescue, last full-energy 4 bars; rechecked Deck B loud-section trim"
                }
                if (spike > 2.5 || (report.metrics["truePeakDbtp"] ?: -1.0) > -.95) {
                    move = move.copy(wetReturnDb = move.wetReturnDb - 3f,
                        energyCompensationDb = (move.energyCompensationDb - 1.5).coerceAtLeast(-6.0))
                    actions += "G4: wet FX return -3 dB; tightened equal-power overlap; rechecked Deck B trim"
                }
            }
        }
        if (report.gates[AcousticGate.G6_HARMONY] == false) {
            val shift = bestPitch(request, candidate)
            if (shift != 0 && shift != candidate.outgoingPitchSemitones) {
                candidate = candidate.copy(outgoingPitchSemitones = shift)
                actions += "G6: nudged outgoing pitch by $shift semitones"
            } else {
                move = move.copy(melodySwap = true)
                candidate = candidate.copy(recipeParams = candidate.recipeParams + ("clubEngine" to 1.0))
                actions += "G6: Melody Swap; carved outgoing other and LR4 high-mid above 650 Hz"
            }
        }
        return candidate.copy(choreography = move).takeIf { it != plan }
    }
}
