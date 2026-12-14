package com.music.bitchord.djmix.core.planner.maestro

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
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
import com.music.bitchord.djmix.core.planner.SignalEvidenceState
import com.music.bitchord.djmix.core.planner.TempoBridgePlanner
import com.music.bitchord.djmix.core.planner.TrackSignalOps
import com.music.bitchord.djmix.core.planner.approachMs
import com.music.bitchord.djmix.core.planner.bassAt
import com.music.bitchord.djmix.core.planner.hasFullGrooveStems
import com.music.bitchord.djmix.core.planner.incomingAt
import com.music.bitchord.djmix.core.planner.outgoingAt
import com.music.bitchord.djmix.core.planner.outgoingRhythmAt
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToLong
import kotlin.math.sin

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

    private data class MixClockEvidence(
        val audibleOverlapSec: Double,
        val firstAudibleOverlapMixMs: Double?,
        val lastAudibleOverlapMixMs: Double?,
        val dualVocalClashSec: Double,
        val dualBassClashSec: Double,
        val unwarpedPulseClashSec: Double,
        val audibleLyricClash: Boolean,
        val outDryCutMixMs: Double,
        val vocalState: SignalEvidenceState,
        val bassState: SignalEvidenceState,
        val hasBassCarve: Boolean,
    )

    private fun nearestBeatMs(beats: List<Long>, sourceMs: Long): Long? {
        if (beats.isEmpty()) return null
        val idx = beats.binarySearch(sourceMs)
        if (idx >= 0) return beats[idx]
        val ins = -idx - 1
        val before = beats.getOrNull(ins - 1)
        val after = beats.getOrNull(ins)
        return when {
            before == null -> after
            after == null -> before
            sourceMs - before <= after - sourceMs -> before
            else -> after
        }
    }

    private fun evaluateMixClock(request: PlannerRequest, plan: TransitionPlanV1): MixClockEvidence {
        val out = request.outTrack
        val incoming = request.inTrack
        val move = plan.choreography
        val duration = plan.overlapDurationMs.toDouble().coerceAtLeast(1.0)
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble().coerceIn(0.0, duration)
        val curves = move?.takeIf { plan.recipeParams["clubEngine"] == 1.0 }
            ?.let { ClubEngineCurves(plan, it, hasFullGrooveStems(request, plan)) }
        val lanes = curves?.compiledLanes()
        val outLyrics = out.lyricSpans + request.lyricsOut.map { com.music.bitchord.djmix.core.contracts.LyricPhraseSpan(it.startMs, it.endMs) }
        val inLyrics = incoming.lyricSpans + request.lyricsIn.map { com.music.bitchord.djmix.core.contracts.LyricPhraseSpan(it.startMs, it.endMs) }
        val teaserStart = move?.incomingLoopStartMixSec?.times(1000)
        val teaserRelease = move?.incomingLoopReleaseMixSec?.times(1000)
        val hold = (plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000
        val unwarped = move?.beatMatched != true && out.beatsMs.isNotEmpty() && incoming.beatsMs.isNotEmpty()
        val outRate = (move?.outgoingRate ?: 1.0).takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val inRate = (move?.incomingRate ?: 1.0).takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val stepMs = 200.0
        var audibleOverlapSec = 0.0
        var firstAudibleOverlapMixMs: Double? = null
        var lastAudibleOverlapMixMs: Double? = null
        var dualVocalClashSec = 0.0
        var dualBassClashSec = 0.0
        var unwarpedPulseClashSec = 0.0
        var vocalUnknownSec = 0.0
        var bassUnknownSec = 0.0
        var bassCarvedSec = 0.0
        var anyVocalActive = false
        var anyDualBassActive = false
        var audibleLyricClash = false
        var outDryCutMixMs = 0.0
        var startMs = 0.0
        while (startMs < duration) {
            val spanMs = minOf(stepMs, duration - startMs)
            val t = startMs + spanMs * 0.5
            val tSec = t / 1000.0
            val dtSec = spanMs / 1000.0
            val progress = ((t - plan.approachMs) / (duration - plan.approachMs).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
            val outDry = lanes?.outDryGain(tSec) ?: cos(progress * PI / 2)
            val teaserActive = teaserStart != null && teaserRelease != null && t >= teaserStart && t < teaserRelease
            val inDry = lanes?.inDryGain(tSec) ?: (sin(progress * PI / 2) * when {
                teaserActive -> .45
                t < hold -> 0.0
                else -> 1.0
            })
            if (outDry > 0.15) outDryCutMixMs = startMs + spanMs
            if (minOf(outDry, inDry) > 0.15) {
                if (firstAudibleOverlapMixMs == null) firstAudibleOverlapMixMs = startMs
                lastAudibleOverlapMixMs = startMs + spanMs
                audibleOverlapSec += dtSec
                val aAt = plan.outgoingRhythmAt(t)
                val bAt = plan.incomingAt(t)
                val keptVocal = move?.vocalFinishOffsetMs?.let { (1.0 - (t - it) / 450.0).coerceIn(0.0, 1.0) }
                val outMid = when {
                    move?.outgoingVocalMuteMs?.let { t >= it } == true -> 0.0
                    keptVocal != null -> maxOf(outDry * (lanes?.outHighMidGain(tSec) ?: 1.0), keptVocal)
                    else -> outDry * (lanes?.outHighMidGain(tSec) ?: 1.0)
                }
                val inMid = if (teaserActive || t < (move?.incomingVocalDelayMs ?: 0)) 0.0
                    else inDry * (lanes?.inHighMidGain(tSec) ?: 1.0)
                val outLyric = outLyrics.any { it.contains(aAt) }
                val inLyric = inLyrics.any { it.contains(bAt) }
                val outVocVal = TrackSignalOps.vocalAtMs(out, aAt)
                val inVocVal = TrackSignalOps.vocalAtMs(incoming, bAt)
                val outVocState = when {
                    outLyric -> SignalEvidenceState.OBSERVED_ACTIVE
                    outVocVal == null -> SignalEvidenceState.UNKNOWN
                    outVocVal >= 0.42f -> SignalEvidenceState.OBSERVED_ACTIVE
                    else -> SignalEvidenceState.OBSERVED_QUIET
                }
                val inVocState = when {
                    inLyric -> SignalEvidenceState.OBSERVED_ACTIVE
                    inVocVal == null -> SignalEvidenceState.UNKNOWN
                    inVocVal >= 0.42f -> SignalEvidenceState.OBSERVED_ACTIVE
                    else -> SignalEvidenceState.OBSERVED_QUIET
                }
                if (outVocState == SignalEvidenceState.UNKNOWN || inVocState == SignalEvidenceState.UNKNOWN) {
                    vocalUnknownSec += dtSec
                }
                if (outVocState == SignalEvidenceState.OBSERVED_ACTIVE || inVocState == SignalEvidenceState.OBSERVED_ACTIVE) {
                    anyVocalActive = true
                }
                if (outVocState == SignalEvidenceState.OBSERVED_ACTIVE &&
                    inVocState == SignalEvidenceState.OBSERVED_ACTIVE &&
                    outMid > 0.25 && inMid > 0.25
                ) {
                    dualVocalClashSec += dtSec
                    if (outLyric && inLyric) audibleLyricClash = true
                }

                val wash = move?.harmonicWash == true && t >= plan.approachMs && lanes?.outFilter == null
                val outSub = outDry * (lanes?.outBassGain(tSec) ?: if (move?.bassSwap == true && t >= strike) .025 else 1.0) *
                    (if (wash) .08 else 1.0)
                val inSub = if (teaserActive) 0.0
                    else inDry * (lanes?.inBassGain(tSec) ?: if (move?.bassSwap == true && t < strike) .025 else 1.0)
                if (minOf(outSub, inSub) <= 0.25) bassCarvedSec += dtSec
                val outBassDb = out.bassAt(aAt)
                val inBassDb = incoming.bassAt(bAt)
                val outBassState = when {
                    outBassDb == null -> SignalEvidenceState.UNKNOWN
                    outBassDb > -55.0 -> SignalEvidenceState.OBSERVED_ACTIVE
                    else -> SignalEvidenceState.OBSERVED_QUIET
                }
                val inBassState = when {
                    inBassDb == null -> SignalEvidenceState.UNKNOWN
                    inBassDb > -55.0 -> SignalEvidenceState.OBSERVED_ACTIVE
                    else -> SignalEvidenceState.OBSERVED_QUIET
                }
                if (outBassState == SignalEvidenceState.UNKNOWN || inBassState == SignalEvidenceState.UNKNOWN) {
                    bassUnknownSec += dtSec
                }
                if (outBassState == SignalEvidenceState.OBSERVED_ACTIVE && inBassState == SignalEvidenceState.OBSERVED_ACTIVE) {
                    anyDualBassActive = true
                    if (outSub > 0.25 && inSub > 0.25) {
                        val audOutDb = outBassDb!! + 20.0 * log10(outSub)
                        val audInDb = inBassDb!! + 20.0 * log10(inSub)
                        if (minOf(audOutDb, audInDb) > -55.0 && abs(audOutDb - audInDb) <= 14.0) {
                            dualBassClashSec += dtSec
                        }
                    }
                }
                if (unwarped && outSub >= 0.25 && inSub >= 0.25 &&
                    outBassDb != null && inBassDb != null && outBassDb > -24.0 && inBassDb > -24.0
                ) {
                    val outBeatSrc = nearestBeatMs(out.beatsMs, aAt)
                    val inBeatSrc = nearestBeatMs(incoming.beatsMs, bAt)
                    if (outBeatSrc != null && inBeatSrc != null) {
                        val outBeatMixMs = t + (outBeatSrc - aAt) / outRate
                        val inNearOutSrc = nearestBeatMs(incoming.beatsMs, bAt + ((outBeatMixMs - t) * inRate).roundToLong())
                            ?: inBeatSrc
                        val lagFromOut = abs(outBeatMixMs - (t + (inNearOutSrc - bAt) / inRate))
                        val inBeatMixMs = t + (inBeatSrc - bAt) / inRate
                        val outNearInSrc = nearestBeatMs(out.beatsMs, aAt + ((inBeatMixMs - t) * outRate).roundToLong())
                            ?: outBeatSrc
                        val lagFromIn = abs(inBeatMixMs - (t + (outNearInSrc - aAt) / outRate))
                        if (minOf(lagFromOut, lagFromIn) > 35.0) {
                            unwarpedPulseClashSec += dtSec
                        }
                    }
                }
            }
            startMs += stepMs
        }
        val vocalState = when {
            audibleOverlapSec <= 0.05 -> if ((out.vocalPresence50fps.isNotEmpty() || outLyrics.isNotEmpty()) &&
                (incoming.vocalPresence50fps.isNotEmpty() || inLyrics.isNotEmpty())
            ) SignalEvidenceState.OBSERVED_QUIET else SignalEvidenceState.UNKNOWN
            vocalUnknownSec >= audibleOverlapSec * 0.5 -> SignalEvidenceState.UNKNOWN
            anyVocalActive -> SignalEvidenceState.OBSERVED_ACTIVE
            else -> SignalEvidenceState.OBSERVED_QUIET
        }
        val bassState = when {
            audibleOverlapSec > 0.05 && bassUnknownSec >= audibleOverlapSec * 0.5 -> SignalEvidenceState.UNKNOWN
            anyDualBassActive -> SignalEvidenceState.OBSERVED_ACTIVE
            else -> SignalEvidenceState.OBSERVED_QUIET
        }
        val hasBassCarve = audibleOverlapSec <= 0.05 || bassCarvedSec >= audibleOverlapSec * 0.75
        return MixClockEvidence(
            audibleOverlapSec = audibleOverlapSec,
            firstAudibleOverlapMixMs = firstAudibleOverlapMixMs,
            lastAudibleOverlapMixMs = lastAudibleOverlapMixMs,
            dualVocalClashSec = dualVocalClashSec,
            dualBassClashSec = dualBassClashSec,
            unwarpedPulseClashSec = unwarpedPulseClashSec,
            audibleLyricClash = audibleLyricClash,
            outDryCutMixMs = outDryCutMixMs,
            vocalState = vocalState,
            bassState = bassState,
            hasBassCarve = hasBassCarve,
        )
    }

    /** The plans chosen, with the evidence of how they were chosen (kept separate so a plan stays what was ranked). */
    internal data class Ranking(val plans: List<TransitionPlanV1>, val evidence: CandidateEvidence) {
        /** The player offers different moves. Scoring and re-planning retain their alternate arrangements. */
        fun withEvidence(): List<TransitionPlanV1> =
            plans.distinctBy { it.choreography?.technique?.signatureMove ?: it.recipeId }
                .map { it.copy(topScores = evidence.executable, candidateEvidence = evidence) }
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
            val distinct = entries.distinctBy { it.first.realizationFingerprint() }
            val bestFreshFit = distinct.filter { (plan, _) -> plan.choreography?.technique?.signatureMove !in recent }
                .maxOfOrNull { it.second.fit } ?: Double.NEGATIVE_INFINITY
            val eligible = distinct.filterNot { (plan, score) ->
                plan.choreography?.technique?.signatureMove in recent && score.fit - bestFreshFit <= VARIETY_SCORE_TOLERANCE
            }.ifEmpty { distinct }
            // Rank every musical realization, but offer one placement per technique before
            // spending the short executable shortlist on alternate placements of that move.
            val seen = mutableSetOf<String>()
            val (moves, alternatives) = eligible.partition { (plan, _) ->
                seen.add(plan.choreography?.technique?.signatureMove?.name ?: plan.recipeId)
            }
            return moves + alternatives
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
        requiredStemDecks = plan.requiredStems.map { it.deck }.toSet(),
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
                plan.realizationFingerprint()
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
        val phraseFit = when {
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
        val mixEvidence = evaluateMixClock(request, plan)
        val outVocalObserved = TrackSignalOps.maxVocalInWindow(out, activeStart, outEnd)
        val inVocalObserved = TrackSignalOps.maxVocalInWindow(incoming, plan.frozenEntryMs, inEnd)
        // Evaluate single-deck vocal exposure on the actual audible overlap (or +-2 bars across strike for cut drops),
        // keeping protected codas/vocal rides cleanly ahead of aggressive drops that cut through sung verses.
        val audStartMix = mixEvidence.firstAudibleOverlapMixMs?.takeIf { mixEvidence.audibleOverlapSec >= 2.0 }
        val audEndMix = mixEvidence.lastAudibleOverlapMixMs?.takeIf { mixEvidence.audibleOverlapSec >= 2.0 }
        val audOutVoc = if (audStartMix != null && audEndMix != null) {
            TrackSignalOps.maxVocalInWindow(out, plan.outgoingRhythmAt(audStartMix), plan.outgoingRhythmAt(audEndMix))
        } else {
            TrackSignalOps.maxVocalInWindow(out, (outStrike.toLong() - 2 * outBar).coerceAtLeast(plan.frozenExitMs),
                minOf(TrackSignalOps.safeOutEndMs(out), outStrike.toLong() + outBar))
        } ?: outVocalObserved
        val audInVoc = if (audStartMix != null && audEndMix != null) {
            TrackSignalOps.maxVocalInWindow(incoming, plan.incomingAt(audStartMix), plan.incomingAt(audEndMix))
        } else {
            TrackSignalOps.maxVocalInWindow(incoming, inStrike.toLong().coerceAtLeast(0L),
                minOf(TrackSignalOps.safeInEndMs(incoming), inStrike.toLong() + 2 * inBar))
        } ?: inVocalObserved
        val ridesVocal = plan.choreography?.requiresVocalStem == true &&
            (outVocalObserved ?: 0f) > .55f && inVocalObserved != null && inVocalObserved < .4f
        val mutesOutVocal = plan.choreography?.technique == DjTechnique.INSTRUMENTAL_BED &&
            plan.choreography.outgoingVocalMuteMs != null && !request.preferNoStemVariant &&
            plan.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS }
        val clearsVocalBed = mutesOutVocal && (outVocalObserved ?: 0f) > .45f
        val outCutSourceMs = plan.outgoingRhythmAt(mixEvidence.outDryCutMixMs)
        val outLyricCut = out.lyricSpans.any { outCutSourceMs in (it.startMs + 80L) until (it.endMs - 80L) } ||
            request.lyricsOut.any { outCutSourceMs in (it.startMs + 80L) until (it.endMs - 80L) }
        val singleVocalRisk = when {
            plan.choreography?.outgoingCodaEndMs != null -> audInVoc ?: 0f
            ridesVocal -> audInVoc ?: 0f
            mutesOutVocal -> TrackSignalOps.maxVocalInWindow(
                incoming,
                plan.frozenEntryMs,
                minOf(inEnd, plan.incomingAt(plan.choreography!!.outgoingVocalMuteMs!!.toDouble())),
            ) ?: 0f
            else -> maxOf(audOutVoc ?: 0f, audInVoc ?: 0f)
        }
        // Mix-clock audible vocal protection: instrumental pockets and protected codas score highest;
        // sequential call/response incurs zero dual-clash penalty; simultaneous lead-over-lead incurs a
        // steep continuous penalty; UNKNOWN evidence is never mapped to .25 neutral.
        val vocalProtection = when (mixEvidence.vocalState) {
            SignalEvidenceState.UNKNOWN -> {
                val unknownSpanCost = 0.15 * ((mixEvidence.audibleOverlapSec - 4.0) / 16.0).coerceIn(0.0, 1.0)
                (0.55 - unknownSpanCost).coerceIn(0.35, 0.55)
            }
            else -> {
                val singlePenalty = singleVocalRisk.coerceIn(0f, 1f) * 0.65
                val clashPenalty = (mixEvidence.dualVocalClashSec / 2.5).coerceIn(0.0, 1.0) * 0.55
                val lyricPenalty = if ((mixEvidence.audibleLyricClash || outLyricCut) && !ridesVocal && !mutesOutVocal) 0.20 else 0.0
                (1.0 - singlePenalty - clashPenalty - lyricPenalty).coerceIn(0.0, 1.0)
            }
        }
        val mixDualVocalClashCost = if (mixEvidence.dualVocalClashSec > 0.2) {
            ((mixEvidence.dualVocalClashSec - 0.2) / 2.5).coerceIn(0.0, 1.0) * 0.22
        } else 0.0
        val bassCollisionCost = when {
            mixEvidence.dualBassClashSec > 0.4 ->
                ((mixEvidence.dualBassClashSec - 0.4) / 3.0).coerceIn(0.0, 1.0) * 0.20
            mixEvidence.bassState == SignalEvidenceState.UNKNOWN &&
                !mixEvidence.hasBassCarve && mixEvidence.audibleOverlapSec > 4.0 ->
                0.04 * ((mixEvidence.audibleOverlapSec - 4.0) / 12.0).coerceIn(0.0, 1.0)
            else -> 0.0
        }

        val shiftedHarmony = keys?.takeIf { plan.outgoingPitchSemitones != 0 || plan.incomingPitchSemitones != 0 }?.let {
            it.outgoing.transpose(plan.outgoingPitchSemitones).compatibilityScore(it.incoming.transpose(plan.incomingPitchSemitones))
        }
        val harmony = shiftedHarmony ?: TrackSignalOps.localOverlapHarmony(out, incoming, plan.frozenExitMs, plan.frozenEntryMs,
            ((plan.overlapDurationMs / outBar).toInt()).coerceIn(1, 16), outBar, inBar)
            ?: CamelotKey.compatibilityScore(
                out.keyCamelot, incoming.keyCamelot, out.keyConfidence, incoming.keyConfidence,
            )
        // Measure energy continuity across the strike/arrival ([max(frozenExitMs, strike-2bar), strike]
        // vs [strike, strike+2bar]), while preserving full-window overlap continuity on fading codas so
        // strike-2bar never reaches backward into a loud pre-outro chorus.
        val overlapOutEnergy = TrackSignalOps.meanEnergyInWindow(
            out, activeStart, minOf(TrackSignalOps.safeOutEndMs(out), activeStart + 4 * outBar),
        )
        val overlapInEnergy = TrackSignalOps.meanEnergyInWindow(
            incoming, plan.frozenEntryMs, minOf(TrackSignalOps.safeInEndMs(incoming), plan.frozenEntryMs + 4 * inBar),
        )
        val overlapEnergy = if (overlapOutEnergy == null || overlapInEnergy == null) null
            else (1.0 - abs(overlapOutEnergy - overlapInEnergy)).coerceIn(0.0, 1.0)
        val outStrikeStart = (outStrike.toLong() - 2 * outBar).coerceAtLeast(plan.frozenExitMs)
        val outStrikeEnd = minOf(TrackSignalOps.safeOutEndMs(out), outStrike.toLong())
        val strikeOutEnergy = if (outStrikeEnd > outStrikeStart) {
            TrackSignalOps.meanEnergyInWindow(out, outStrikeStart, outStrikeEnd)
        } else null
        val inStrikeStart = inStrike.toLong().coerceAtLeast(0L)
        val inStrikeEnd = minOf(TrackSignalOps.safeInEndMs(incoming), inStrikeStart + 2 * inBar)
        val strikeInEnergy = if (inStrikeEnd > inStrikeStart) {
            TrackSignalOps.meanEnergyInWindow(incoming, inStrikeStart, inStrikeEnd)
        } else null
        val strikeEnergy = if (strikeOutEnergy == null || strikeInEnergy == null) null
            else (1.0 - abs(strikeOutEnergy - strikeInEnergy)).coerceIn(0.0, 1.0)
        val energyContinuity = when {
            plan.choreography?.outgoingCodaEndMs != null -> overlapEnergy ?: strikeEnergy ?: .5
            else -> strikeEnergy ?: overlapEnergy ?: .5
        }

        val clock = BlendTempoClock.from(plan)
        // A move that leaves both decks at native rate fits the tempo only when the tempos
        // (folded for half/double time) already agree; scoring it as a perfect fit regardless
        // let unmatched slams outrank beat-matched moves.
        val fold = TempoBridgePlanner.octaveFold(out.bpm, incoming.bpm)
        val nativeGap = if (out.bpm > 1 && incoming.bpm > 1) abs(incoming.bpm * fold / out.bpm - 1) else 0.0
        val activeStretch = if (clock != null) {
            val strikeSec = (plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0
            maxOf(abs(clock.rate(DeckTarget.OUT, strikeSec) - 1.0), abs(clock.rate(DeckTarget.IN, strikeSec) - 1.0))
        } else {
            val outRate = plan.choreography?.outgoingRate ?: 1.0
            val inRate = plan.choreography?.incomingRate ?: 1.0
            maxOf(abs(outRate - 1.0), abs(inRate - 1.0))
        }
        val stretch = maxOf(activeStretch, if (plan.choreography?.beatMatched == true) 0.0 else nativeGap)
        // Only the groove-carrying deck supplies a pulse during this overlap.
        // Normalize all moves on the same MIX_MAX_STRETCH scale so 12-16% continuous BlendTempoClock
        // glides (~7-8.5% per-deck strike stretch) remain cleanly ahead of unmatched native drops.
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
        val laterVocalEntry = (inVocalObserved ?: 0f) > .55f && !landsOnDrop &&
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
        val highMidHoleSec = report?.metrics?.get("highMidHoleSec") ?: 0.0
        // Penalize multi-second high-mid band ownership holes as ranking evidence (preventing hollow
        // melodySwap sweeps from gaming vocal clash), while keeping owner-approved briefStructuralRise protected.
        val highMidHoleCost = if (highMidHoleSec > 1.0 && plan.recipeParams["structuralBriefRise"] != 1.0) {
            ((highMidHoleSec - 1.0) / 4.0).coerceIn(0.0, 1.0) * 0.12
        } else 0.0
        val outBarSec = outBar / 1000.0
        val meterClashCost = if (TrackSignalOps.meterDisagreement(out, incoming) &&
            plan.choreography?.beatMatched == true && mixEvidence.audibleOverlapSec > outBarSec
        ) {
            (0.06 + 0.04 * ((mixEvidence.audibleOverlapSec / outBarSec - 1.0).coerceIn(0.0, 4.0))).coerceAtMost(0.22)
        } else 0.0
        val unwarpedPulseClashCost = if (mixEvidence.unwarpedPulseClashSec > 0.6) {
            ((mixEvidence.unwarpedPulseClashSec - 0.6) / 2.0).coerceAtMost(0.14)
        } else 0.0
        val fit = acoustic * .30 + phraseFit * .18 + vocalProtection * .20 + harmony * .12 +
            energyContinuity * .10 + tempoFit * .10 + songFit +
            0.0 - compactPenalty - entryCost - unearnedLift - openingCost -
            simulatedEnergyCost - harmonyCost - dualVocalCost - mixDualVocalClashCost -
            bassCollisionCost - highMidHoleCost - meterClashCost - unwarpedPulseClashCost +
            arrivalCredit + groove.continuity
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
            "mixDualVocalClashCost" to -mixDualVocalClashCost, "bassCollisionCost" to -bassCollisionCost,
            "highMidHoleCost" to -highMidHoleCost,
            "audibleOverlapSec" to mixEvidence.audibleOverlapSec, "dualVocalClashSec" to mixEvidence.dualVocalClashSec,
            "dualBassClashSec" to mixEvidence.dualBassClashSec,
            "vocalUnknown" to if (mixEvidence.vocalState == SignalEvidenceState.UNKNOWN) 1.0 else 0.0,
            "bassUnknown" to if (mixEvidence.bassState == SignalEvidenceState.UNKNOWN) 1.0 else 0.0,
            "highMidHoleSec" to highMidHoleSec,
            "lift" to (lift ?: Double.NaN), "liftCost" to -unearnedLift, "tilt" to tilt,
            "arrival" to arrivalCredit, "grooveContinuity" to groove.continuity,
            "musical" to (fit + tilt), "taste" to 0.0,
            "overlapBars" to plan.overlapDurationMs / outBar.toDouble()) +
            (if (meterClashCost > 0.0) mapOf("meterClashCost" to -meterClashCost) else emptyMap()) +
            (if (mixEvidence.unwarpedPulseClashSec > 0.0) mapOf("unwarpedPulseClashSec" to mixEvidence.unwarpedPulseClashSec) else emptyMap()) +
            (if (unwarpedPulseClashCost > 0.0) mapOf("unwarpedPulseClashCost" to -unwarpedPulseClashCost) else emptyMap()))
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
