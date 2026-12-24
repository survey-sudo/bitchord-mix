package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionPortfolio
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TempoKnot
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlin.math.floor
import kotlin.math.ceil
import kotlin.math.abs
import kotlin.math.roundToLong
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker

/** Qualifies and ranks one musical move pool for every energy setting. */
object PairPlanner {
    internal fun tasteAdjustment(request: PlannerRequest, recipeId: String): Double =
        0.0 // R8: historical technique weights have no trusted production provenance.

    /**
     * Total planning function: every path returns exactly one [MixVerdict] tier and no
     * null, empty plan, or exception escapes. [thermalDeferred] carries the hardware
     * thermal gate's verdict through the same closed type.
     */
    fun plan(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry> = BuiltInRecipeCatalog.entries,
        thermalDeferred: Boolean = false,
    ): MixVerdict {
        if (thermalDeferred) return MixVerdict.ThermalDeferred(detail = "thermal_deferred")
        val portfolio = runCatching { planPortfolio(request, catalog, maxCandidates = 1) }
            .getOrElse { error ->
                return MixVerdict.AbstainGapless(
                    RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                    "planner_error:${error.javaClass.simpleName}:${error.message.orEmpty().take(120)}",
                )
            }
        val winner = portfolio.winner ?: return MixVerdict.AbstainGapless(
            portfolio.refusalReason ?: RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
            portfolio.refusalDetail ?: "No verified choreography",
        )
        return if (winner.isFloor) MixVerdict.Floor(winner) else MixVerdict.Planned(winner)
    }

    fun planPortfolio(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry> = BuiltInRecipeCatalog.entries,
        maxCandidates: Int = 3,
    ): TransitionPortfolio = planPortfolioWithTrace(request, catalog, maxCandidates).first

    fun planPortfolioWithTrace(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry> = BuiltInRecipeCatalog.entries,
        maxCandidates: Int = 3,
    ): Pair<TransitionPortfolio, String> {
        val limit = maxCandidates.coerceIn(0, 3)
        if (limit == 0) return TransitionPortfolio(emptyList()) to ""
        val trace = PlanTrace()
        val pool = ClubEnginePlanner.candidatePool(request, catalog, trace)
        val ranked = MaestroJointRanker.rankWithEvidence(pool.request, pool.candidates, limit, trace,
            pool.counterfactual, pool.readinessLabel)?.withEvidence().orEmpty()
        // Second pass, only for the abrupt wide-tempo swap: strict beat evidence runs first
        // and is unchanged for every other pair. When it yields no MARRIED candidate at all
        // and the winner is an unearned sub-two-bar swap at a wide tempo gap, one relaxed
        // married search may stand in for that swap. A gentle phrase sweep is already a
        // musical blend, so the relaxed candidate must beat it on normal total including
        // opening cost; an abrupt winner is still replaced so the reported cut stays fixed.
        // Ordinary pairs pay only the trigger checks (one gap computation and a parts
        // lookup); the extra generation runs only on trigger pairs.
        val winner = ranked.firstOrNull()
        val standIn = winner?.let { chosen ->
            relaxedMarriedStandIn(pool.request, catalog, pool.candidates, chosen, chosen.scoreParts)
                ?.let { poolStandIn ->
                    MaestroJointRanker.rankWithEvidence(pool.request, poolStandIn, 1, trace)
                        ?.withEvidence()?.firstOrNull()
                        ?.takeIf { replacement ->
                            prefersStandIn(chosen, chosen.scoreParts["musical"] ?: Double.POSITIVE_INFINITY,
                                replacement.scoreParts["musical"] ?: Double.NEGATIVE_INFINITY)
                        }
                }
        }
        val candidates = if (standIn != null && winner != null) {
            (listOf(standIn) + ranked.filter { it.planId != winner.planId }).take(limit)
        } else ranked
        val detail = trace.detail(request)
        val portfolio = if (candidates.isNotEmpty()) TransitionPortfolio(candidates)
        else pool.generated.copy(candidates = emptyList(), refusalDetail = pool.generated.refusalDetail ?: detail)
        return portfolio to detail
    }

    /**
     * Relaxed-evidence MARRIED candidates to stand in for an unearned short swap, or null
     * when no stand-in applies. All of: wide tempo tier (folded log gap in (0.16, 0.287]);
     * the strict-evidence pool contains no MARRIED candidate at all; the current winner is
     * heard together with the other song for under two bars and has no earned reason
     * (verified drop, natural fade, hook build, prepared stems). A stand-in therefore can
     * never displace a blend of two or more heard bars. Shared by PlanSurvey so host
     * surveys report the same winner the app would play.
     */
    internal fun relaxedMarriedStandIn(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry>,
        strictCandidates: List<TransitionPlanV1>,
        winner: TransitionPlanV1,
        winnerParts: Map<String, Double>,
    ): List<TransitionPlanV1>? {
        val gap = MarriedTiming.gap(request.outTrack.bpm, request.inTrack.bpm) ?: return null
        if (gap <= MarriedTiming.STANDARD_GAP) return null
        if ((winnerParts["bothAudibleBars"] ?: 0.0) >= 2.0) return null
        if (MaestroJointRanker.earnedShortSwap(winner, winnerParts)) return null
        if (strictCandidates.any { it.choreography?.craft?.move == CraftMove.MARRIED }) return null
        val relaxed = ClubEnginePlanner.generateCandidates(request, catalog, relaxedMarried = true)
            .candidates.filter { it.choreography?.craft?.move == CraftMove.MARRIED }
        return relaxed.takeIf { it.isNotEmpty() }
    }

    /**
     * A gentle phrase sweep is already a continuous blend the listener can follow; only a
     * relaxed married candidate with a better ordinary score may take its place. Any other
     * unearned short wide swap is replaced outright. Scores include opening cost already.
     */
    internal fun prefersStandIn(winner: TransitionPlanV1, winnerTotal: Double, replacementTotal: Double): Boolean {
        val gentleSweep = winner.choreography?.let {
            it.technique == DjTechnique.PHRASE_BLEND && it.longSweep
        } == true
        return !gentleSweep || replacementTotal > winnerTotal
    }

    /** A dry Club-engine floor at the already chosen musical moment. Never reranks the refused move. */
    fun planFloor(request: PlannerRequest, anchor: TransitionPlanV1): MixOutcome<TransitionPlanV1> {
        val out = request.outTrack
        val incoming = request.inTrack
        if (out.analysisLevel == AnalysisLevel.NONE || incoming.analysisLevel == AnalysisLevel.NONE) {
            return MixOutcome.Refused(RefusalReason.WAITING_ON_ANALYSIS)
        }
        if (!out.isUsable || !incoming.isUsable) {
            return MixOutcome.Refused(RefusalReason.LOW_GRID_CONFIDENCE, "no_usable_beat_grid")
        }
        if (anchor.outTrackId != out.trackId || anchor.inTrackId != incoming.trackId) {
            return MixOutcome.Refused(RefusalReason.QUEUE_CHANGED, "floor_pair_mismatch")
        }
        fun allowed(technique: DjTechnique): Boolean = BuiltInRecipeCatalog.byId(technique.trueDjRecipeId)?.let {
            it.enabled && it.id !in request.excludedRecipeIds
        } == true
        val shared = TempoBridgePlanner.sharedGlide(out.bpm, incoming.bpm, minOf(out.gridConfidence, incoming.gridConfidence))
        val technique = when {
            shared != null && allowed(DjTechnique.PHRASE_BLEND) -> DjTechnique.PHRASE_BLEND
            allowed(DjTechnique.CLEAN_PHRASE_HANDOVER) -> DjTechnique.CLEAN_PHRASE_HANDOVER
            else -> return MixOutcome.Refused(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "floor_recipes_excluded")
        }
        val glide = shared.takeIf { technique == DjTechnique.PHRASE_BLEND }
        val outRate = glide?.let { it.outgoingRate / it.incomingRate } ?: 1.0
        val inRate = 1.0 / outRate
        val outMeanRate = (1.0 + outRate) / 2.0
        val inMeanRate = (1.0 + inRate) / 2.0
        val bar = 240_000.0 / out.bpm / outMeanRate
        val outEnd = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550
        val inEnd = minOf(TrackSignalOps.safeInEndMs(incoming), request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550
        val outRunway = (outEnd - anchor.frozenExitMs).toDouble()
        val inRunway = (inEnd - anchor.frozenEntryMs).toDouble()
        val trim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val move = Vc108Choreography(
            technique = technique,
            outgoingRate = outRate, incomingRate = inRate,
            tempoGlide = glide?.copy(overlapBpm = out.bpm * outMeanRate, outgoingRate = outRate,
                incomingRate = inRate, approachSeconds = 0.0, settleSeconds = 0.0),
            beatMatched = glide != null, bassSwap = glide != null, deckBAutoTrimDb = trim,
        )
        val settle = move.trimRecoverySeconds(60.0 / incoming.bpm) * 1000.0
        val available = minOf(outRunway / outMeanRate,
            (inRunway - settle) / inMeanRate, anchor.overlapDurationMs.toDouble().coerceAtLeast(bar))
        val maxBars = if (glide != null) 16 else 1
        val bars = listOf(16, 8, 4, 2, 1).firstOrNull { it <= maxBars && it * bar <= available } ?: 0
        if (bars < 1 || anchor.frozenExitMs < request.positionMs ||
            anchor.frozenExitMs < (request.outDecodeRangeMs?.startMs ?: 0L) ||
            anchor.frozenEntryMs < (request.inDecodeRangeMs?.startMs ?: 0L)) {
            return MixOutcome.Refused(RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT, "floor_source_runway_unavailable")
        }
        val active = bars * bar
        val release = active.roundToLong()
        val tempoClock = glide?.let { BlendTempoClock(0.0, release / 1000.0, outRate, inRate) }
        val nominalStrike = release / 2.0
        val strike = if (tempoClock == null) nominalStrike.roundToLong() else {
            val sourceBar = maxOf(240_000.0 / out.bpm, 240_000.0 / incoming.bpm * outRate)
            val source = floor(tempoClock.advance(DeckTarget.OUT, nominalStrike / 1000.0) * 1000 / sourceBar) * sourceBar
            if (source > 0.0) (tempoClock.mixTimeAtAdvance(DeckTarget.OUT, source / 1000.0) * 1000).roundToLong()
                .coerceIn(1L, release - 1L) else nominalStrike.roundToLong()
        }
        val recipe = BuiltInRecipeCatalog.byId(move.technique.trueDjRecipeId)
            ?: return MixOutcome.Refused(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "floor_recipe_missing")
        val plan = anchor.copy(
            planId = "floor-${request.generation}-${anchor.frozenExitMs}-${anchor.frozenEntryMs}",
            generation = request.generation, geometry = TransitionGeometry.STRAIGHT,
            recipeId = recipe.id, recipeName = "Floor ${move.technique.displayName}", recipeDescription = recipe.description,
            lastPhraseDownbeatMs = null,
            swapDownbeatMs = anchor.frozenExitMs + strike, overlapDurationMs = release, barDurationMs = bar.roundToLong(),
            tempoKnots = listOf(TempoKnot(0, anchor.frozenExitMs, out.bpm),
                TempoKnot(release, anchor.frozenExitMs + (release * outMeanRate).roundToLong(), out.bpm * outRate)),
            recipeParams = mapOf("clubEngine" to 1.0, "overlapBars" to bars.toDouble(),
                "incomingHoldSec" to 0.0, "incomingBeatSec" to 60.0 / incoming.bpm),
            requiredStems = emptySet(), hasNoStemVariant = true, choreography = move.copy(blendTempoClock = tempoClock),
            acousticVerification = null, topScores = emptyList(), tasteAdjustment = 0.0,
            scoreParts = mapOf("taste" to 0.0, "taste_reason_disabled" to 0.0), personalization = com.music.bitchord.djmix.core.contracts.PersonalizationDecision(reason = "disabled", scope = "floor"),
            candidateEvidence = null, attachedStems = null,
            outgoingPitchSemitones = 0, incomingPitchSemitones = 0, isFloor = true, isLastResort = false,
            placementReasons = listOf("floor_after:${anchor.recipeId}", "same_exit_and_entry"),
        )
        return MixOutcome.Ok(MusicalEventAlignment.freeze(plan, out, incoming))
    }

    /** Select an anchor once, then build a different native floor instead of retrying that plan. */
    fun planLastResortMusicalExit(request: PlannerRequest): MixOutcome<TransitionPlanV1> {
        val out = request.outTrack
        val incoming = request.inTrack
        if (out.analysisLevel == AnalysisLevel.NONE || incoming.analysisLevel == AnalysisLevel.NONE) {
            return MixOutcome.Refused(RefusalReason.WAITING_ON_ANALYSIS)
        }
        if (!out.isUsable || !incoming.isUsable) {
            // Natural fade-out when A measured one, otherwise the gridless equal-power crossfade.
            val floors = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
                .filter { it.isFloor }
            val floor = floors.firstOrNull { it.recipeParams["naturalFadeOut"] == 1.0 } ?: floors.firstOrNull()
            return floor?.let { MixOutcome.Ok(it) }
                ?: MixOutcome.Refused(RefusalReason.LOW_GRID_CONFIDENCE, "no_usable_beat_grid")
        }
        val anchor = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates.firstOrNull()
            ?: return planFloorAtAvailableBoundary(request)
        return if (anchor.isFloor) MixOutcome.Ok(anchor) else planFloor(request, anchor)
    }

    /**
     * The existing dry floor does not need a creative recipe's measured late landmark.
     * HEAD_TAIL can supply a confident tempo/phase but only a few seconds of beat events.
     * Prefer measured phrases/bars; when those do not cover the exit/cue window, continue
     * their phase for the floor only. Never turn that continuation into upgrade evidence.
     */
    internal fun planFloorAtAvailableBoundary(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry> = BuiltInRecipeCatalog.entries,
    ): MixOutcome<TransitionPlanV1> {
        val out = request.outTrack
        val incoming = request.inTrack
        if (out.analysisLevel == AnalysisLevel.NONE || incoming.analysisLevel == AnalysisLevel.NONE) {
            return MixOutcome.Refused(RefusalReason.WAITING_ON_ANALYSIS)
        }
        if (!out.isUsable || !incoming.isUsable) {
            return MixOutcome.Refused(RefusalReason.LOW_GRID_CONFIDENCE, "no_usable_beat_grid")
        }
        val bar = TrackSignalOps.barDurationMs(out)
        val handoffFloorMs = request.previousHandoff?.firstStillPlayableInFrame?.takeIf { it > 0L }?.let { (it * 1_000L) / 48_000L } ?: 0L
        val minimum = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS,
            request.minExitMs ?: 0L, handoffFloorMs, TrackSignalOps.exitFloorMs(out),
            (TrackSignalOps.safeOutEndMs(out) * .62).toLong(), request.outDecodeRangeMs?.startMs ?: 0L)
        val end = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550L - bar
        val phrases = out.structure.phrases.map { it.timeMs }.filter { it in minimum..end }
        val measuredExit = phrases.ifEmpty { out.downbeatsMs.filter { it in minimum..end } }
            .minByOrNull { abs(it - out.durationMs * .82) }
        val exit = measuredExit ?: continuedFloorBoundary(out, minimum, end, out.durationMs * .82, phrase = true)
            ?: return MixOutcome.Refused(RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT, "floor_source_runway_unavailable")
        val cueFloor = maxOf(incoming.silentIntroEndMs, incoming.recommendedCueInMs, request.inDecodeRangeMs?.startMs ?: 0L)
        val cueEnd = minOf(TrackSignalOps.safeInEndMs(incoming), request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550L
        val entries = incoming.structure.phrases.map { it.timeMs } + incoming.downbeatsMs
        val measuredCue = entries.filter { it in cueFloor..cueEnd && TrackSignalOps.entryAllowed(incoming, it, false) }.minOrNull()
        val cue = measuredCue ?: continuedFloorBoundary(incoming, cueFloor, cueEnd, cueFloor.toDouble(), phrase = false)
            ?: return MixOutcome.Refused(RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT, "floor_source_runway_unavailable")
        val anchor = TransitionPlanV1(planId = "floor-anchor-${request.generation}", generation = request.generation,
            outTrackId = out.trackId, inTrackId = incoming.trackId, outTitle = request.outTitle, inTitle = request.inTitle,
            djLevel = request.djLevel, mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = exit, frozenEntryMs = cue, swapDownbeatMs = exit + 8 * bar,
            overlapDurationMs = 16 * bar, barDurationMs = bar, recipeId = "S1", recipeName = "Floor anchor")
        // Honor an explicit catalog/exclusion just as the creative pool does. A missing
        // landmark degrades to this floor; unavailable analysis/PCM remains a real fault.
        val allowedIds = catalog.filter { it.enabled }.map { it.id }.toSet()
        val floorRequest = request.copy(excludedRecipeIds = request.excludedRecipeIds +
            BuiltInRecipeCatalog.entries.map { it.id }.filter { it !in allowedIds })
        return when (val floor = planFloor(floorRequest, anchor)) {
            is MixOutcome.Ok -> MixOutcome.Ok(floor.value.copy(placementReasons = floor.value.placementReasons +
                listOfNotNull("floor_grid:continued_out".takeIf { measuredExit == null },
                    "floor_grid:continued_in".takeIf { measuredCue == null })))
            else -> floor
        }
    }

    /** Bound the phase continuation by source availability, not by the end of a partial event list. */
    private fun continuedFloorBoundary(track: TrackAnalysisV3,
        minimum: Long, maximum: Long, target: Double, phrase: Boolean): Long? {
        if (maximum < minimum || !track.bpm.isFinite() || track.bpm <= 1.0) return null
        val bar = 60_000.0 * track.beatsPerBar.coerceIn(2, 12) / track.bpm
        val marks = track.downbeatsMs.ifEmpty {
            track.beatsMs.filterIndexed { index, _ -> index % track.beatsPerBar.coerceIn(2, 12) == 0 }
        }
        val phaseIndex = marks.indices.minByOrNull { abs(marks[it] - target) } ?: return null
        val phase = marks[phaseIndex].toDouble()
        fun nearest(origin: Double, period: Double): Long? {
            val first = ceil((minimum - origin) / period).toLong()
            val last = floor((maximum - origin) / period).toLong()
            if (last < first) return null
            val index = ((target - origin) / period).roundToLong().coerceIn(first, last)
            return (origin + index * period).roundToLong().takeIf { it in minimum..maximum }
        }
        if (phrase) {
            nearest(phase + (track.structure.phraseAnchorBar.coerceAtLeast(0) - phaseIndex) * bar,
                TrackSignalOps.phraseBars(track) * bar)?.let { return it }
        }
        return nearest(phase, bar)
    }
}
