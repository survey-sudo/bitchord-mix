package com.music.bitchord.djmix.core.planner.maestro

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.CandidateEvidence
import com.music.bitchord.djmix.core.contracts.CandidateScoreSummary
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.PersonalizationDecision
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.MIX_MAX_STRETCH
import com.music.bitchord.djmix.core.contracts.NativeSessionAdmissionDecision
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.energyFraction
import com.music.bitchord.djmix.core.learning.TasteShape
import com.music.bitchord.djmix.core.planner.sungSpans
import com.music.bitchord.djmix.core.planner.AcousticMixVerifier
import com.music.bitchord.djmix.core.planner.CraftPlanner
import com.music.bitchord.djmix.core.planner.CamelotKey
import com.music.bitchord.djmix.core.planner.ClubEnginePlanner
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
import kotlin.math.roundToLong
import kotlin.math.cos
import kotlin.math.log10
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

    private const val BAR_ALIGNED_LANDING_FIT = .72
    private const val MARRIED_AUDIBLE_SHARE = .5
    private const val LATER_EXIT_MARGIN = .05
    private const val CUT_PEAK_FIT = .50
    /** Clean married arrangements within this score margin yield to the longer blend. */
    private const val MARRIED_LENGTH_MARGIN = .02
    /** A shorter arrangement that keeps no more than this share of a clean long blend collapses it. */
    private const val LONG_BLEND_REPLACEMENT_FLOOR = .5
    private val PEAK_SECTIONS = setOf(SectionType.CHORUS, SectionType.POST_CHORUS, SectionType.HOOK, SectionType.DROP)

    /** Between a plain bar and a certain section start, as sure as the analysis is. 0 when nothing is marked there. */
    private fun markFit(track: TrackAnalysisV3, atMs: Long, toleranceMs: Long): Double {
        val confidence = TrackSignalOps.boundaryConfidence(track, atMs, toleranceMs)?.takeIf { it > 0f } ?: return 0.0
        return BAR_ALIGNED_LANDING_FIT + (1 - BAR_ALIGNED_LANDING_FIT) * (confidence / .65).coerceAtMost(1.0)
    }

    internal data class CandidateScore(val total: Double, val fit: Double, val parts: Map<String, Double> = emptyMap())

    private data class GrooveCredit(val sharedArrival: Boolean = false, val continuity: Double = 0.0)

    private data class MixClockEvidence(
        val audibleOverlapSec: Double,
        val audibleBeforeStrikeSec: Double,
        val firstAudibleOverlapMixMs: Double?,
        val lastAudibleOverlapMixMs: Double?,
        val dualVocalClashSec: Double,
        val dualBassClashSec: Double,
        val audibleLyricClash: Boolean,
        val outDryCutMixMs: Double,
        val vocalState: SignalEvidenceState,
        val bassState: SignalEvidenceState,
        val hasBassCarve: Boolean,
    )

    private fun evaluateMixClock(request: PlannerRequest, plan: TransitionPlanV1): MixClockEvidence {
        val out = request.outTrack
        val incoming = request.inTrack
        val move = plan.choreography
        val duration = plan.overlapDurationMs.toDouble().coerceAtLeast(1.0)
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble().coerceIn(0.0, duration)
        val curves = move?.takeIf { plan.recipeParams["clubEngine"] == 1.0 }
            ?.let { ClubEngineCurves(plan, it, hasFullGrooveStems(request, plan)) }
        val lanes = curves?.compiledLanes()
        val outLyrics = out.sungSpans(request.lyricsOut)
        val inLyrics = incoming.sungSpans(request.lyricsIn)
        val teaserStart = move?.incomingLoopStartMixSec?.times(1000)
        val teaserRelease = move?.incomingLoopReleaseMixSec?.times(1000)
        val hold = (plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000
        val stepMs = 200.0
        var audibleOverlapSec = 0.0
        var audibleBeforeStrikeSec = 0.0
        var firstAudibleOverlapMixMs: Double? = null
        var lastAudibleOverlapMixMs: Double? = null
        var dualVocalClashSec = 0.0
        var dualBassClashSec = 0.0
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
                // Integrate occupied time, not distance from the two earliest/latest samples.
                audibleBeforeStrikeSec += (minOf(startMs + spanMs, strike) - startMs)
                    .coerceIn(0.0, spanMs) / 1000.0
                val aAt = plan.outgoingRhythmAt(t)
                val bAt = plan.incomingAt(t)
                val keptVocal = move?.vocalFinishOffsetMs?.let { (1.0 - (t - it) / 450.0).coerceIn(0.0, 1.0) }
                val outMid = when {
                    move?.outgoingVocalMuteMs?.let { t >= it } == true -> 0.0
                    keptVocal != null && curves?.voicesApart == true && t >= (move?.vocalFinishOffsetMs ?: 0) -> keptVocal
                    keptVocal != null -> maxOf(outDry * (lanes?.outHighMidGain(tSec) ?: 1.0), keptVocal)
                    else -> outDry * (lanes?.outHighMidGain(tSec) ?: 1.0)
                }
                val drumOnly = plan.recipeParams["phraseDrumLead"] == 1.0 && t <= strike
                val inMid = if (teaserActive || drumOnly || t < (move?.incomingVocalDelayMs ?: 0)) 0.0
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
                val inSub = if (teaserActive || drumOnly) 0.0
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
            audibleOverlapSec = audibleOverlapSec, audibleBeforeStrikeSec = audibleBeforeStrikeSec,
            firstAudibleOverlapMixMs = firstAudibleOverlapMixMs,
            lastAudibleOverlapMixMs = lastAudibleOverlapMixMs,
            dualVocalClashSec = dualVocalClashSec,
            dualBassClashSec = dualBassClashSec,
            audibleLyricClash = audibleLyricClash,
            outDryCutMixMs = outDryCutMixMs,
            vocalState = vocalState,
            bassState = bassState,
            hasBassCarve = hasBassCarve,
        )
    }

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
        val recent = SessionPacer.recentTricks(request)
        val policy = SessionPacer.policyForEnergy(request.mixEnergy)
        val ranked = scored(request, candidates, trace, orderCraft = false)
        val readiness = request.stemReadiness
        val readyByPlan = if (readiness == null) emptyMap() else ranked.associate { (plan, _) ->
            plan to (!needsStems(plan) || readiness.ready(plan))
        }
        val readyExecutable = if (readiness == null) ranked else ranked.filter { (plan, _) ->
            val ok = readyByPlan.getValue(plan)
            if (!ok) trace?.reject(plan, "stems-not-ready")
            ok
        }
        // Repeat spacing for the stamped double drop: a recent DOUBLE_DROP holds a
        // stamped plan back when a non-stamped plan fits nearly as well. Removed
        // BEFORE craftOrder (removing it after ordering exposes the un-promoted
        // list instead of the long blend). Soft cooldown, not a ban: it still
        // plays when nothing else fits within tolerance.
        val executable = if (SessionPacer.doubleDropRecently(request)) {
            val bestNonStampedFit = readyExecutable
                .filter { it.first.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] != 1.0 }
                .maxOfOrNull { it.second.fit }
            if (bestNonStampedFit == null) readyExecutable else readyExecutable.filter { (plan, score) ->
                plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] != 1.0 ||
                    score.fit - bestNonStampedFit > policy.scoreTolerance
            }.ifEmpty { readyExecutable }
        } else readyExecutable
        val recentRecipes = SessionPacer.recentRecipes(request)
        fun afterVariety(entries: List<Pair<TransitionPlanV1, CandidateScore>>): List<Pair<TransitionPlanV1, CandidateScore>> {
            val distinct = entries.distinctBy { (plan, _) ->
                if (plan.recipeParams["naturalFadeOut"] == 1.0) "NATURAL_FADE_OUT"
                else plan.choreography?.craft?.move?.takeUnless { it == CraftMove.MARRIED }
                    ?: plan.choreography?.technique?.signatureMove ?: plan.recipeId
            }
            val bestFreshFit = distinct.filter { (plan, _) -> plan.choreography?.technique?.signatureMove !in recent }
                .maxOfOrNull { it.second.fit } ?: Double.NEGATIVE_INFINITY
            val afterTricks = distinct.filterNot { (plan, score) ->
                score.parts["defaultLongBlend"] != 1.0 && plan.recipeParams["naturalFadeOut"] != 1.0 &&
                    plan.choreography?.technique?.signatureMove in recent && score.fit - bestFreshFit <= policy.scoreTolerance
            }.ifEmpty { distinct }
            return avoidRecentRecipes(afterTricks, recentRecipes, request.mixEnergy)
        }
        val fadeStartMs = ClubEnginePlanner.naturalFade(request.outTrack)?.startMs
        val finalRanking = afterVariety(craftOrder(request, executable, fadeStartMs, trace))
        // Diagnostic only: a hook the variety filter then removes is named as such, not as a craft-order drop.
        if (trace != null && trace.hookDrop.rank.startsWith("kept") &&
            finalRanking.none { it.first.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP }) {
            trace.hookDrop.rank = "dropped:variety"
        }
        if (finalRanking.isEmpty()) return null
        val neutralWinnerId = finalRanking.first().first.planId
        val weights = request.tasteShape
        // Taste is applied to the whole executable pool, before the craft order and the variety filter, so a personal
        // ranking takes exactly the neutral path. Re-ranking the already filtered list instead threw the craft
        // promotions away (they are positions, not points) and hid the plain blend they replace: any non-zero
        // weight, however small, then dropped the married blend or the hook for whatever trick scored next.
        val personal = if (TasteShape.isNeutral(weights)) executable else executable.map { (plan, score) ->
            if (plan.isFloor) plan to score else {
                val delta = TasteShape.adjustment(weights, TasteShape.features(plan))
                val total = score.total * (1.0 + delta)
                plan to score.copy(total = total, parts = score.parts + mapOf(
                    "musical" to score.total, "taste" to (total - score.total)))
            }
        }
        val applied = personal.zip(executable).any { (adjusted, neutral) -> adjusted.second.total != neutral.second.total }
        // Taste settles which of the comparable mixes plays. It never lifts one over a fade-out or a sweep that policy
        // puts first, so the order between tiers is the one the neutral ranking gave.
        val ranking = if (applied) {
            val tiers = sweepTiers(request, executable, fadeStartMs)
            afterVariety(craftOrder(request, personal.withIndex().sortedWith(
                compareByDescending<IndexedValue<Pair<TransitionPlanV1, CandidateScore>>> { tiers[it.index] }
                    .thenByDescending { it.value.second.total }
                    .thenByDescending { it.value.first.overlapDurationMs }).map { it.value }, fadeStartMs, trace))
        } else finalRanking
        val kept = ranking.take(limit)
        if (kept.isEmpty()) return null
        fun summarise(entries: List<Pair<TransitionPlanV1, CandidateScore>>, ready: (TransitionPlanV1) -> Boolean?) = entries
            .distinctBy { it.first.choreography?.technique?.signatureMove ?: it.first.recipeId }
            .take(3).map { (plan, score) -> summary(plan, score, ready(plan)) }
        // What was assumed: the stem-enabled pool when one was set aside, else the pool that was ranked.
        val assumedRanked = counterfactual?.let { scored(it.request, it.candidates) } ?: ranked
        val assumedReady = counterfactual?.request?.stemReadiness ?: readiness
        val decision = if (applied) PersonalizationDecision(neutralWinnerId = neutralWinnerId, reason = "applied")
            else PersonalizationDecision(neutralWinnerId = kept.first().first.planId)
        return Ranking(kept.map { (plan, score) -> plan.copy(
            scoreParts = score.parts.filterValues { it.isFinite() } + ("fit" to score.fit),
            personalization = decision, tasteAdjustment = if (applied) (score.parts["taste"] ?: 0.0) else 0.0) }, CandidateEvidence(
            assumed = summarise(afterVariety(assumedRanked)) { plan -> assumedReady?.takeIf { needsStems(plan) }?.ready(plan) }
                .map { it.copy(personalization = decision.copy(reason = "disabled", scope = "assumed_non_executable")) },
            // The chosen move leads: this is the pool after the variety filter, not before it.
            executable = summarise(ranking) { plan -> readyByPlan[plan] }.map { it.copy(personalization = decision) },
            bestStemless = ranked.firstOrNull { !needsStems(it.first) }?.let { (plan, score) -> summary(plan, score, null) },
            stemReadiness = readinessLabel ?: if (readiness == null) "assumed" else "exact",
        ))
    }

    /**
     * Soft recipe-history filter on already admitted, best-first candidates. Playback
     * records completed recipe IDs, not gestures. An everyday blend doesn't spend a
     * trick slot, but a recipe without a confirmed sustained blend needn't monopolize
     * the queue when another executable recipe fits both songs almost as well.
     */
    internal fun avoidRecentRecipes(
        entries: List<Pair<TransitionPlanV1, CandidateScore>>,
        recentRecipes: Set<String>,
        mixEnergy: Int,
    ): List<Pair<TransitionPlanV1, CandidateScore>> {
        val tolerance = SessionPacer.policyForEnergy(mixEnergy).scoreTolerance * energyFraction(mixEnergy)
        if (recentRecipes.isEmpty() || tolerance <= 0.0) return entries
        // A craft move that earned the lead over the married blend repeats nothing just because it shares a recipe id
        // with every ordinary blend. Loop moves are recorded, and paced, under their own name (CraftPlanner.spaced).
        val leadingCraft = entries.firstOrNull()?.first?.choreography?.craft?.move?.takeUnless { it == CraftMove.MARRIED }
        if (leadingCraft != null && leadingCraft.name !in recentRecipes) return entries
        val (fresh, freshScore) = entries.firstOrNull { (plan, _) -> plan.recipeId !in recentRecipes } ?: return entries
        // The first fresh candidate could become the winner: require at least
        // a real bar on both sides, not a weak B cue or an emergency floor mix.
        if (fresh.isFloor || (freshScore.parts["phrase"] ?: 0.0) < BAR_ALIGNED_LANDING_FIT) return entries
        return entries.filterNot { (plan, score) ->
            plan.recipeId in recentRecipes && score.parts["defaultLongBlend"] != 1.0 &&
                plan.recipeParams["naturalFadeOut"] != 1.0 &&
                score.fit - freshScore.fit <= tolerance
        }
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
        trace: PlanTrace? = null, orderCraft: Boolean = true): List<Pair<TransitionPlanV1, CandidateScore>> {
        val keys = LayeringHarmony.forPair(request)
        val incomingArrivals = TrackSignalOps.musicalArrivals(request.inTrack)
        val outgoingBuildEnds = TrackSignalOps.effectiveBuilds(request.outTrack).map { it.endMs }
        val admitted = candidates.asSequence()
            // Also neutralize direct candidate injection, not only PlannerRequest weights.
            .map { if (it.tasteAdjustment == 0.0) it else it.copy(tasteAdjustment = 0.0) }
            .filter { plan ->
                val dropped = if (plan.recipeId in request.excludedRecipeIds) "excluded" else
                    if (plan.planId in request.excludedPlanIds) "failed-before" else
                    ForbiddenFxGuard.modeRefusal(plan.djLevel, plan.recipeId)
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
            .filterNot { plan ->
                // Defense in depth beside generation-time guarding: a payoff-gated drop
                // move with no real B drop at its frozen landing never reaches scoring.
                val unearned = plan.choreography?.technique in ForbiddenFxGuard.PAYOFF_GATED_TECHNIQUES &&
                    ForbiddenFxGuard.payoffScore(request.inTrack, plan.incomingStrikeMs().roundToLong()) <
                        ForbiddenFxGuard.REAL_DROP_MIN_SCORE
                if (unearned) trace?.reject(plan, "guard:forbidden_unearned_drop_move")
                unearned
            }
            .distinctBy { plan ->
                // Stem readiness is handled separately in candidatePool. A dry handover
                // and a drums-only lead are not the same executable mix at the same cue.
                listOf(plan.recipeId, plan.choreography, plan.frozenExitMs, plan.frozenEntryMs,
                    plan.overlapDurationMs, plan.requiredStems)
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
                val catastrophicSimulatedHole = plan.recipeParams["naturalFadeOut"] != 1.0 &&
                    report?.source == AcousticProbeSource.ENVELOPE_SIMULATION &&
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
        val fadeStartMs = ClubEnginePlanner.naturalFade(request.outTrack)?.startMs
        val scoredEntries = admitted.mapIndexed { index, plan ->
            plan to score(request, plan, keys, incomingArrivals, outgoingBuildEnds, groove[index] ?: GrooveCredit())
        }
        val tiers = sweepTiers(request, scoredEntries, fadeStartMs)
        val ranked = scoredEntries.withIndex().sortedWith(
            compareByDescending<IndexedValue<Pair<TransitionPlanV1, CandidateScore>>> { tiers[it.index] }
                .thenByDescending { it.value.second.total }
                .thenByDescending { it.value.first.overlapDurationMs }).map { it.value }
            .let { if (request.trueMoments) laterExitFirst(request.outTrack, it) else it }
        return if (orderCraft) craftOrder(request, ranked, fadeStartMs, trace) else ranked
    }

    /** The same move into the same landing, about as good from where a later part of A ends, lets more of A play. */
    private fun laterExitFirst(out: TrackAnalysisV3, ranked: List<Pair<TransitionPlanV1, CandidateScore>>): List<Pair<TransitionPlanV1, CandidateScore>> {
        val left = ranked.toMutableList()
        fun leavesAt(plan: TransitionPlanV1) = plan.recipeParams[MusicalEventAlignment.OUT_SOURCE_MS]
            ?: plan.outgoingRhythmAt((plan.swapDownbeatMs - plan.frozenExitMs).toDouble()).toDouble()
        return buildList {
            while (left.isNotEmpty()) {
                val (plan, score) = left.first()
                val pick = left.filter { (other, its) ->
                    other.choreography?.technique == plan.choreography?.technique &&
                        other.choreography?.craft?.move == plan.choreography?.craft?.move &&
                        abs(other.incomingStrikeMs() - plan.incomingStrikeMs()) <= 60 &&
                        its.total >= score.total - LATER_EXIT_MARGIN && (other === plan || leavesAt(other) > leavesAt(plan) + 60 &&
                            out.structure.sections.any { abs(it.startMs - leavesAt(other)) <= 60 }) &&
                        (its.parts["outgoingPhraseFit"] ?: 0.0) >= (score.parts["outgoingPhraseFit"] ?: 0.0)
                }.maxBy { leavesAt(it.first) }
                add(pick)
                left.remove(pick)
            }
        }
    }

    private val TransitionPlanV1.isMarried get() =
        choreography?.craft?.move == CraftMove.MARRIED && choreography.technique == DjTechnique.PHRASE_BLEND

    /** Compare the existing arrangements without the new floor in their score order.
     * Repeat after readiness filtering so an unavailable upgrade cannot displace the dry floor. */
    internal fun craftOrder(request: PlannerRequest, ranked: List<Pair<TransitionPlanV1, CandidateScore>>,
        fadeStartMs: Long?, trace: PlanTrace? = null): List<Pair<TransitionPlanV1, CandidateScore>> {
        val ordinary = ranked.filter { (plan, _) ->
            plan.choreography?.technique != DjTechnique.PHRASE_BLEND || plan.choreography.craft == null
        }
        val floors = ranked.filter { it.first.isMarried }
        val best = ordinary.firstOrNull()
        fun aligned(plan: TransitionPlanV1): Boolean {
            val lag = plan.acousticVerification?.metrics?.get("kickLagMs") ?: return false
            return abs(lag) <= if (plan.choreography?.outgoingLoopStartSec != null) 15.0 else 20.0
        }
        val cleanFloors = floors.filter { clean(it) && (fadeStartMs == null ||
            it.first.outgoingRhythmAt(it.first.overlapDurationMs.toDouble()) <= fadeStartMs ||
            best == null || best.first.outgoingRhythmAt(best.first.overlapDurationMs.toDouble()) > fadeStartMs) }
        val safe = cleanFloors.filter { aligned(it.first) }.let { preferLongerMarried(it, MARRIED_LENGTH_MARGIN) } +
            cleanFloors.filterNot { aligned(it.first) }.let { preferLongerMarried(it, MARRIED_LENGTH_MARGIN) }
        var hookDropCode: String? = null
        // First hook rejection from the upgrades gate below, captured as that gate evaluates; used only if no hook is kept.
        var firstHookRejection: String? = null
        val result: List<Pair<TransitionPlanV1, CandidateScore>> = if (safe.isEmpty()) {
            // No clean long blend to fall back on (both songs sing through it, say). That says nothing about
            // a hook, which is heard over A's loop: it stands on its own checks and must beat what would play.
            val hooks = ranked.filter { entry ->
                entry.first.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP &&
                    standsAlone(request, entry, best, fadeStartMs)
            }
            if (hooks.isEmpty()) hookDropCode = "no-safe-floor"
            hooks + ordinary + floors
        } else if (best != null && !outscoredShortSwap(best, safe.first()) &&
            !replaceable(best.first, best.second, safe.first().first)) {
            hookDropCode = "best-not-replaceable"
            ordinary + floors
        } else {
            val replacement = safe.first()
            val spaced = CraftPlanner.spaced(request)
            val tolerance = SessionPacer.policyForEnergy(request.mixEnergy).scoreTolerance
            // A verified arrival or prepared stem move within the existing variety margin
            // earns the slot above the blend. Compare fit before the floor's style bonus.
            val earned = if (best == null || !spaced || legacyLevelForEnergy(request.mixEnergy) != DjLevel.FESTIVAL)
                emptyList() else ordinary.filter { (plan, score) ->
                    val move = plan.choreography?.technique
                    move != null && move != DjTechnique.PHRASE_BLEND &&
                        !outscoredShortSwap(plan to score, replacement) &&
                        (score.parts["tilt"] ?: 0.0) > 0 &&
                        score.fit >= best.second.fit - tolerance &&
                        score.parts["inLandsOnBar"] == 1.0 && score.parts["simulatedEnergyCost"] == 0.0 &&
                        score.parts["dualVocalCost"] == 0.0 && score.parts["liftCost"] == 0.0 &&
                        score.parts["bassCollisionCost"] == 0.0 &&
                        (fadeStartMs == null || plan.outgoingRhythmAt(plan.overlapDurationMs.toDouble()) <= fadeStartMs)
                }
            // A craft move may collapse a clean long blend only when it is competitive with it.
            val cleanBest = best?.takeIf { isLongCleanBlend(it.first, it.second) }
            val scoreFloor = maxOf(replacement.second.total, best?.second?.total ?: Double.NEGATIVE_INFINITY)
            // The upgrades gate as one stepwise evaluation in its original conjunct order: null exactly
            // when the original predicate passes. Negated comparisons keep NaN semantics (a NaN total,
            // part or rhythm position rejects as before), and each conjunct still runs only after the
            // earlier ones pass, so the rhythm lookup keeps its short-circuit position.
            fun upgradeRejection(plan: TransitionPlanV1, score: CandidateScore): String? {
                val kind = plan.choreography?.craft?.move
                // A stamped true double drop (both landings verified by the guard) is an
                // earned peak like a hook build: it takes the same upgrade gate below.
                val stampedDD = plan.choreography?.technique?.signatureMove == DjTechnique.DOUBLE_DROP &&
                    plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0
                if ((kind == null && !stampedDD) || kind == CraftMove.MARRIED) return "not-upgrade"
                if (!(spaced || kind == CraftMove.CROSSING_FILTERS)) return "not-spaced"
                if (!(cleanBest == null || !collapsesLongBlend(plan, cleanBest.first) ||
                        score.total >= scoreFloor - tolerance)) return "collapse-long-blend"
                // The married floor is a long blend too. Crossing filters is itself a smooth blend with no
                // drop or loop to pay for a shorter overlap, so the same competitiveness test applies to it.
                // Counted in bars: tempo rounding puts an exact half a millisecond either side of the line.
                if (kind == CraftMove.CROSSING_FILTERS && marriedBars(plan) * 2 <= marriedBars(replacement.first) &&
                    !(score.total >= replacement.second.total - tolerance)) return "collapse-married-blend"
                if (!(score.parts["simulatedEnergyCost"] == 0.0)) return "energy-cost"
                if (!(score.parts["dualVocalCost"] == 0.0)) return "vocal-cost"
                if (!(score.parts["inLandsOnBar"] == 1.0)) return "not-on-bar"
                if (plan.requiredStems.isNotEmpty()) return "stems"
                if (!(fadeStartMs == null ||
                        plan.outgoingRhythmAt(plan.overlapDurationMs.toDouble()) <= fadeStartMs)) return "fade"
                return null
            }
            val upgrades = ranked.filter { (plan, score) ->
                val rejection = upgradeRejection(plan, score)
                if (rejection != null && trace != null && firstHookRejection == null &&
                    plan.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP) {
                    firstHookRejection = rejection
                }
                rejection == null
            }.sortedByDescending { (plan, score) -> score.total + craftBonus(plan) +
                // Hook-and-drop loop choice: phrase-isolated loops (decaying adlib phrases) beat
                // bars cut out of continuous singing. HOOK_BUILD_DROP only; totals gate nothing here.
                if (plan.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP)
                    0.30 * CraftPlanner.loopIsolation(request.outTrack,
                        ((plan.choreography?.outgoingLoopStartSec ?: 0.0) * 1000).toLong(),
                        ((plan.choreography?.outgoingLoopEndSec ?: 0.0) * 1000).toLong())
                else 0.0 }
            upgrades.sortedByDescending { aligned(it.first) } + earned + safe +
                ordinary.filter { it !in earned } + floors.filter { it !in safe }
        }
        if (trace != null && ranked.indexOfFirst {
                it.first.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP
            } >= 0) {
            val keptIndex = result.indexOfFirst {
                it.first.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP
            }
            trace.hookDrop.rank = if (keptIndex >= 0) "kept@$keptIndex"
                else "dropped:${hookDropCode ?: firstHookRejection ?: "filtered"}"
        }
        return result
    }

    /** Every check the craft upgrades above a married floor pass, and a better score than the best other move. */
    private fun standsAlone(request: PlannerRequest, entry: Pair<TransitionPlanV1, CandidateScore>,
        best: Pair<TransitionPlanV1, CandidateScore>?, fadeStartMs: Long?): Boolean {
        val (plan, score) = entry
        return CraftPlanner.spaced(request) && plan.requiredStems.isEmpty() &&
            score.parts["simulatedEnergyCost"] == 0.0 && score.parts["dualVocalCost"] == 0.0 &&
            score.parts["inLandsOnBar"] == 1.0 && (best == null || score.total > best.second.total) &&
            (fadeStartMs == null || plan.outgoingRhythmAt(plan.overlapDurationMs.toDouble()) <= fadeStartMs)
    }

    /**
     * A short swap (under two bars both audible) with a musical reason to stand: a verified
     * drop it lands on (payoff-gated techniques only reach scoring with one; arrival moves
     * earn the positive song credit by landing on the drop), a measured natural fade, a
     * hook build, or prepared stems. Used by the wide-tier relaxed-married second pass in
     * PairPlanner, which may only stand in for a swap with no such reason.
     */
    internal fun earnedShortSwap(plan: TransitionPlanV1, parts: Map<String, Double>): Boolean {
        if (plan.recipeParams["naturalFadeOut"] == 1.0) return true
        if (plan.requiredStems.isNotEmpty()) return true
        val move = plan.choreography ?: return false
        return move.craft?.move == CraftMove.HOOK_BUILD_DROP ||
            (move.technique in ForbiddenFxGuard.PAYOFF_GATED_TECHNIQUES &&
                (parts["payoffScore"] ?: 0.0) >= ForbiddenFxGuard.REAL_DROP_MIN_SCORE) ||
            (move.technique in ARRIVAL_MOVES && (parts["song"] ?: 0.0) > 0.0)
    }

    /**
     * A move that lets both songs sound together for under two bars, lands on nothing verified, and scores below
     * a clean married blend of the same pair. It keeps its slot whenever it scores as well or has earned it.
     */
    private fun outscoredShortSwap(entry: Pair<TransitionPlanV1, CandidateScore>,
        married: Pair<TransitionPlanV1, CandidateScore>): Boolean {
        val (plan, score) = entry
        val heardBars = score.parts["bothAudibleBars"] ?: return false
        return heardBars < 2.0 && score.total < married.second.total && !earnedShortSwap(plan, score.parts)
    }

    private fun craftBonus(plan: TransitionPlanV1): Double {
        if (plan.choreography?.technique?.signatureMove == DjTechnique.DOUBLE_DROP &&
            plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0) return .17
        return when (plan.choreography?.craft?.move) {
            CraftMove.HOOK_BUILD_DROP -> .17
            CraftMove.PHRASE_LOOP_CARRY -> .145
            else -> .125
        }
    }

    /** Clean married arrangements keep their alignment order, then prefer a longer blend when scores are close. */
    private fun preferLongerMarried(
        entries: List<Pair<TransitionPlanV1, CandidateScore>>, margin: Double,
    ): List<Pair<TransitionPlanV1, CandidateScore>> {
        if (entries.size <= 1) return entries
        val remaining = entries.toMutableList()
        val ordered = ArrayList<Pair<TransitionPlanV1, CandidateScore>>(remaining.size)
        while (remaining.isNotEmpty()) {
            val top = remaining.maxOf { it.second.total }
            val pick = remaining.filter { it.second.total >= top - margin }
                .maxWith(compareBy<Pair<TransitionPlanV1, CandidateScore>> { marriedBars(it.first) }
                    .thenBy { it.second.total })
            ordered += pick
            remaining.remove(pick)
        }
        return ordered
    }

    private fun marriedBars(plan: TransitionPlanV1): Int {
        val craft = plan.choreography?.craft ?: return 0
        return craft.teaseBars + craft.carryBars
    }

    /** B lands on its own grid, nothing clashes or drops out, and both are heard for at least half the blend. */
    private fun clean(entry: Pair<TransitionPlanV1, CandidateScore>): Boolean {
        val (plan, score) = entry
        val craft = plan.choreography?.craft ?: return false
        return score.parts["simulatedEnergyCost"] == 0.0 && score.parts["dualVocalCost"] == 0.0 &&
            score.parts["inLandsOnBar"] == 1.0 &&
            (score.parts["bothAudibleBars"] ?: 0.0) >= MARRIED_AUDIBLE_SHARE * (craft.teaseBars + craft.carryBars)
    }

    private fun replaceable(plan: TransitionPlanV1, score: CandidateScore,
        replacement: TransitionPlanV1? = null): Boolean {
        val move = plan.choreography ?: return false
        if (plan.recipeParams["naturalFadeOut"] == 1.0) return false
        val plainBlend = move.technique in setOf(DjTechnique.PHRASE_BLEND, DjTechnique.VELVET_BLEND, DjTechnique.LR4_BASS_SWAP) &&
            plan.requiredStems.isEmpty() && !move.technique.isStemDependentMove && move.incomingLoopStartSec == null
        // An ordinary blend that plays 8 bars on each side of a landing on a phrase of B is the blend a DJ would make.
        val sixteen = (score.parts["beforeBars"] ?: 0.0) >= 8.0 && (score.parts["afterBars"] ?: 0.0) >= 8.0 &&
            (score.parts["incomingLandingFit"] ?: 0.0) >= 1.0
        // A muffle-in exists to keep a second lead vocal from fighting the first. When the
        // clean married floor carries the vocal-clash mask, its curves already dip the
        // secondary vocal band that the mask was resolved for, so the muffle has nothing
        // left to protect that the floor does not: the floor is the universal blend and
        // the muffle must not shield itself from it.
        val muffleVsMaskedFloor = move.technique == DjTechnique.MUFFLE_FILTER_OPEN &&
            replacement?.choreography?.craft?.move == CraftMove.MARRIED &&
            replacement.choreography?.craft?.mask?.vocalClash == true
        val replaceable = move.longSweep || muffleVsMaskedFloor || plainBlend &&
            (score.parts["stitch"] == 1.0 || move.outgoingLoopStartSec != null || !sixteen)
        if (!replaceable) return false
        // A full-length clean blend is not given up for a shorter arrangement that collapses the overlap.
        if (replacement != null && isLongCleanBlend(plan, score) &&
            collapsesLongBlend(replacement, plan)) return false
        return true
    }

    private fun isLongCleanBlend(plan: TransitionPlanV1, score: CandidateScore): Boolean {
        val move = plan.choreography ?: return false
        val plainBlend = move.technique in setOf(DjTechnique.PHRASE_BLEND, DjTechnique.VELVET_BLEND, DjTechnique.LR4_BASS_SWAP) &&
            plan.requiredStems.isEmpty() && !move.technique.isStemDependentMove && move.incomingLoopStartSec == null
        return plainBlend && score.parts["defaultLongBlend"] == 1.0 && score.parts["stitch"] != 1.0
    }

    private fun collapsesLongBlend(plan: TransitionPlanV1, longBlend: TransitionPlanV1): Boolean =
        plan.overlapDurationMs <= longBlend.overlapDurationMs * LONG_BLEND_REPLACEMENT_FLOOR

    /**
     * A policy, not a score: when two songs can share a gradual speed change, no cut replaces it; and when they
     * cannot, a listener below festival energy gets the gentle handover before any drop, riser or echo.
     */
    private fun sweepTier(request: PlannerRequest, plan: TransitionPlanV1, score: CandidateScore, fadeStartMs: Long?): Int {
        val move = plan.choreography
        val beforeFade = fadeStartMs != null && score.parts["simulatedEnergyCost"] == 0.0 &&
            plan.outgoingRhythmAt(plan.overlapDurationMs.toDouble()) <= fadeStartMs
        return when {
            // A blend that lets A go before its fade begins never touches the fade. A long sweep stays first, and the
            // rest are weighed against the fade on their score.
            beforeFade && move?.longSweep == true && move.beatMatched -> 4
            beforeFade -> 3
            // A's own verified fade-out leads every blend that would have to filter or loop over it. The planner
            // only builds this plan for a fade that measured loudness proves, so every other pair is unchanged.
            // A naturally rising quiet B (naturalFadeInB == 0.0) dips in envelope simulation purely from B's own
            // intro dynamics; native PCM checks it against the source-aligned baseline.
            move?.technique == DjTechnique.PHRASE_BLEND && plan.recipeParams["naturalFadeOut"] == 1.0 &&
                (score.parts["simulatedEnergyCost"] == 0.0 || plan.recipeParams["naturalFadeInB"] == 0.0) -> 3
            move?.longSweep != true || score.parts["simulatedEnergyCost"] != 0.0 -> 0
            move.beatMatched -> 2
            legacyLevelForEnergy(request.mixEnergy) != DjLevel.FESTIVAL -> 1
            else -> 0
        }
    }

    /**
     * Per-candidate tiers aligned with [entries]: the [sweepTier] policy, except that a
     * legal gated echo (every S4 precondition at its own placement, Club+) scoring above
     * the best long sweep joins that sweep's tier, so its higher total wins — unless it
     * would collapse an actual clean long blend (at most half its overlap, dropping 8 s+), which keeps
     * the sweep's tier protection. Joining the rival tier leaves other moves untouched.
     */
    internal fun sweepTiers(request: PlannerRequest, entries: List<Pair<TransitionPlanV1, CandidateScore>>,
        fadeStartMs: Long?): List<Int> {
        val base = entries.map { (plan, score) -> sweepTier(request, plan, score, fadeStartMs) }
        val rivalIndex = entries.indices.filter { entries[it].first.choreography?.longSweep == true }
            .maxByOrNull { entries[it].second.total } ?: return base
        val rival = entries[rivalIndex]
        val rivalTier = base[rivalIndex]
        return entries.mapIndexed { index, (plan, score) ->
            val legalEcho = ForbiddenFxGuard.isEchoOut(plan.recipeId, plan.choreography?.technique) &&
                ForbiddenFxGuard.echoPlanRefusal(request, plan) == null
            // Collapse protection mirrors the strict regression definition against the
            // rival blend itself: at most half its overlap, dropping at least 8 s. The
            // rival counts as a clean long blend on its default-long-blend evidence
            // alone (stitch counts audible bars under a long sweep clock, not cleanness).
            val collapsesRival = rival.second.parts["defaultLongBlend"] == 1.0 &&
                collapsesLongBlend(plan, rival.first) &&
                rival.first.overlapDurationMs - plan.overlapDurationMs >= 8_000L
            if (legalEcho && score.total > rival.second.total && !collapsesRival)
                maxOf(base[index], rivalTier)
            else base[index]
        }
    }

    internal fun TransitionPlanV1.incomingStrikeMs(): Double = recipeParams[MusicalEventAlignment.IN_SOURCE_MS]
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
        // A stamped double drop lands on the stored payoff by construction; the musical
        // arrival resolver can shift that by a bar (s02: 44094 stored, 45192 resolved),
        // which must not cost it the drop credit. The guard re-verifies the landing.
        val landsOnDrop = incomingArrivals.any { abs(it - inStrike) <= 40 } ||
            plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0
        // Stamped true double drop: both landings are verified stored drops by construction
        // (guard re-verifies), so its cue is payoff-derived, not a deep-skip opening gamble.
        val trueDD = plan.choreography?.technique?.signatureMove == DjTechnique.DOUBLE_DROP &&
            plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0
        val resolvesBuild = outgoingBuildEnds.any { abs(TrackSignalOps.musicalArrivalAt(out, it) - outStrike) <= 40 }
        val strikePhrase = out.structure.phrases.any { it.confidence >= .65f && abs(it.timeMs - outStrike) <= 40 }
        val strikeBar = out.downbeatsMs.any { abs(it - outStrike) <= 40 }
        // A handover inside A's chorus cuts it short. Halfway, after a whole eight bars, is where choruses repeat.
        val naturalFade = plan.recipeParams["naturalFadeOut"] == 1.0
        val cutsPeak = !naturalFade && out.structure.sections.any { it.type in PEAK_SECTIONS && it.confidence >= .5f &&
            outStrike > it.startMs + 1.5 * outBar && outStrike < it.endMs - 1.5 * outBar &&
            abs((outStrike - it.startMs) / outBar - 8 * ((outStrike - it.startMs) / outBar / 8).roundToLong()) > .25 }
        val outgoingMarkFit = maxOf(markFit(out, outStrike.roundToLong(), phraseTolerance), when {
            // The bridge is placed at a verified ending and an incoming downbeat, not at a guessed exit bar.
            plan.choreography?.sparseBridgeDeck != null -> 1.0
            // A is never cut: its own recorded ending is the handover.
            naturalFade -> 1.0
            landsOnDrop && resolvesBuild -> 1.0
            strikePhrase && landsOnDrop -> 1.0
            strikeBar && landsOnDrop -> .85
            out.structure.phrases.any { it.confidence >= .65f && abs(it.timeMs - activeStart) <= phraseTolerance } -> 1.0
            out.downbeatsMs.any { abs(it - activeStart) <= phraseTolerance } -> BAR_ALIGNED_LANDING_FIT
            else -> .30
        })
        val outgoingPhraseFit = if (cutsPeak && plan.choreography?.sparseBridgeDeck == null && !landsOnDrop)
            minOf(outgoingMarkFit, CUT_PEAK_FIT) else outgoingMarkFit

        // A good exit is not proof that B takes over at a phrase. Evaluate B on its
        // source clock at the actual strike, not frozenEntryMs or an envelope start.
        val landingTol = (TrackSignalOps.beatDurationMs(incoming) / 3).coerceAtLeast(40L)
        val lastSection = incoming.structure.sections.lastOrNull {
            it.confidence >= .65f && inStrike >= it.startMs && inStrike < it.endMs
        }
        val closing = lastSection?.type in setOf(SectionType.OUTRO, SectionType.FADE_OUT, SectionType.SILENCE)
        val incomingLandingFit = when {
            closing -> .30
            landsOnDrop -> 1.0
            incoming.structure.phrases.any { it.confidence >= .65f && abs(it.timeMs - inStrike) <= landingTol } -> 1.0
            incoming.structure.sections.any { it.confidence >= .65f && abs(it.startMs - inStrike) <= landingTol &&
                it.type !in setOf(SectionType.OUTRO, SectionType.FADE_OUT, SectionType.SILENCE) } -> 1.0
            incoming.gridConfidence >= .65f && incoming.downbeatsMs.any { abs(it - inStrike) <= landingTol } ->
                maxOf(BAR_ALIGNED_LANDING_FIT, markFit(incoming, inStrike.roundToLong(), landingTol))
            else -> .45 // unknown is not proof of a clash, nor an established phrase landing
        }
        val phraseFit = minOf(outgoingPhraseFit, incomingLandingFit)

        val outEnd = minOf(TrackSignalOps.safeOutEndMs(out), plan.frozenExitMs + plan.overlapDurationMs)
        val inEnd = minOf(TrackSignalOps.safeInEndMs(incoming), plan.frozenEntryMs + plan.overlapDurationMs)
        val mixEvidence = evaluateMixClock(request, plan)
        val mixBarSec = plan.barDurationMs.coerceAtLeast(1L) / 1000.0
        val audibleBars = mixEvidence.audibleOverlapSec / mixBarSec
        val modeledBlendBars = plan.recipeParams["overlapBars"] ?: 0.0
        val longBlend = plan.choreography?.let {
            it.technique == DjTechnique.PHRASE_BLEND && it.beatMatched && !it.nativeDrop
        } == true && modeledBlendBars >= 8.0
        // The solo approach is not a blend. Reward simultaneous audibility on both sides of
        // the handoff, not the planned length or effect name. Don't reward competing leads.
        val beforeBars = mixEvidence.audibleBeforeStrikeSec / mixBarSec
        val afterBars = (mixEvidence.audibleOverlapSec - mixEvidence.audibleBeforeStrikeSec) / mixBarSec
        // No observations is not positive evidence of a clean multi-phrase overlay.
        // Keep unknowns eligible but never boost them as confirmed clash-free blends.
        val clashFree = mixEvidence.vocalState != SignalEvidenceState.UNKNOWN &&
            mixEvidence.bassState != SignalEvidenceState.UNKNOWN && !mixEvidence.audibleLyricClash &&
            mixEvidence.dualVocalClashSec <= .2 && mixEvidence.dualBassClashSec <= .4
        // One blend credit, earned only when B takes over on its own grid (a bar or phrase start).
        val landsOnBGrid = incomingLandingFit >= BAR_ALIGNED_LANDING_FIT
        // The long sweep is the everyday blend for a wide tempo gap: its crossover keeps voices and basses apart.
        val longSweep = plan.choreography?.longSweep == true
        val married = plan.isMarried
        val defaultLongBlend = longSweep || married || longBlend && clashFree && landsOnBGrid && audibleBars >= 8.0 &&
            minOf(beforeBars, afterBars) >= 3.0 && modeledBlendBars >= 15.5 ||
            trueDD && clashFree && landsOnBGrid && audibleBars >= 8.0 &&
            minOf(beforeBars, afterBars) >= 3.0 && modeledBlendBars >= 15.5
        val sustainedBlendCredit = if ((longBlend || trueDD) && clashFree && landsOnBGrid && minOf(beforeBars, afterBars) >= 2.0) {
            if (defaultLongBlend) .15 + .03 * ((audibleBars - 8) / 8).coerceIn(0.0, 1.0)
            else .04 * (audibleBars / 8).coerceIn(0.0, 1.0)
        } else 0.0
        // Scale short collisions to a common audition window; long sustained collisions
        // still saturate the safety cost. Preserve raw seconds in the scorecard.
        val comparableClashScale = if (longBlend) (8.0 / audibleBars.coerceAtLeast(8.0)) else 1.0
        val mixedVocalClash = mixEvidence.dualVocalClashSec * comparableClashScale
        val mixedBassClash = mixEvidence.dualBassClashSec * comparableClashScale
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
                val clashPenalty = (mixedVocalClash / 2.5).coerceIn(0.0, 1.0) * 0.55
                val lyricPenalty = if ((mixEvidence.audibleLyricClash || outLyricCut) && !ridesVocal && !mutesOutVocal) 0.20 else 0.0
                (1.0 - singlePenalty - clashPenalty - lyricPenalty).coerceIn(0.0, 1.0)
            }
        }
        val mixDualVocalClashCost = if (mixedVocalClash > 0.2) {
            ((mixedVocalClash - 0.2) / 2.5).coerceIn(0.0, 1.0) * 0.22
        } else 0.0
        val bassCollisionCost = when {
            mixedBassClash > 0.4 ->
                ((mixedBassClash - 0.4) / 3.0).coerceIn(0.0, 1.0) * 0.20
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
            // The label alone is not a musical signal. Reward the actual observed joint
            // groove/phrase; don't double-promote a dry key-clash blend or a missing scan.
            move == DjTechnique.PHRASE_BLEND &&
                (groove.continuity > 0.0 ||
                 (sustainedBlendCredit > 0.0 && incomingLandingFit >= BAR_ALIGNED_LANDING_FIT && harmony >= .5)) -> .04
            else -> 0.0
        }
        // Stamped double drops: the envelope simulation reads the designed fade
        // (chop, air, ride) as an energy hole and its quality score cliffs to
        // 0/.5. That designed shape must not count against the plan in ranking;
        // any other hard defect still applies in full.
        val stampedEnvelopeHoleOnly = trueDD && plan.acousticVerification?.let { r ->
            r.source == AcousticProbeSource.ENVELOPE_SIMULATION &&
                r.hardDefects.all { it == AcousticHardDefect.ENERGY_HOLE }
        } == true
        val acoustic = maxOf(plan.acousticVerification?.qualityScore ?: .5,
            if (stampedEnvelopeHoleOnly) .5 else 0.0)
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
        // A stamped true double drop dips by design (scheduled chop, half-beat air,
        // outgoing ride); the envelope simulation reads that shape as an energy hole
        // while the native probe passes it, so the flat sim cost does not apply.
        val simulatedEnergyCost = if (!trueDD && report?.source == AcousticProbeSource.ENVELOPE_SIMULATION &&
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
        val openingCost = if (trueDD) 0.0 else
            (if (softEntry) TrackSignalOps.entryPreferencePenalty(incoming, plan.frozenEntryMs, landsOnDrop) else 0.0) +
            openingVocalRisk
        // Keep A's actual build resolution in phrase/song fit. Only the additional credit
        // for B's already-preserved landmark is redundant; a separate clean cue still counts.
        val distinctCleanCue = cleanSectionArrival && abs(plan.frozenEntryMs - inStrike) > 40
        val arrivalCredit = if (distinctCleanCue || !groove.sharedArrival &&
            (cleanSectionArrival || landsOnDrop && resolvesBuild)) .04 else 0.0
        // The payoff of a long blend is B lifting as it takes over. The entry credit above only sees where
        // B starts, so a blend that lands on B's arrival out of a quiet intro earned nothing for it.
        val landingLiftDb = if (move == DjTechnique.PHRASE_BLEND && choreography?.beatMatched == true &&
            incomingLandingFit >= BAR_ALIGNED_LANDING_FIT && (strikeOutEnergy ?: 0.0) >= .50) {
            val before = meanLufs(incoming, inStrikeStart - 4 * inBar, inStrikeStart)
            val after = meanLufs(incoming, inStrikeStart, inStrikeStart + 4 * inBar)
            if (before != null && after != null && after >= incoming.loudSectionP90Lufs - 8f) after - before else 0.0
        } else 0.0
        val landingCredit = .06 * ((landingLiftDb - 2.0) / 4.0).coerceIn(0.0, 1.0)
        val highMidHoleSec = report?.metrics?.get("highMidHoleSec") ?: 0.0
        // Penalize multi-second high-mid band ownership holes as ranking evidence (preventing hollow
        // melodySwap sweeps from gaming vocal clash), while keeping owner-approved briefStructuralRise protected.
        val highMidHoleCost = if (highMidHoleSec > 1.0 && plan.recipeParams["structuralBriefRise"] != 1.0) {
            ((highMidHoleSec - 1.0) / 4.0).coerceIn(0.0, 1.0) * 0.12
        } else 0.0
        val fit = acoustic * .30 + phraseFit * .18 + vocalProtection * .20 + harmony * .12 +
            energyContinuity * .10 + tempoFit * .10 + songFit +
            0.0 - compactPenalty - entryCost - unearnedLift - openingCost -
            simulatedEnergyCost - harmonyCost - dualVocalCost - mixDualVocalClashCost -
            bassCollisionCost - highMidHoleCost + arrivalCredit + landingCredit + groove.continuity + sustainedBlendCredit
        val otherPeakEvidence = (move == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE) ||
            (move == DjTechnique.LOOP_ROLL_DROP_SLAM && choreography.nativeDrop) ||
            ((move?.isStemDependentMove == true || move == DjTechnique.GROOVE_TRADE) && plan.requiredStems.isNotEmpty())
        val tilt = styleTilt(request.mixEnergy, move, landsOnDrop || otherPeakEvidence).let {
            val unconfirmedClashBlend = move == DjTechnique.PHRASE_BLEND && !clashFree &&
                plan.requiredStems.isEmpty() && out.keyConfidence >= .65f && incoming.keyConfidence >= .65f &&
                harmony < .5
            if ((groove.sharedArrival && !otherPeakEvidence) || unconfirmedClashBlend) it.coerceAtMost(0.0) else it
        }
        // Payoff-gated drop moves are scored on the drop they actually land on: the
        // verified B payoff at the frozen strike (±80 ms) scales the whole total.
        // Unearned candidates never reach here (generation guard + scored filter).
        val payoffGated = move in ForbiddenFxGuard.PAYOFF_GATED_TECHNIQUES
        val payoffScore = if (payoffGated)
            ForbiddenFxGuard.payoffScore(incoming, inStrike.roundToLong()).toDouble() else 1.0
        val total = (fit + tilt) * payoffScore
        return CandidateScore(total = total, fit = fit, parts = mapOf(
            "acoustic" to acoustic, "phrase" to phraseFit,
            "outgoingPhraseFit" to outgoingPhraseFit, "incomingLandingFit" to incomingLandingFit, "vocal" to vocalProtection, "harmony" to harmony,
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
            "arrival" to arrivalCredit, "landingLift" to landingCredit, "grooveContinuity" to groove.continuity,
            "defaultLongBlend" to if (defaultLongBlend) 1.0 else 0.0,
            "sustainedBlendCredit" to sustainedBlendCredit, "bothAudibleBars" to audibleBars,
            "stitch" to if (audibleBars < 8.0) 1.0 else 0.0, "beforeBars" to beforeBars, "afterBars" to afterBars,
            "inLandsOnBar" to if (landsOnBGrid) 1.0 else 0.0,
            "musical" to total, "taste" to 0.0,
            "overlapBars" to plan.overlapDurationMs / outBar.toDouble()) +
            (if (payoffGated) mapOf("payoffScore" to payoffScore) else emptyMap()))
    }

    private fun meanLufs(track: TrackAnalysisV3, fromMs: Long, toMs: Long): Double? {
        val curve = track.shortTermLufsCurve
        if (curve.isEmpty() || track.durationMs <= 0L || toMs <= fromMs) return null
        val from = (maxOf(0L, fromMs) * curve.size / track.durationMs).toInt()
        val until = (minOf(track.durationMs, toMs) * curve.size / track.durationMs).toInt().coerceAtMost(curve.size)
        return if (until > from) curve.subList(from, until).filter { it.isFinite() }.takeIf { it.isNotEmpty() }?.average() else null
    }

    internal fun styleTilt(energy: Int, move: DjTechnique?, earnedPeak: Boolean): Double {
        val setting = energyFraction(energy)
        val bias = .055 * (2 * setting - 1)
        return when (move) {
            // The long blend is the floor every pair gets; energy makes peak moves bolder, it never
            // turns the floor into a penalty, and a second blend in a row is not a repeat trick
            // (recipe rotation handles variety). Fork A's slope: at Festival an earned peak still wins.
            DjTechnique.PHRASE_BLEND -> .055 - .035 * setting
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
