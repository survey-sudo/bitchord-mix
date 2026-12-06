package com.music.bitchord.djmix.core.planner.maestro

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.NativeSessionAdmissionDecision
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.AcousticMixVerifier
import com.music.bitchord.djmix.core.planner.CamelotKey
import com.music.bitchord.djmix.core.planner.LayeringHarmony
import com.music.bitchord.djmix.core.planner.PlanTrace
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.planner.TempoBridgePlanner
import com.music.bitchord.djmix.core.planner.TrackSignalOps
import com.music.bitchord.djmix.core.planner.incomingAt
import com.music.bitchord.djmix.core.planner.outgoingAt
import com.music.bitchord.djmix.core.planner.approachMs
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs

internal val DjTechnique.isVocalStemMove: Boolean
    get() = this == DjTechnique.ACAPELLA_RIDE || this == DjTechnique.STEM_MASHUP_VOCAL_OVER

internal val DjTechnique.isStemDependentMove: Boolean
    get() = isVocalStemMove || this == DjTechnique.STAGGERED_STEM_SHUFFLE ||
        this == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE

/** Ranks qualified candidates from every planner family against the same song-level evidence. */
internal object MaestroJointRanker {
    /** Score margin within which a recent trick is filtered for variety; beyond this, the stronger fit wins. */
    private const val VARIETY_SCORE_TOLERANCE = 0.06

    private data class CandidateScore(val total: Double, val fit: Double)

    /** [trace], when given, only records why a candidate was dropped; it never changes what is kept. */
    fun rank(request: PlannerRequest, candidates: List<TransitionPlanV1>, limit: Int,
        trace: PlanTrace? = null): List<TransitionPlanV1> {
        if (candidates.isEmpty() || limit <= 0) return emptyList()
        val recent = AcousticMixVerifier.recentSignatures(request)
        val keys = LayeringHarmony.forPair(request)
        val ranked = candidates.asSequence()
            .filter { plan ->
                val dropped = if (plan.recipeId in request.excludedRecipeIds) "excluded" else
                    ForbiddenFxGuard.modeRefusal(request.djLevel, plan.recipeId, plan.choreography?.technique)
                        ?.let { "guard:" + it.substringBefore(':') }
                if (dropped != null) trace?.reject(plan, dropped)
                dropped == null
            }
            .filterNot { plan ->
                val dropped = request.preferNoStemVariant && (plan.requiredStems.isNotEmpty() ||
                    plan.choreography?.requiresVocalStem == true || plan.choreography?.technique?.isStemDependentMove == true)
                if (dropped) trace?.reject(plan, "stem-pref")
                dropped
            }
            .distinctBy { plan ->
                listOf(plan.recipeId, plan.choreography, plan.frozenExitMs, plan.frozenEntryMs, plan.overlapDurationMs)
            }
            .mapNotNull { plan ->
                if (keys == null) plan else keys.qualify(plan).also { if (it == null) trace?.reject(plan, "key-clash") }
            }
            .map { plan ->
                if (plan.acousticVerification == null) AcousticMixVerifier.verifyWithRepair(request, plan) else plan
            }
            .filter { plan ->
                val decision = NativeSessionAdmissionDecision.of(plan.acousticVerification)
                if (!decision.admitted) trace?.reject(plan, PlanTrace.verifierCause(decision))
                decision.admitted
            }
            .map { it to score(request, it, keys) }
            .sortedWith(compareByDescending<Pair<TransitionPlanV1, CandidateScore>> { it.second.total }
                .thenByDescending { it.first.overlapDurationMs })
            .toList()
        return if (request.djLevel == DjLevel.SUBTLE) ranked.take(limit).map { it.first } else {
            val distinct = ranked.distinctBy { it.first.choreography?.technique?.signatureMove }
            // Variety applies to tricks, not to the everyday blend a DJ returns to between them,
            // and never suppresses a recent trick whose intrinsic musical fit beats every fresh
            // alternative by > 0.06. Positive mode-preference nudges stay out of the variety gate
            // so evenly well-fitting festival moves still rotate cleanly.
            // Club returns to the blend between tricks; Festival rotates it like any other move.
            val everyday = { move: DjTechnique? -> move == DjTechnique.PHRASE_BLEND && request.djLevel == DjLevel.CLUB }
            val bestFreshFit = distinct.firstOrNull { (plan, _) ->
                val move = plan.choreography?.technique?.signatureMove
                move !in recent || everyday(move)
            }?.second?.fit ?: Double.NEGATIVE_INFINITY
            distinct.filterNot { (plan, candidateScore) ->
                val move = plan.choreography?.technique?.signatureMove
                move in recent && !everyday(move) &&
                    candidateScore.fit - bestFreshFit <= VARIETY_SCORE_TOLERANCE
            }
                .ifEmpty { distinct }
                .take(limit)
                .map { it.first }
        }
    }

    private fun score(request: PlannerRequest, plan: TransitionPlanV1, keys: LayeringHarmony?): CandidateScore {
        val out = request.outTrack
        val incoming = request.inTrack
        val outBar = TrackSignalOps.barDurationMs(out)
        val inBar = TrackSignalOps.barDurationMs(incoming)
        val phraseTolerance = (TrackSignalOps.beatDurationMs(out) / 3).coerceAtLeast(40L)
        val activeStart = plan.outgoingAt(plan.approachMs)
        val phraseFit = when {
            out.structure.phrases.any { abs(it.timeMs - activeStart) <= phraseTolerance } -> 1.0
            out.downbeatsMs.any { abs(it - activeStart) <= phraseTolerance } -> .72
            else -> .30
        }

        val outEnd = minOf(TrackSignalOps.safeOutEndMs(out), plan.frozenExitMs + plan.overlapDurationMs)
        val inEnd = minOf(TrackSignalOps.safeInEndMs(incoming), plan.frozenEntryMs + plan.overlapDurationMs)
        val outVocal = TrackSignalOps.maxVocalInWindow(out, plan.frozenExitMs, outEnd) ?: .25f
        val inVocal = TrackSignalOps.maxVocalInWindow(incoming, plan.frozenEntryMs, inEnd) ?: .25f
        val lyricInterruption = out.lyricSpans.any { it.startMs < outEnd && it.endMs > plan.frozenExitMs } ||
            incoming.lyricSpans.any { it.startMs < inEnd && it.endMs > plan.frozenEntryMs }
        val ridesVocal = plan.choreography?.requiresVocalStem == true && outVocal > .55f && inVocal < .4f
        val vocalRisk = if (ridesVocal) inVocal else maxOf(outVocal, inVocal)
        val vocalProtection = (1.0 - vocalRisk.coerceIn(0f, 1f) * .72 - if (lyricInterruption && !ridesVocal) .28 else 0.0)
            .coerceIn(0.0, 1.0)

        val shiftedHarmony = keys?.takeIf { plan.outgoingPitchSemitones != 0 || plan.incomingPitchSemitones != 0 }?.let {
            it.outgoing.transpose(plan.outgoingPitchSemitones).compatibilityScore(it.incoming.transpose(plan.incomingPitchSemitones))
        }
        val harmony = shiftedHarmony ?: TrackSignalOps.localOverlapHarmony(out, incoming, plan.frozenExitMs, plan.frozenEntryMs,
            ((plan.overlapDurationMs / outBar).toInt()).coerceIn(1, 16), outBar, inBar)
            ?: CamelotKey.compatibilityScore(
                out.keyCamelot, incoming.keyCamelot, out.keyConfidence, incoming.keyConfidence,
            )
        val outEnergy = TrackSignalOps.meanEnergyInWindow(out, plan.frozenExitMs,
            minOf(outEnd, plan.frozenExitMs + 4 * outBar))
        val inEnergy = TrackSignalOps.meanEnergyInWindow(incoming, plan.frozenEntryMs,
            minOf(inEnd, plan.frozenEntryMs + 4 * inBar))
        val energyContinuity = if (outEnergy == null || inEnergy == null) .5 else (1.0 - abs(outEnergy - inEnergy)).coerceIn(0.0, 1.0)

        val rate = plan.choreography?.outgoingRate ?: 1.0
        // A move that leaves both decks at native rate fits the tempo only when the tempos
        // (folded for half/double time) already agree; scoring it as a perfect fit regardless
        // let unmatched slams outrank beat-matched moves.
        val fold = TempoBridgePlanner.octaveFold(out.bpm, incoming.bpm)
        val nativeGap = if (out.bpm > 1 && incoming.bpm > 1) abs(incoming.bpm * fold / out.bpm - 1) else 0.0
        val stretch = if (plan.choreography?.beatMatched == true || rate != 1.0) abs(rate - 1.0) else nativeGap
        val tempoFit = (1.0 - stretch / request.djLevel.maxStretch.coerceAtLeast(.01)).coerceIn(0.0, 1.0)
        val choreography = plan.choreography
        val move = choreography?.technique
        val highEnergy = (outEnergy ?: .65) >= .62 && (inEnergy ?: .65) >= .62
        val incomingStrike = plan.incomingAt((plan.swapDownbeatMs - plan.frozenExitMs).toDouble())
        val landsOnDrop = TrackSignalOps.effectiveDrops(incoming).any { abs(it.timeMs - incomingStrike) <= 40 }
        val hasEarnedArrival = landsOnDrop ||
            TrackSignalOps.effectiveDrops(out).any { abs(it.timeMs - plan.frozenExitMs) <= 4 * outBar }
        val restrained = when {
            ridesVocal -> .22
            request.djLevel == DjLevel.SUBTLE && choreography?.tempoGlide != null &&
                TempoBridgePlanner.octaveFold(out.bpm, incoming.bpm) != 1.0 -> .30
            request.djLevel == DjLevel.SUBTLE && move == DjTechnique.VELVET_BLEND &&
                TempoBridgePlanner.isWideGap(out.bpm, incoming.bpm) && rate == 1.0 -> .30
            request.djLevel == DjLevel.SUBTLE && harmony < .4 -> if (choreography?.harmonicWash == true) .19 else -.08
            request.djLevel == DjLevel.SUBTLE && move == DjTechnique.VELVET_BLEND -> .16
            request.djLevel != DjLevel.SUBTLE && move == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE ->
                if (TempoBridgePlanner.sharedGlide(out.bpm, incoming.bpm, request.djLevel) != null) -.20 else .20
            // At Club the beat-matched phrase blend is the default move; a special move must earn
            // its place on the song evidence (it also edges out the near-cut ratio bridge).
            request.djLevel == DjLevel.CLUB && move == DjTechnique.PHRASE_BLEND -> .22
            // Festival: the Loop Roll slam is the tool for tempos nothing can blend, never the
            // default. Owner telemetry (vc124): it fired on 12 of 16 Festival mixes.
            request.djLevel == DjLevel.FESTIVAL && move == DjTechnique.LOOP_ROLL_DROP_SLAM ->
                if (TempoBridgePlanner.sharedGlide(out.bpm, incoming.bpm, request.djLevel) == null &&
                    TempoBridgePlanner.ratioBridge(out.bpm, incoming.bpm) == null) 0.0 else -.20
            request.djLevel == DjLevel.FESTIVAL && move == DjTechnique.DROP_SWAP && landsOnDrop -> .20
            request.djLevel == DjLevel.FESTIVAL && harmony < .55 && choreography?.melodySwap == true &&
                move in setOf(DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE, DjTechnique.STAGGERED_STEM_SHUFFLE) -> .18
            request.djLevel == DjLevel.FESTIVAL && move?.festivalRecipeId == plan.recipeId &&
                choreography.beatMatched -> .08
            // Below earned peak moves (.18/.20), above unearned ones: the blend between tricks.
            request.djLevel == DjLevel.FESTIVAL && move == DjTechnique.PHRASE_BLEND -> .10
            request.djLevel == DjLevel.SUBTLE && move?.family == com.music.bitchord.djmix.core.contracts.DjArchetypeFamily.FESTIVAL_PEAK_DROP -> -.22
            request.djLevel == DjLevel.CLUB && move in setOf(DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.RISER_BUILD_DROP) ->
                if (highEnergy && hasEarnedArrival) 0.0 else -.18
            request.djLevel == DjLevel.FESTIVAL && move?.family == com.music.bitchord.djmix.core.contracts.DjArchetypeFamily.FESTIVAL_PEAK_DROP ->
                if (highEnergy && hasEarnedArrival) .08 else -.08
            request.djLevel == DjLevel.SUBTLE && move in setOf(DjTechnique.VELVET_BLEND, DjTechnique.MUFFLE_FILTER_OPEN,
                DjTechnique.DUB_ECHO_FREEZE) -> .05
            else -> 0.0
        }
        val acoustic = plan.acousticVerification?.qualityScore ?: .5
        val compactPenalty = if (request.djLevel != DjLevel.SUBTLE)
            .10 * (1.0 - ((plan.overlapDurationMs - plan.approachMs) / (4 * outBar)).coerceIn(0.0, 1.0)) else 0.0
        val laterVocalEntry = request.djLevel == DjLevel.CLUB && inVocal > .55f && !landsOnDrop &&
            plan.frozenEntryMs > maxOf(incoming.silentIntroEndMs, incoming.recommendedCueInMs)
        val entryCost = if (laterVocalEntry) .12 * (TrackSignalOps.vocalAtMs(incoming,
            plan.frozenEntryMs + 2 * inBar) ?: 0f) else 0.0
        val cleanSectionArrival = request.djLevel != DjLevel.SUBTLE && incoming.structure.sections.any {
            abs(it.startMs - plan.frozenEntryMs) <= 40 && it.energy >= .60f &&
                (TrackSignalOps.vocalAtMs(incoming, it.startMs) ?: 0f) < .4f
        }
        val fit = acoustic * .30 + phraseFit * .18 + vocalProtection * .20 + harmony * .12 +
            energyContinuity * .10 + tempoFit * .10 + restrained.coerceAtMost(0.0) +
            plan.tasteAdjustment - compactPenalty - entryCost +
            if (cleanSectionArrival) .09 else 0.0
        return CandidateScore(total = fit + restrained.coerceAtLeast(0.0), fit = fit)
    }
}
