package com.music.bitchord.djmix.core.planner.maestro

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.CandidateEvidence
import com.music.bitchord.djmix.core.contracts.CandidateScoreSummary
import com.music.bitchord.djmix.core.contracts.PersonalizationDecision
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.MIX_MAX_STRETCH
import com.music.bitchord.djmix.core.contracts.NativeSessionAdmissionDecision
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.energyFraction
import com.music.bitchord.djmix.core.planner.AcousticMixVerifier
import com.music.bitchord.djmix.core.planner.CamelotKey
import com.music.bitchord.djmix.core.planner.LayeringHarmony
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import com.music.bitchord.djmix.core.planner.PlanTrace
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.planner.R9SeamSearch
import com.music.bitchord.djmix.core.planner.TempoBridgePlanner
import com.music.bitchord.djmix.core.planner.TrackSignalOps
import com.music.bitchord.djmix.core.planner.approachMs
import com.music.bitchord.djmix.core.planner.incomingAt
import com.music.bitchord.djmix.core.planner.outgoingAt
import com.music.bitchord.djmix.core.planner.outgoingRhythmAt
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs

internal val DjTechnique.isVocalStemMove: Boolean
    get() = this == DjTechnique.ACAPELLA_RIDE || this == DjTechnique.STEM_MASHUP_VOCAL_OVER

/** Moves that cannot be played as themselves without their stems; a dry rendition is a different move. */
val DjTechnique.isStemDependentMove: Boolean
    get() = isVocalStemMove || this == DjTechnique.STAGGERED_STEM_SHUFFLE ||
        this == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE || this == DjTechnique.INSTRUMENTAL_BED

/** Ranks qualified candidates from every planner family against the same song-level evidence. */
internal object MaestroJointRanker {
    /** Moves whose B arrives at the strike. HARMONIC_RISER already layers B in from its hold, so it is not charged. */
    private val ARRIVAL_MOVES = setOf(DjTechnique.DROP_SWAP, DjTechnique.DOUBLE_DROP, DjTechnique.RISER_BUILD_DROP,
        DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)

    /** Score margin within which a recent trick is filtered for variety; beyond this, the stronger fit wins. */
    private const val VARIETY_SCORE_TOLERANCE = 0.06

    internal data class CandidateScore(val total: Double, val fit: Double, val parts: Map<String, Double> = emptyMap())

    private data class GrooveCredit(val sharedArrival: Boolean = false, val continuity: Double = 0.0)

    /** The plans chosen, with the evidence of how they were chosen (kept separate so a plan stays what was ranked). */
    internal data class Ranking(val plans: List<TransitionPlanV1>, val evidence: CandidateEvidence) {
        /** The chosen plans, each carrying what was assumed, what could execute, and why this one won. */
        fun withEvidence(): List<TransitionPlanV1> =
            plans.map { it.copy(topScores = evidence.executable, candidateEvidence = evidence) }
    }

    /** The comparison pool scored as if every stem move could play, kept only as evidence of what was given up. */
    internal class Counterfactual(val request: PlannerRequest, val candidates: List<TransitionPlanV1>)

    /** [rankWithEvidence] without the evidence. */
    fun rank(request: PlannerRequest, candidates: List<TransitionPlanV1>, limit: Int,
        trace: PlanTrace? = null): List<TransitionPlanV1> = rankWithEvidence(request, candidates, limit, trace)?.plans.orEmpty()

    /**
     * [trace], when given, only records why a candidate was dropped; it never changes what is kept.
     *
     * Candidates are scored, then reduced to the arrangements that can execute: a stem move stays only when
     * [PlannerRequest.stemReadiness] says its own stems are in hand. [counterfactual] is scored apart (so it can
     * never move a decision) to show what the stem-enabled pool would have chosen.
     */
    internal fun rankWithEvidence(request: PlannerRequest, candidates: List<TransitionPlanV1>, limit: Int,
        trace: PlanTrace? = null, counterfactual: Counterfactual? = null, readinessLabel: String? = null): Ranking? {
        if (candidates.isEmpty() || limit <= 0) return null
        val recent = AcousticMixVerifier.recentSignatures(request)
        val ranked = scored(request, candidates, trace)
        val readiness = request.stemReadiness
        val readyByPlan = if (readiness == null) emptyMap() else ranked.associate { (plan, _) ->
            plan to (!needsStems(plan) || readiness.ready(plan))
        }
        val executable = if (readiness == null) ranked else ranked.filter { (plan, _) ->
            val ok = readyByPlan.getValue(plan)
            if (!ok) trace?.reject(plan, "stems-not-ready")
            ok
        }
        fun afterVariety(entries: List<Pair<TransitionPlanV1, CandidateScore>>): List<Pair<TransitionPlanV1, CandidateScore>> {
            val distinct = entries.distinctBy { it.first.choreography?.technique?.signatureMove ?: it.first.recipeId }
            val bestFreshFit = distinct.filter { (plan, _) -> plan.choreography?.technique?.signatureMove !in recent }
                .maxOfOrNull { it.second.fit } ?: Double.NEGATIVE_INFINITY
            return distinct.filterNot { (plan, score) ->
                plan.choreography?.technique?.signatureMove in recent && score.fit - bestFreshFit <= VARIETY_SCORE_TOLERANCE
            }.ifEmpty { distinct }
        }
        val finalRanking = afterVariety(executable)
        val kept = finalRanking.take(limit)
        if (kept.isEmpty()) return null
        fun summarise(entries: List<Pair<TransitionPlanV1, CandidateScore>>, ready: (TransitionPlanV1) -> Boolean?) = entries
            .distinctBy { it.first.choreography?.technique?.signatureMove ?: it.first.recipeId }
            .take(3).map { (plan, score) -> summary(plan, score, ready(plan)) }
        // What was assumed: the stem-enabled pool when one was set aside, else the pool that was ranked.
        val assumedRanked = counterfactual?.let { scored(it.request, it.candidates) } ?: ranked
        val assumedReady = counterfactual?.request?.stemReadiness ?: readiness
        val decision = PersonalizationDecision(neutralWinnerId = kept.first().first.planId)
        return Ranking(kept.map { (plan, score) -> plan.copy(
            scoreParts = score.parts.filterValues { it.isFinite() } + ("fit" to score.fit),
            personalization = decision, tasteAdjustment = 0.0) }, CandidateEvidence(
            assumed = summarise(afterVariety(assumedRanked)) { plan -> assumedReady?.takeIf { needsStems(plan) }?.ready(plan) }
                .map { it.copy(personalization = decision.copy(reason = "disabled", scope = "assumed_non_executable")) },
            // The chosen move leads: this is the pool after the variety filter, not before it.
            executable = summarise(finalRanking) { plan -> readyByPlan[plan] }.map { it.copy(personalization = decision) },
            bestStemless = ranked.firstOrNull { !needsStems(it.first) }?.let { (plan, score) -> summary(plan, score, null) },
            stemReadiness = readinessLabel ?: if (readiness == null) "assumed" else "exact",
        ))
    }

    /** A plan whose own stems must exist before it can play as the move that was ranked. */
    private fun needsStems(plan: TransitionPlanV1): Boolean =
        plan.requiredStems.isNotEmpty() || plan.choreography?.technique?.isStemDependentMove == true

    private fun summary(plan: TransitionPlanV1, score: CandidateScore, stemsReady: Boolean?) = CandidateScoreSummary(
        recipeId = plan.recipeId,
        recipeName = plan.recipeName,
        score = score.total,
        reason = plan.placementReasons.firstOrNull().orEmpty(),
        technique = plan.choreography?.technique?.name.orEmpty(),
        parts = score.parts.filterValues { it.isFinite() } + ("fit" to score.fit),
        exitMs = plan.frozenExitMs,
        entryMs = plan.frozenEntryMs,
        overlapMs = plan.overlapDurationMs,
        needsStems = needsStems(plan),
        stemsReady = if (needsStems(plan)) stemsReady else null,
    )

    /** Every admitted candidate with its score, best first (no variety filter). */
    internal fun scored(request: PlannerRequest, candidates: List<TransitionPlanV1>,
        trace: PlanTrace? = null): List<Pair<TransitionPlanV1, CandidateScore>> {
        val keys = LayeringHarmony.forPair(request)
        val incomingArrivals = TrackSignalOps.musicalArrivals(request.inTrack)
        val outgoingBuildEnds = TrackSignalOps.effectiveBuilds(request.outTrack).map { it.endMs }
        val admitted = candidates.asSequence()
            // Also neutralize direct candidate injection, not only PlannerRequest weights.
            .map { if (it.tasteAdjustment == 0.0) it else it.copy(tasteAdjustment = 0.0) }
            .filter { plan ->
                val dropped = if (plan.recipeId in request.excludedRecipeIds) "excluded" else
                    if (plan.planId in request.excludedPlanIds) "failed-before" else
                    ForbiddenFxGuard.transitionRefusal(plan.recipeId, plan.choreography?.technique)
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
            .map { plan ->
                keys?.qualify(plan) ?: plan
            }
            .map { plan ->
                if (plan.acousticVerification == null) AcousticMixVerifier.verifyWithRepair(request, plan) else plan
            }
            .filter { plan ->
                val report = plan.acousticVerification
                val decision = NativeSessionAdmissionDecision.of(report)
                // Envelope simulation is advisory except for a catastrophic dead-silence hole;
                // measured physical hazards remain rejected by NativeSessionAdmissionDecision.
                val catastrophicSimulatedHole = report?.source == AcousticProbeSource.ENVELOPE_SIMULATION &&
                    report.verdict == AcousticVerdict.FAILED &&
                    AcousticGate.G4_ENERGY !in report.unavailableEvidence &&
                    AcousticGate.G4_ENERGY in report.gates &&
                    report.gates[AcousticGate.G4_ENERGY] == false &&
                    AcousticHardDefect.ENERGY_HOLE in report.hardDefects &&
                    (report.metrics["energyDipLu"] ?: 0.0) >= 24.0
                if (!decision.admitted || catastrophicSimulatedHole) {
                    trace?.reject(plan, if (catastrophicSimulatedHole) "verifier:catastrophic-energy"
                        else PlanTrace.verifierCause(decision))
                }
                decision.admitted && !catastrophicSimulatedHole
            }
            .filter { plan ->
                val cause = MusicalEventAlignment.nonGlideDoubleDropRefusal(request, plan, requireTransient = false)
                if (cause != null) trace?.reject(plan, cause)
                cause == null
            }
            .toList()
        val groove = sameLandmarkCredits(request, admitted, incomingArrivals)
        return admitted.mapIndexed { index, plan ->
            plan to score(request, plan, keys, incomingArrivals, outgoingBuildEnds, groove[index] ?: GrooveCredit())
        }.sortedWith(compareByDescending<Pair<TransitionPlanV1, CandidateScore>> { it.second.total }
            .thenByDescending { it.first.overlapDurationMs })
    }

    private fun TransitionPlanV1.incomingStrikeMs(): Double = recipeParams[MusicalEventAlignment.IN_SOURCE_MS]
        ?: incomingAt((swapDownbeatMs - frozenExitMs).toDouble()).toDouble()

    // Compare only already admitted alternatives, at the same resolved B landmark. A relay is
    // not a general blend bonus; it earns continuity credit only when it substitutes for a peak.
    private fun sameLandmarkCredits(request: PlannerRequest, plans: List<TransitionPlanV1>, arrivals: List<Long>): Map<Int, GrooveCredit> {
        if (arrivals.isEmpty()) return emptyMap()
        val evidence = SameGrooveEvidence(request)
        val peaks = mutableMapOf<Long, MutableList<Int>>()
        val relays = mutableMapOf<Long, MutableList<Int>>()
        for ((index, plan) in plans.withIndex()) {
            val move = plan.choreography ?: continue
            val isRelay = move.bassSwap && (move.technique == DjTechnique.PHRASE_BLEND || move.technique == DjTechnique.LR4_BASS_SWAP)
            val isPeak = move.technique in ARRIVAL_MOVES || move.technique == DjTechnique.HARMONIC_RISER
            if (!(isPeak || isRelay)) continue
            val strike = plan.incomingStrikeMs()
            val landmark = arrivals.minByOrNull { abs(it - strike) }?.takeIf { abs(it - strike) <= 40 } ?: continue
            (if (isRelay) relays else peaks).getOrPut(landmark) { mutableListOf() }.add(index)
        }
        return buildMap {
            for ((landmark, alternatives) in relays) {
                val shared = peaks[landmark]?.filter { evidence.steadyIncomingBass(plans[it].frozenEntryMs, landmark) }
                    ?.takeIf { it.isNotEmpty() } ?: continue
                val layeredAttacks = shared.mapNotNull { evidence.layeredOutgoingAttack(plans[it]) }
                var contested = false
                for (index in alternatives) {
                    val relay = plans[index]
                    // Don't credit the relay as a substitute if it leaves a distinct
                    // layered A arrival behind, even if another peak here was redundant.
                    if (layeredAttacks.any { !evidence.preservesOutgoingAttack(relay, it) }) continue
                    val span = evidence.relayFraction(relay, landmark)
                    if (span > 0.0) {
                        // A small secondary term beside four-bar energy fit (.10); the solo
                        // approach and any two-deck time beyond one phrase add nothing.
                        put(index, GrooveCredit(continuity = .02 * span))
                        contested = true
                    }
                }
                if (contested) for (index in shared) put(index, GrooveCredit(sharedArrival = true))
            }
        }
    }

    private fun score(request: PlannerRequest, plan: TransitionPlanV1, keys: LayeringHarmony?,
        incomingArrivals: List<Long>, outgoingBuildEnds: List<Long>, groove: GrooveCredit): CandidateScore {
        val out = request.outTrack
        val incoming = request.inTrack
        val outBar = TrackSignalOps.barDurationMs(out)
        val inBar = TrackSignalOps.barDurationMs(incoming)
        val phraseTolerance = (TrackSignalOps.beatDurationMs(out) / 3).coerceAtLeast(40L)
        val activeStart = plan.outgoingAt(plan.approachMs)
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        val outStrike = plan.recipeParams[MusicalEventAlignment.OUT_SOURCE_MS] ?: plan.outgoingRhythmAt(strike).toDouble()
        val inStrike = plan.incomingStrikeMs()
        val landsOnDrop = incomingArrivals.any { abs(it - inStrike) <= 40 }
        val resolvesBuild = outgoingBuildEnds.any { abs(TrackSignalOps.musicalArrivalAt(out, it) - outStrike) <= 40 }
        val strikePhrase = out.structure.phrases.any { it.confidence >= .65f && abs(it.timeMs - outStrike) <= 40 }
        val strikeBar = out.downbeatsMs.any { abs(it - outStrike) <= 40 }
        // Only the added move owns R9 evidence. Legacy candidates keep the exact released score.
        val seam = if (request.r9SeamSearch && plan.choreography?.technique == DjTechnique.ROLE_HANDOFF)
            R9SeamSearch(request) else null
        val phraseFit = when {
            seam != null -> if (seam.evidenced(plan.frozenEntryMs)) 1.0 else .30
            // The bridge is placed at a verified ending and an incoming downbeat, not at a guessed exit bar.
            plan.choreography?.sparseBridgeDeck != null -> 1.0
            landsOnDrop && resolvesBuild -> 1.0
            strikePhrase && landsOnDrop -> 1.0
            strikeBar && landsOnDrop -> .85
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
        val mutesOutVocal = plan.choreography?.technique == DjTechnique.INSTRUMENTAL_BED &&
            plan.choreography.outgoingVocalMuteMs != null && !request.preferNoStemVariant &&
            plan.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS }
        val clearsVocalBed = mutesOutVocal && outVocal > .45f
        val vocalRisk = when {
            plan.choreography?.outgoingCodaEndMs != null -> inVocal
            ridesVocal -> inVocal
            mutesOutVocal -> TrackSignalOps.maxVocalInWindow(
                incoming,
                plan.frozenEntryMs,
                minOf(inEnd, plan.incomingAt(plan.choreography!!.outgoingVocalMuteMs!!.toDouble())),
            ) ?: 0f
            else -> maxOf(outVocal, inVocal)
        }
        val vocalProtection = seam?.vocalProtection(plan) ?: (1.0 - vocalRisk.coerceIn(0f, 1f) * .72 - if (lyricInterruption && !ridesVocal && !mutesOutVocal) .28 else 0.0)
            .coerceIn(0.0, 1.0)

        val shiftedHarmony = keys?.takeIf { plan.outgoingPitchSemitones != 0 || plan.incomingPitchSemitones != 0 }?.let {
            it.outgoing.transpose(plan.outgoingPitchSemitones).compatibilityScore(it.incoming.transpose(plan.incomingPitchSemitones))
        }
        val harmony = shiftedHarmony ?: TrackSignalOps.localOverlapHarmony(out, incoming, plan.frozenExitMs, plan.frozenEntryMs,
            ((plan.overlapDurationMs / outBar).toInt()).coerceIn(1, 16), outBar, inBar)
            ?: CamelotKey.compatibilityScore(
                out.keyCamelot, incoming.keyCamelot, out.keyConfidence, incoming.keyConfidence,
            )
        // Measure the 4-bar handover energy at the actual arrival/overlap instead of solo approach prep.
        val outEnergyStart = if (plan.choreography?.nativeDrop == true)
            (outStrike.toLong() - 2 * outBar).coerceAtLeast(0L) else activeStart
        val outEnergy = TrackSignalOps.meanEnergyInWindow(out, outEnergyStart,
            minOf(TrackSignalOps.safeOutEndMs(out), outEnergyStart + 4 * outBar))
        val inEnergyStart = if (plan.choreography?.nativeDrop == true) inStrike.toLong() else plan.frozenEntryMs
        val inEnergy = TrackSignalOps.meanEnergyInWindow(incoming, inEnergyStart,
            minOf(TrackSignalOps.safeInEndMs(incoming), inEnergyStart + 4 * inBar))
        val energyContinuity = seam?.energyContinuity(plan) ?: if (outEnergy == null || inEnergy == null) .5 else (1.0 - abs(outEnergy - inEnergy)).coerceIn(0.0, 1.0)

        val rate = plan.choreography?.outgoingRate ?: 1.0
        // A move that leaves both decks at native rate fits the tempo only when the tempos
        // (folded for half/double time) already agree; scoring it as a perfect fit regardless
        // let unmatched slams outrank beat-matched moves.
        val fold = TempoBridgePlanner.octaveFold(out.bpm, incoming.bpm)
        val nativeGap = if (out.bpm > 1 && incoming.bpm > 1) abs(incoming.bpm * fold / out.bpm - 1) else 0.0
        val stretch = maxOf(abs(rate - 1.0), if (plan.choreography?.beatMatched == true) 0.0 else nativeGap)
        // Only the groove-carrying deck supplies a pulse during this overlap.
        val tempoFit = if (plan.choreography?.sparseBridgeDeck != null) 1.0
            else (1.0 - stretch / MIX_MAX_STRETCH).coerceIn(0.0, 1.0)
        val choreography = plan.choreography
        val move = choreography?.technique
        val songFit = when {
            ridesVocal || clearsVocalBed -> .08
            move == DjTechnique.LOOP_ROLL_DROP_SLAM && choreography.tempoGlide != null && !landsOnDrop -> -.10
            move == DjTechnique.DOUBLE_DROP && landsOnDrop -> .05 * tempoFit
            landsOnDrop && resolvesBuild -> .04
            move == DjTechnique.PHRASE_BLEND -> .04
            else -> 0.0
        }
        val acoustic = plan.acousticVerification?.qualityScore ?: .5
        val compactPenalty = .10 * (1.0 - ((plan.overlapDurationMs - plan.approachMs) / (4 * outBar)).coerceIn(0.0, 1.0))
        val laterVocalEntry = move != DjTechnique.ROLE_HANDOFF && inVocal > .55f && !landsOnDrop &&
            plan.frozenEntryMs > maxOf(incoming.silentIntroEndMs, incoming.recommendedCueInMs)
        val entryCost = if (laterVocalEntry) .12 * (TrackSignalOps.vocalAtMs(incoming,
            plan.frozenEntryMs + 2 * inBar) ?: 0f) else 0.0
        val cleanSectionArrival = incoming.structure.sections.any {
            abs(it.startMs - plan.frozenEntryMs) <= 40 && it.energy >= .60f &&
                (TrackSignalOps.vocalAtMs(incoming, it.startMs) ?: 0f) < .4f
        }
        // Arrival lift is ranking evidence even when a build is detected. Higher energy
        // tolerates more lift; this changes preference, never candidate admission.
        val lift = plan.recipeParams[MusicalEventAlignment.ARRIVAL_LIFT_DB]
        val unearnedLift = if (move in ARRIVAL_MOVES && lift != null && lift.isFinite())
            (.025 * (lift - 2.0)).coerceIn(0.0, .20) * (1.0 - .5 * energyFraction(request.mixEnergy)) else 0.0
        val report = plan.acousticVerification
        val simulatedEnergyCost = if (report?.source == AcousticProbeSource.ENVELOPE_SIMULATION &&
            (report.verdict == AcousticVerdict.FAILED || report.gates[AcousticGate.G4_ENERGY] == false)) .45 else 0.0
        val harmonyCost = if (report?.gates?.get(AcousticGate.G6_HARMONY) == false &&
            choreography?.melodySwap != true) .35 else 0.0
        val dualVocalCost = if (report?.gates?.get(AcousticGate.G2_DUAL_VOCAL) == false) .55 else 0.0
        // Charge soft-admission opening costs only for entries outside strict structural/vocal preference.
        val softEntry = !TrackSignalOps.entryStrictAllowed(incoming, plan.frozenEntryMs, landsOnDrop)
        val openingVocalRisk = if (!landsOnDrop &&
            plan.frozenEntryMs > maxOf(incoming.silentIntroEndMs, incoming.recommendedCueInMs) + 40 &&
            (TrackSignalOps.vocalAtMs(incoming, plan.frozenEntryMs) ?: 0f) > .40f) {
            TrackSignalOps.vocalEntryPenalty(incoming, plan.frozenEntryMs)
        } else 0.0
        val openingCost = (if (softEntry) TrackSignalOps.entryPreferencePenalty(incoming, plan.frozenEntryMs, landsOnDrop) else 0.0) +
            openingVocalRisk
        // Keep A's actual build resolution in phrase/song fit. Only the additional credit
        // for B's already-preserved landmark is redundant; a separate clean cue still counts.
        val distinctCleanCue = cleanSectionArrival && abs(plan.frozenEntryMs - inStrike) > 40
        val arrivalCredit = if (distinctCleanCue || !groove.sharedArrival &&
            (cleanSectionArrival || landsOnDrop && resolvesBuild)) .04 else 0.0
        val seamFit = seam?.fit(plan)
        val seamTerm = seamFit?.let { .20 * (it - .5) } ?: 0.0
        val fit = acoustic * .30 + phraseFit * .18 + vocalProtection * .20 + harmony * .12 +
            energyContinuity * .10 + tempoFit * .10 + songFit +
            0.0 - compactPenalty - entryCost - unearnedLift - openingCost -
            simulatedEnergyCost - harmonyCost - dualVocalCost + arrivalCredit + groove.continuity + seamTerm
        val otherPeakEvidence = (move == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE) ||
            (move == DjTechnique.LOOP_ROLL_DROP_SLAM && choreography.nativeDrop) ||
            ((move?.isStemDependentMove == true || move == DjTechnique.GROOVE_TRADE) && plan.requiredStems.isNotEmpty())
        val repeatedBlend = request.recentTechniques.lastOrNull() == DjTechnique.PHRASE_BLEND
        val tilt = styleTilt(request.mixEnergy, move, landsOnDrop || otherPeakEvidence, repeatedBlend).let {
            if (groove.sharedArrival && !otherPeakEvidence) it.coerceAtMost(0.0) else it
        }
        return CandidateScore(total = fit + tilt, fit = fit, parts = mapOf(
            "acoustic" to acoustic, "phrase" to phraseFit, "vocal" to vocalProtection, "harmony" to harmony,
            "energy" to energyContinuity, "tempo" to tempoFit, "song" to songFit, "compact" to -compactPenalty,
            "entry" to -entryCost, "opening" to -openingCost, "simulatedEnergyCost" to -simulatedEnergyCost,
            "harmonyCost" to -harmonyCost, "dualVocalCost" to -dualVocalCost,
            "lift" to (lift ?: Double.NaN), "liftCost" to -unearnedLift, "tilt" to tilt,
            "arrival" to arrivalCredit, "grooveContinuity" to groove.continuity,
            "musical" to (fit + tilt), "taste" to 0.0,
            "overlapBars" to plan.overlapDurationMs / outBar.toDouble()) +
            if (seamFit != null) mapOf("seamFit" to seamFit, "seamTerm" to seamTerm, "seamBed" to seam!!.bedFit(plan)) else emptyMap())
    }

    internal fun styleTilt(energy: Int, move: DjTechnique?, earnedPeak: Boolean, repeatedBlend: Boolean = false): Double {
        val setting = energyFraction(energy)
        val bias = .055 * (2 * setting - 1)
        return when (move) {
            DjTechnique.PHRASE_BLEND -> .070 - .080 * setting - if (repeatedBlend) .030 * setting else 0.0
            DjTechnique.VELVET_BLEND, DjTechnique.LR4_BASS_SWAP, DjTechnique.MUFFLE_FILTER_OPEN,
            DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.HOOK_INTERPOLATION_TEASE,
            DjTechnique.BASS_TRADE -> -bias * .8
            DjTechnique.DROP_SWAP, DjTechnique.DOUBLE_DROP, DjTechnique.RISER_BUILD_DROP,
            DjTechnique.HARMONIC_RISER, DjTechnique.LOOP_ROLL_DROP_SLAM,
            DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE,
            DjTechnique.STEM_MASHUP_VOCAL_OVER, DjTechnique.STAGGERED_STEM_SHUFFLE,
            DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE, DjTechnique.ACAPELLA_RIDE,
            DjTechnique.GROOVE_TRADE, DjTechnique.INSTRUMENTAL_BED -> if (earnedPeak) bias else 0.0
            else -> 0.0
        }
    }
}
