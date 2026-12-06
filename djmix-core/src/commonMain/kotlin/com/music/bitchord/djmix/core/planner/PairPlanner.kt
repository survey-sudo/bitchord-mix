package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AbruptnessClass
import com.music.bitchord.djmix.core.contracts.CandidateScoreSummary
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.RecipeFxType
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TempoKnot
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionPortfolio
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.math.abs
import kotlin.math.min

/**
 * Pure Automix Engine 3 pair planner (`:djmix-core/planner`).
 *
 * Unifies candidate generation, Part A §4 placement rules, vc91 handoff PCM qualification,
 * ADR 0010 musicality-first & strict brake/spinback rationing, variety rotation, and
 * bounded learned taste weights into a single deterministic decision returning
 * [MixOutcome.Ok] with a [TransitionPlanV1] or a typed [MixOutcome.Refused].
 */
object PairPlanner {

    private const val ABRUPT_COOLDOWN_TRANSITIONS: Int = 8
    private const val VARIETY_RECENT_WINDOW: Int = 3
    private const val VARIETY_RECENT5_WINDOW: Int = 5
    private const val FX_HISTORY_WINDOW: Int = 6
    private const val TASTE_WEIGHT_CAP: Double = com.music.bitchord.djmix.core.learning.TasteModel.MAX_WEIGHT
    private val EXPRESSIVE_FESTIVAL_IDS = setOf("F1", "F3", "F4", "F6", "F8", "F10", "F11", "C5", "C7", "C8", "C9")

    internal fun tasteAdjustment(request: PlannerRequest, recipeId: String): Double =
        request.tasteWeights[recipeId]?.takeIf { it.isFinite() }?.coerceIn(-TASTE_WEIGHT_CAP, TASTE_WEIGHT_CAP) ?: 0.0

    private val REFUSAL_PRIORITY: List<RefusalReason> = listOf(
        RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT,
        RefusalReason.EXIT_MID_VOCAL,
        RefusalReason.ENTRY_MID_VOCAL,
        RefusalReason.EXIT_INSIDE_BUILD,
        RefusalReason.BASS_CLASH,
        RefusalReason.ABRUPT_DISALLOWED,
        RefusalReason.LOW_GRID_CONFIDENCE,
        RefusalReason.TEMPO_GAP_EXCEEDED,
        RefusalReason.HARMONY_INCOMPATIBLE,
        RefusalReason.NO_INCOMING_DROP,
        RefusalReason.INSUFFICIENT_OVERLAP,
        RefusalReason.NO_ELIGIBLE_BOUNDARY,
    )

    internal data class EvaluatedRecipeCandidate(
        val recipe: RecipeCatalogEntry,
        val candidate: TransitionCandidate,
        val totalScore: Double,
        val tasteAdjustment: Double,
        val placementReasons: List<String>,
        val summaryReason: String,
        val effectiveVocalOverlapSec: Double = 0.0,
        val effectiveHarmony: Double = 0.5,
        /** Law 2: the exit sits in the [0.65, 0.80) earned-payoff band of a long track. */
        val inEarnedPayoffBand: Boolean = false,
    )

    /** Law 2 Tier-2 gate 4: a band exit must beat its recipe's best late-outro score by 0.30. */
    private const val EARNED_PAYOFF_MARGIN: Double = 0.30

    /**
     * Evaluates all eligible recipes in [catalog] across `LOOP`, `BRIDGE`, and `STRAIGHT`
     * geometries and returns the highest-scoring qualified [TransitionPlanV1], or a typed
     * [MixOutcome.Refused] explaining why no candidate can be safely frozen.
     */
    fun plan(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry> = BuiltInRecipeCatalog.entries,
    ): MixOutcome<TransitionPlanV1> {
        val portfolio = planPortfolio(request, catalog, maxCandidates = 1)
        return portfolio.winner?.let { MixOutcome.Ok(it) } ?: MixOutcome.Refused(
            portfolio.refusalReason ?: RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
            portfolio.refusalDetail ?: "No verified choreography",
        )
    }

    /**
     * Plans [request] at its own level and, only when that level yields no winner, walks the degradation
     * ladder FESTIVAL -> CLUB -> SUBTLE. A DJ who cannot play the peak move still mixes; a hard cut is never
     * the answer while a lower level can place. Every rung is the unchanged planner of that level (same
     * ranker, same [ForbiddenFxGuard] policy), the returned plans carry the level they were actually planned
     * at in [TransitionPlanV1.djLevel] (render-time guards read it), and they say so in `placementReasons`.
     * The ladder is a fixed, finite list and each rung is a plain call; nothing here can recurse or loop.
     */
    fun planPortfolio(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry> = BuiltInRecipeCatalog.entries,
        maxCandidates: Int = 3,
    ): TransitionPortfolio {
        val limit = maxCandidates.coerceIn(0, 3)
        if (limit == 0) return TransitionPortfolio(emptyList())
        val trace = PlanTrace(request.djLevel)
        var first: TransitionPortfolio? = null
        for (level in ladder(request.djLevel)) {
            trace.beginRung(level)
            val rung = if (level == request.djLevel) request else request.copy(djLevel = level)
            val result = planAtLevel(rung, catalog, limit, trace)
            if (result.candidates.isNotEmpty()) {
                return if (level == request.djLevel) result
                else result.copy(candidates = result.candidates.map { it.degradedFrom(request.djLevel) })
            }
            if (first == null) first = result
            // Unusable analysis is level-independent; a lower rung cannot change it.
            if (result.refusalReason == RefusalReason.WAITING_ON_ANALYSIS) return result
        }
        val refusal = requireNotNull(first)
        return TransitionPortfolio(emptyList(), refusal.refusalReason ?: RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
            trace.detail(request))
    }

    /** The levels to try, in order: the requested one first, then each less ambitious one. */
    private fun ladder(level: DjLevel): List<DjLevel> = when (level) {
        DjLevel.FESTIVAL -> listOf(DjLevel.FESTIVAL, DjLevel.CLUB, DjLevel.SUBTLE)
        DjLevel.CLUB -> listOf(DjLevel.CLUB, DjLevel.SUBTLE)
        DjLevel.SUBTLE -> listOf(DjLevel.SUBTLE)
    }

    /** One rung: the native club-engine candidates (plus, at SUBTLE, the organic planner) through the joint ranker. */
    private fun planAtLevel(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry>,
        limit: Int,
        trace: PlanTrace,
    ): TransitionPortfolio {
        val native = ClubEnginePlanner.generateCandidates(request, catalog, trace)
        val organic = if (request.djLevel == DjLevel.SUBTLE) {
            val recipes = ArrayList<TransitionPlanV1>()
            val refusal = rank(request, catalog, recipes) as? MixOutcome.Refused
            // A banned-family catalog entry (F2/F7/F9) is always listed as a refusal; it says nothing about this pair.
            refusal?.takeUnless { it.detail.startsWith("forbidden_effect_family") }
                ?.let { trace.note("rank:${it.reason}(${it.detail})") }
            ArchetypeChoreographer.portfolio(request, catalog, recipes, Int.MAX_VALUE,
                refusal?.let { it.reason to it.detail }, trace)
        } else null
        val winners = MaestroJointRanker.rank(request, native.candidates + organic?.candidates.orEmpty(), limit, trace)
        if (winners.isNotEmpty()) return TransitionPortfolio(winners)
        return organic?.takeIf { it.refusalReason != null } ?: native.copy(candidates = emptyList())
    }

    /** Makes a lower rung's plan say what it is: its [TransitionPlanV1.djLevel] is already the level it was planned at. */
    private fun TransitionPlanV1.degradedFrom(requested: DjLevel): TransitionPlanV1 =
        copy(placementReasons = placementReasons + "Degraded from ${requested.label()} to ${djLevel.label()}")

    private fun DjLevel.label(): String = name.lowercase().replaceFirstChar { it.uppercase() }

    private fun rank(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry>,
        portfolio: MutableList<TransitionPlanV1>? = null,
    ): MixOutcome<TransitionPlanV1> {
        if (!request.outTrack.isUsable || !request.inTrack.isUsable) {
            return MixOutcome.Refused(
                RefusalReason.WAITING_ON_ANALYSIS,
                "Track analysis missing or unusable for ${request.outTrack.trackId} -> ${request.inTrack.trackId}",
            )
        }
        val outSafeEnd = TrackSignalOps.safeOutEndMs(request.outTrack)
        val inSafeEnd = TrackSignalOps.safeInEndMs(request.inTrack)
        if (outSafeEnd < 4_000L || inSafeEnd - request.inTrack.silentIntroEndMs < 4_000L) {
            return MixOutcome.Refused(RefusalReason.TRACK_TOO_SHORT, "Track audible span too short for overlap")
        }

        val outBarMs = TrackSignalOps.barDurationMs(request.outTrack)
        val inBarMs = TrackSignalOps.barDurationMs(request.inTrack)
        val tempoDeltaPct = TrackSignalOps.tempoDeltaPct(request.outTrack.bpm, request.inTrack.bpm)
        val gridConf = min(request.outTrack.gridConfidence, request.inTrack.gridConfidence)
        val outGenre = TrackSignalOps.resolveGenre(request.outGenus, request.outTrack)
        val inGenre = TrackSignalOps.resolveGenre(request.inGenus, request.inTrack)
        val genreChanged = outGenre != null && inGenre != null && outGenre != inGenre
        // Law 3 (vc104): a BALLAD is only excluded from beat matching when the tempo gap
        // is real (> 6%). Within ±6% an acoustic/organic pair must take a clean natural
        // harmonic / instrumental blend (S1/S2/C4), never a cold S5 fade.
        val beatmatchFeasible = gridConf >= TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD &&
            tempoDeltaPct <= request.djLevel.maxStretch * 100.0 &&
            !(outGenre == "BALLAD" && tempoDeltaPct > 6.0)
        val harmonyScore = CamelotKey.compatibilityScore(
            request.outTrack.keyCamelot,
            request.inTrack.keyCamelot,
            request.outTrack.keyConfidence,
            request.inTrack.keyConfidence,
        )
        val recentFxCounts = countRecentFx(request.recentRecipeIds, catalog)

        val bestCleanPerRecipe = ArrayList<EvaluatedRecipeCandidate>()
        val bestAnyPerRecipe = ArrayList<EvaluatedRecipeCandidate>()
        val activeLevelRefusals = ArrayList<Pair<RefusalReason, String>>()
        val anyLevelRefusals = ArrayList<Pair<RefusalReason, String>>()

        for (recipe in catalog) {
            if (request.djLevel == DjLevel.CLUB && recipe.id == "S5") continue
            // 1.10-mix+1: the brake/vinyl-stop/spinback family is refused at selection even if a
            // catalog override re-enables it, so no planner route can hand it to materialization.
            // Checked before the enabled filter so the refusal keeps its truthful reason.
            ForbiddenFxGuard.refusal(recipe)?.let {
                activeLevelRefusals += RefusalReason.CHOREOGRAPHY_UNAVAILABLE to it
                continue
            }
            if (!recipe.enabled || recipe.id in request.excludedRecipeIds) continue

            val recipeRefusal = checkRecipeEligibility(
                request = request,
                recipe = recipe,
                tempoDeltaPct = tempoDeltaPct,
                gridConf = gridConf,
                genreChanged = genreChanged,
                beatmatchFeasible = beatmatchFeasible,
            )
            if (recipeRefusal != null) {
                anyLevelRefusals += recipeRefusal
                if (request.djLevel.atLeast(recipe.level) || recipe.abruptness == AbruptnessClass.ABRUPT) {
                    activeLevelRefusals += recipeRefusal
                }
                continue
            }

            if (!request.djLevel.atLeast(recipe.level)) {
                continue
            }

            val candidates = CandidateGenerator.generateForRecipe(
                request = request,
                recipe = recipe,
                outBarMs = outBarMs,
                inBarMs = inBarMs,
                tempoDeltaPct = tempoDeltaPct,
                harmonyScore = harmonyScore,
            )
            if (candidates.isEmpty()) {
                activeLevelRefusals += RefusalReason.NO_ELIGIBLE_BOUNDARY to "${recipe.id}: no candidate boundary"
                continue
            }

            var bestCleanForRecipe: EvaluatedRecipeCandidate? = null
            var bestCleanLateForRecipe: EvaluatedRecipeCandidate? = null
            var bestAnyForRecipe: EvaluatedRecipeCandidate? = null
            var bestAnyLateForRecipe: EvaluatedRecipeCandidate? = null
            var bestCandidateRefusal: Pair<RefusalReason, String>? = null

            for (candidate in candidates) {
                if (candidate.geometry == TransitionGeometry.LOOP) continue
                if (portfolio != null && (candidate.exitMs < TrackSignalOps.exitFloorMs(request.outTrack) ||
                        candidate.entryMs < request.inTrack.recommendedCueInMs)) continue
                when (val verdict = PlacementEvaluator.evaluate(request, candidate, recipe, tempoDeltaPct, harmonyScore)) {
                    is PlacementVerdict.Rejected -> {
                        if (bestCandidateRefusal == null ||
                            priorityOf(verdict.reason) < priorityOf(bestCandidateRefusal.first)
                        ) {
                            bestCandidateRefusal = verdict.reason to verdict.detail
                        }
                    }
                    is PlacementVerdict.Accepted -> {
                        val inEarnedPayoffBand = PlacementEvaluator.isEarnedPayoffBandExit(request, candidate)
                        val recipeScore = scoreRecipe(
                            request = request,
                            recipe = recipe,
                            candidate = candidate,
                            placementScore = verdict.placementScore,
                            effectiveVocalOverlapSec = verdict.effectiveVocalOverlapSec,
                            effectiveHarmony = verdict.effectiveHarmony,
                            tempoDeltaPct = tempoDeltaPct,
                            gridConf = gridConf,
                            genreChanged = genreChanged,
                            outGenre = outGenre,
                            recentFxCounts = recentFxCounts,
                        ).copy(placementReasons = verdict.reasons, inEarnedPayoffBand = inEarnedPayoffBand)
                        if (bestAnyForRecipe == null || recipeScore.totalScore > bestAnyForRecipe.totalScore + 1e-9) {
                            bestAnyForRecipe = recipeScore
                        }
                        if (!inEarnedPayoffBand &&
                            (bestAnyLateForRecipe == null || recipeScore.totalScore > bestAnyLateForRecipe.totalScore + 1e-9)
                        ) {
                            bestAnyLateForRecipe = recipeScore
                        }
                        val cleanEligible = verdict.effectiveVocalOverlapSec <= 2.0 &&
                            "mellow-intro cliff penalty" !in verdict.reasons &&
                            (!(request.djLevel != DjLevel.SUBTLE && beatmatchFeasible) || recipe.requiresBeatMatch || tempoDeltaPct <= 4.0)
                        if (cleanEligible &&
                            (bestCleanForRecipe == null || recipeScore.totalScore > bestCleanForRecipe.totalScore + 1e-9)
                        ) {
                            bestCleanForRecipe = recipeScore
                        }
                        if (cleanEligible && !inEarnedPayoffBand &&
                            (bestCleanLateForRecipe == null || recipeScore.totalScore > bestCleanLateForRecipe.totalScore + 1e-9)
                        ) {
                            bestCleanLateForRecipe = recipeScore
                        }
                    }
                }
            }

            // Law 2 Tier-2 gate 4: an earned-payoff band exit survives the ranking only
            // when its net payoff decisively beats the same recipe's best late-outro
            // candidate (score_early >= score_late + 0.30); otherwise the recipe falls
            // back to its late-outro candidate.
            val finalClean = applyEarnedPayoffMargin(bestCleanForRecipe, bestCleanLateForRecipe)
            val finalAny = applyEarnedPayoffMargin(bestAnyForRecipe, bestAnyLateForRecipe)
            if (finalClean != null) {
                bestCleanPerRecipe += finalClean
            }
            if (finalAny != null) {
                bestAnyPerRecipe += finalAny
            } else if (bestCandidateRefusal != null) {
                activeLevelRefusals += bestCandidateRefusal
            }
        }

        val rawBestPerRecipe = bestCleanPerRecipe.ifEmpty { bestAnyPerRecipe }
        if (rawBestPerRecipe.isEmpty()) {
            val chosen = pickPrimaryRefusal(activeLevelRefusals.ifEmpty { anyLevelRefusals })
            return MixOutcome.Refused(chosen.first, chosen.second)
        }
        val healthyGridPlan = gridConf >= TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD
        val f5BridgeContextPlan = !healthyGridPlan || tempoDeltaPct > 6.0 || (tempoDeltaPct > 4.0 && genreChanged)
        val bestPerRecipe = if (request.djLevel == DjLevel.FESTIVAL) {
            val nonSubtle = rawBestPerRecipe.filter {
                it.recipe.level != DjLevel.SUBTLE && !(it.recipe.id == "F5" && !f5BridgeContextPlan)
            }
            nonSubtle.ifEmpty { rawBestPerRecipe }
        } else {
            rawBestPerRecipe
        }

        val ranked = bestPerRecipe.sortedWith(
            compareByDescending<EvaluatedRecipeCandidate> { it.totalScore }
                .thenByDescending { if (it.recipe.level == request.djLevel) 1 else 0 }
                .thenBy { it.recipe.id },
        )
        // F5 is a tempo/grid tunnel. On a beat-matched pair it stays in the score list,
        // but it must not beat a real blend just because Subtle recipes were condemned.
        val winner = if (request.djLevel == DjLevel.FESTIVAL && !f5BridgeContextPlan) {
            ranked.firstOrNull { it.recipe.id != "F5" } ?: ranked.first()
        } else {
            ranked.first()
        }
        val topScores = ranked.take(3).map {
            CandidateScoreSummary(
                recipeId = it.recipe.id,
                recipeName = it.recipe.displayName,
                score = round3(it.totalScore),
                reason = it.summaryReason,
            )
        }

        val nextEligiblePhraseMs = findNextEligiblePhraseMs(request, winner.candidate.exitMs, outBarMs)
        val lastPhraseDownbeatMs = CandidateGenerator.lastPhraseDownbeatAfter(
            track = request.outTrack,
            afterMs = request.positionMs,
            safeEndMs = outSafeEnd,
            barMs = outBarMs,
        )

        if (portfolio != null) {
            val alternateRank = (listOf(winner) + ranked + rawBestPerRecipe.sortedByDescending { it.totalScore } +
                bestAnyPerRecipe.sortedByDescending { it.totalScore }).distinctBy {
                Triple(it.recipe.id, it.candidate.exitMs, it.candidate.entryMs)
            }
            for (alternate in alternateRank) {
                portfolio += buildPlan(request, alternate, tempoDeltaPct, topScores, false,
                    findNextEligiblePhraseMs(request, alternate.candidate.exitMs, outBarMs), lastPhraseDownbeatMs)
            }
        }

        return MixOutcome.Ok(
            buildPlan(
                request = request,
                winner = winner,
                tempoDeltaPct = tempoDeltaPct,
                topScores = topScores,
                isLastResort = false,
                nextEligiblePhraseMs = nextEligiblePhraseMs,
                lastPhraseDownbeatMs = lastPhraseDownbeatMs,
            ),
        )
    }

    /**
     * Builds a clean no-stem echo-out or filter-wash on the **last downbeat of the last phrase**
     * landing the incoming track on its intro downbeat (`isLastResort = true`). Never starts at
     * [PlannerRequest.positionMs].
     */
    fun planLastResortMusicalExit(request: PlannerRequest): MixOutcome<TransitionPlanV1> {
        if (request.djLevel != DjLevel.SUBTLE) {
            // Club and Festival: the ladder first, then the Subtle musical exit as its last rung, so that this
            // is no longer the same refusal twice. A refusal keeps the ladder's self-explaining detail.
            val laddered = plan(request)
            if (laddered is MixOutcome.Ok) return laddered
            val subtle = lastResortAtSubtle(request.copy(djLevel = DjLevel.SUBTLE))
            return if (subtle is MixOutcome.Ok) MixOutcome.Ok(subtle.value.degradedFrom(request.djLevel)) else laddered
        }
        return lastResortAtSubtle(request)
    }

    private fun lastResortAtSubtle(request: PlannerRequest): MixOutcome<TransitionPlanV1> {
        if (!request.outTrack.isUsable || !request.inTrack.isUsable) {
            return MixOutcome.Refused(RefusalReason.WAITING_ON_ANALYSIS, "Track analysis missing or unusable")
        }
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val outBarMs = TrackSignalOps.barDurationMs(outTrack)
        val inBarMs = TrackSignalOps.barDurationMs(inTrack)
        val outSafeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val inSafeEnd = TrackSignalOps.safeInEndMs(inTrack)

        val fallbackFloor = maxOf(request.positionMs + 1L, request.minExitMs ?: 0L)
        val phraseMs = TrackSignalOps.phraseBars(outTrack) * outBarMs
        val lowerBound = maxOf(fallbackFloor, PlacementEvaluator.minMusicalExitMs(outTrack, outBarMs, phraseMs))
        val lastDownbeatMs = CandidateGenerator.lastPhraseDownbeatAfter(
            track = outTrack,
            afterMs = lowerBound - 1L,
            safeEndMs = outSafeEnd,
            barMs = outBarMs,
        ) ?: CandidateGenerator.lastPhraseDownbeatAfter(outTrack, fallbackFloor - 1L, outSafeEnd, outBarMs)
        ?: return MixOutcome.Refused(
            RefusalReason.NO_ELIGIBLE_BOUNDARY,
            "No downbeat remains past position ${request.positionMs}ms before safe end ${outSafeEnd}ms",
        )

        val tempoDeltaPct = TrackSignalOps.tempoDeltaPct(outTrack.bpm, inTrack.bpm)
        val gridConf = min(outTrack.gridConfidence, inTrack.gridConfidence)
        val outGenre = TrackSignalOps.resolveGenre(request.outGenus, outTrack)
        // Law 3 (vc104): BALLAD only blocks beat matching beyond a ±6% tempo gap.
        val beatmatchFeasible = gridConf >= TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD &&
            tempoDeltaPct <= request.djLevel.maxStretch * 100.0 &&
            !(outGenre == "BALLAD" && tempoDeltaPct > 6.0)

        val remainingOutMs = outSafeEnd - lastDownbeatMs
        val overlapBars = min(if (beatmatchFeasible) 8 else 4, (remainingOutMs / outBarMs).toInt()).coerceAtLeast(1)
        val overlapMs = min(overlapBars * outBarMs, remainingOutMs).coerceAtLeast(1L)
        val swapMs = (lastDownbeatMs + min(if (beatmatchFeasible) overlapMs / 2L else outBarMs, overlapMs))
            .coerceAtMost(lastDownbeatMs + overlapMs)

        val firstIntroMs = TrackSignalOps.firstDownbeatAtOrAfter(
            inTrack,
            inTrack.silentIntroEndMs.coerceAtLeast(0L),
            inBarMs,
        )
        // vc103/vc104: never hardcode mellow intro bar 1 when Track A exits high-energy (or
        // Track B opens mellow) and Track B has a verified buildup/groove. Pick the entry
        // whose first four bars best match the outgoing exit energy so the handoff does not
        // jump in loudness.
        val maxSkipMs = (request.djLevel.maxEntrySkipSec * 1000.0).toLong()
        val outExitEnergy = TrackSignalOps.meanEnergyInWindow(
            outTrack, (lastDownbeatMs - 4L * outBarMs).coerceAtLeast(0L), lastDownbeatMs,
        )
        val introOpeningEnergy = listOfNotNull(
            TrackSignalOps.meanEnergyInWindow(inTrack, 0L, min(inSafeEnd, 8L * inBarMs)),
            TrackSignalOps.meanEnergyInWindow(inTrack, firstIntroMs, min(inSafeEnd, firstIntroMs + 8L * inBarMs)),
        ).minOrNull()
        val highEnergyExit = TrackSignalOps.isRisingOrHighEnergyExit(outTrack, lastDownbeatMs, outBarMs) ||
            (outExitEnergy != null && outExitEnergy >= 0.55)
        val upgradeEntry = request.djLevel != DjLevel.SUBTLE &&
            (highEnergyExit || (introOpeningEnergy != null && introOpeningEnergy < 0.45)) &&
            TrackSignalOps.hasHigherEnergyBuildupOrGroove(inTrack, inBarMs, maxSkipMs)
        val (entryMs, entryTag) = if (upgradeEntry) {
            val targets = buildList {
                TrackSignalOps.headBuildup(inTrack)?.let { hb ->
                    add(
                        TrackSignalOps.snapToDownbeat(inTrack, hb.startMs, inBarMs)
                            .coerceAtLeast(firstIntroMs) to CandidateGenerator.ENTRY_BUILDUP_TAG,
                    )
                }
                TrackSignalOps.firstGrooveArrivalMs(inTrack, inBarMs, maxSkipMs)?.let { groove ->
                    add(
                        TrackSignalOps.snapToDownbeat(inTrack, groove, inBarMs)
                            .coerceAtLeast(firstIntroMs) to CandidateGenerator.ENTRY_GROOVE_TAG,
                    )
                    add(
                        TrackSignalOps.snapToDownbeat(inTrack, groove - 4L * inBarMs, inBarMs)
                            .coerceAtLeast(firstIntroMs) to CandidateGenerator.ENTRY_GROOVE_TAG,
                    )
                }
            }.distinctBy { it.first }
                .filter { it.first > firstIntroMs && it.first < inSafeEnd && it.first - firstIntroMs <= maxSkipMs }
            val targetEnergy = outExitEnergy ?: introOpeningEnergy ?: 0.6
            targets.minByOrNull { (ms, _) ->
                abs(
                    (TrackSignalOps.meanEnergyInWindow(inTrack, ms, min(inSafeEnd, ms + 4L * inBarMs)) ?: 1.0) -
                        targetEnergy,
                )
            } ?: (firstIntroMs to "Entry at intro bar 1")
        } else {
            firstIntroMs to "Entry at intro bar 1"
        }
        if (entryMs < inTrack.silentIntroEndMs || entryMs >= inSafeEnd) {
            return MixOutcome.Refused(
                RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT,
                "Incoming intro downbeat ${entryMs}ms exceeds safe end ${inSafeEnd}ms",
            )
        }

        val recipe = selectLastResortRecipe(request, beatmatchFeasible)
            ?: return MixOutcome.Refused(
                RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                "No allowed last-resort recipe for ${request.djLevel} (excluded=${request.excludedRecipeIds.sorted().joinToString(",")})",
            )
        // Law 3 (vc104): a beatmatchable last resort still beat-matches. When the outgoing
        // runway is shorter than a full blend, hold the tail as a LOOP rather than dumping
        // to an unbeatmatched fade on intro bar 1.
        val desiredOverlapMs = if (beatmatchFeasible) 8L * outBarMs else 4L * outBarMs
        val geometry = when {
            !recipe.requiresBeatMatch -> TransitionGeometry.STRAIGHT
            remainingOutMs < desiredOverlapMs -> TransitionGeometry.LOOP
            else -> TransitionGeometry.BRIDGE
        }
        val candidate = TransitionCandidate(
            exitMs = lastDownbeatMs,
            entryMs = entryMs,
            swapMs = swapMs,
            overlapBars = overlapBars,
            overlapDurationMs = overlapMs,
            barDurationMs = outBarMs,
            geometry = geometry,
            exitReasonTag = "Last phrase downbeat",
            entryReasonTag = entryTag,
        )

        val stretchFactor = if (recipe.requiresBeatMatch && outTrack.bpm > 1.0 && inTrack.bpm > 1.0) {
            val foldedIn = inTrack.bpm / TrackSignalOps.alignedFold(outTrack.bpm, inTrack.bpm)
            (foldedIn / outTrack.bpm).coerceIn(0.75, 1.35)
        } else {
            1.0
        }
        PlacementEvaluator.qualifyHandoff(request, candidate, recipe, inRate = stretchFactor)?.let { refusal ->
            return MixOutcome.Refused(RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT, refusal)
        }

        val summary = CandidateScoreSummary(
            recipeId = recipe.id,
            recipeName = recipe.displayName,
            score = 0.5,
            reason = "${recipe.id} ${recipe.displayName} (last resort)",
        )
        val evaluated = EvaluatedRecipeCandidate(
            recipe = recipe,
            candidate = candidate,
            totalScore = 0.5,
            tasteAdjustment = 0.0,
            placementReasons = listOf("Last-resort musical exit on final phrase downbeat · $entryTag"),
            summaryReason = summary.reason,
        )

        return MixOutcome.Ok(
            buildPlan(
                request = request,
                winner = evaluated,
                tempoDeltaPct = tempoDeltaPct,
                topScores = listOf(summary),
                isLastResort = true,
                nextEligiblePhraseMs = null,
                lastPhraseDownbeatMs = lastDownbeatMs,
            ).copy(requiredStems = emptySet(), hasNoStemVariant = true),
        )
    }

    private fun checkRecipeEligibility(
        request: PlannerRequest,
        recipe: RecipeCatalogEntry,
        tempoDeltaPct: Double,
        gridConf: Float,
        genreChanged: Boolean,
        beatmatchFeasible: Boolean,
    ): Pair<RefusalReason, String>? {
        // Law 3 (vc104) — un-castrate festival & club audacity. S5 (Simple Fade) is a
        // hard-banned chicken-out in FESTIVAL unless the grid is pure ambient/rubato
        // (< 0.30). Unbeatmatched S4 Echo and unbeatmatched C2 exist for pairs that
        // genuinely cannot beat match (a tempo gap beyond the level stretch after
        // {0.5x, 1x, 2x} folding, or a weak grid) — never for a lazy filter wash on a
        // beatmatchable pair. In CLUB the same rule holds at the 9% stretch / 0.35 grid
        // bounds, with the vc103 escape hatch for a hard key clash (measured harmony
        // < 0.32) when no stem mitigation is available.
        val tempoUnstretchable = tempoDeltaPct > request.djLevel.maxStretch * 100.0
        val closeTempoBeatmatchable = !tempoUnstretchable && gridConf >= 0.35f
        if (request.djLevel == DjLevel.FESTIVAL && recipe.id == "S5" && gridConf >= 0.30f) {
            return RefusalReason.NO_ELIGIBLE_BOUNDARY to
                "S5: simple fade is hard-banned in FESTIVAL (grid confidence $gridConf >= 0.30)"
        }
        if (request.djLevel == DjLevel.CLUB && recipe.id == "S5" &&
            (beatmatchFeasible || (tempoDeltaPct <= 6.0 && gridConf >= 0.30f))
        ) {
            // Law 3 acoustic/organic protection: never dump a close-tempo pair (including
            // BALLADs within ±6%) into a cold fade when the grid can carry a blend.
            return RefusalReason.NO_ELIGIBLE_BOUNDARY to
                "S5: simple fade disallowed on close-tempo CLUB pair (Δ${round3(tempoDeltaPct)}%, grid $gridConf)"
        }
        if (request.djLevel != DjLevel.SUBTLE && !recipe.requiresBeatMatch &&
            recipe.id in setOf("S4", "C2") && closeTempoBeatmatchable
        ) {
            val clubKeyClashEscape = request.djLevel == DjLevel.CLUB &&
                request.preferNoStemVariant && closeTempoKeyClash(request)
            if (!clubKeyClashEscape) {
                return RefusalReason.NO_ELIGIBLE_BOUNDARY to
                    "${recipe.id}: unbeatmatched exit disallowed on beatmatchable ${request.djLevel} pair " +
                        "(Δ${round3(tempoDeltaPct)}% <= ${round3(request.djLevel.maxStretch * 100.0)}%, grid $gridConf)"
            }
        }

        if (recipe.abruptness == AbruptnessClass.ABRUPT) {
            if (request.djLevel != DjLevel.FESTIVAL) {
                return RefusalReason.ABRUPT_DISALLOWED to "${recipe.id}: abrupt moves are Festival-only"
            }
            if (gridConf < TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD) {
                return RefusalReason.ABRUPT_DISALLOWED to "${recipe.id}: abrupt moves never run as low-confidence fallback"
            }
            val jumpAllowed = tempoDeltaPct > 10.0 || (tempoDeltaPct > 8.0 && genreChanged)
            if (!jumpAllowed) {
                return RefusalReason.ABRUPT_DISALLOWED to
                    "${recipe.id}: requires |ΔBPM| > 10% or (> 8% with genre change), got ${round3(tempoDeltaPct)}%"
            }
            if (request.transitionsSinceLastAbrupt < ABRUPT_COOLDOWN_TRANSITIONS) {
                return RefusalReason.ABRUPT_DISALLOWED to
                    "${recipe.id}: cooldown active (${request.transitionsSinceLastAbrupt}/$ABRUPT_COOLDOWN_TRANSITIONS)"
            }
        }

        if (!request.djLevel.atLeast(recipe.level)) {
            return null
        }

        if (gridConf < recipe.minGridConfidence) {
            return RefusalReason.LOW_GRID_CONFIDENCE to
                "${recipe.id}: grid confidence $gridConf < ${recipe.minGridConfidence}"
        }

        if (recipe.requiresBeatMatch) {
            val maxStretchPct = min(recipe.maxTempoDeltaPct, request.djLevel.maxStretch * 100.0)
            if (tempoDeltaPct > maxStretchPct) {
                return RefusalReason.TEMPO_GAP_EXCEEDED to
                    "${recipe.id}: tempo delta ${round3(tempoDeltaPct)}% > ${round3(maxStretchPct)}%"
            }
        }

        if (recipe.requiresHarmony) {
            val outConf = request.outTrack.keyConfidence
            val inConf = request.inTrack.keyConfidence
            // 1.10-mix+1: harmony is only a hard gate when the analyser actually evidenced a key
            // on both sides. With low key confidence we cannot prove compatibility OR
            // incompatibility, and treating "unknown" as "incompatible" hard-refuses whole
            // recipes on real tracks whose key estimate is simply weak. Fall through unevidenced
            // (never asserting compatibility); the harmony score already contributes neutrally.
            val evidenced = outConf >= CamelotKey.MIN_KEY_CONFIDENCE && inConf >= CamelotKey.MIN_KEY_CONFIDENCE
            if (evidenced && !CamelotKey.areCompatible(
                    request.outTrack.keyCamelot,
                    request.inTrack.keyCamelot,
                    outConf,
                    inConf,
                )
            ) {
                return RefusalReason.HARMONY_INCOMPATIBLE to "${recipe.id}: incompatible Camelot keys"
            }
        }

        if (recipe.isDropRecipe && recipe.requiresInDrop && TrackSignalOps.effectiveDrops(request.inTrack).isEmpty()) {
            // vc103 Phase 2C: allow F1 when Track B has a verified headBuildup into >= 0.68 arrival.
            val f1BuildupUnlocked = recipe.id == "F1" && TrackSignalOps.hasVerifiedF1BuildupArrival(request.inTrack)
            if (!f1BuildupUnlocked) {
                return RefusalReason.NO_INCOMING_DROP to "${recipe.id}: no incoming drop event"
            }
        }

        if (recipe.requiresOutDrop && TrackSignalOps.effectiveDrops(request.outTrack).isEmpty()) {
            return RefusalReason.NO_INCOMING_DROP to "${recipe.id}: requires outgoing drop event"
        }

        return null
    }

    private fun scoreRecipe(
        request: PlannerRequest,
        recipe: RecipeCatalogEntry,
        candidate: TransitionCandidate,
        placementScore: Double,
        effectiveVocalOverlapSec: Double,
        effectiveHarmony: Double,
        tempoDeltaPct: Double,
        gridConf: Float,
        genreChanged: Boolean,
        outGenre: String?,
        recentFxCounts: Map<RecipeFxType, Int>,
    ): EvaluatedRecipeCandidate {
        val levelMatchBonus = when {
            recipe.level == request.djLevel -> 0.12
            request.djLevel == DjLevel.FESTIVAL && recipe.level == DjLevel.SUBTLE -> -2.50
            request.djLevel == DjLevel.CLUB && recipe.level == DjLevel.SUBTLE -> 0.04
            else -> 0.0
        }

        // ADR 0010 Musicality-first: smooth/blend/swap/sweep/riser recipes ALWAYS beat
        // abrupt cuts whenever tempo <= 12% and grid confidence is healthy.
        val healthyGrid = gridConf >= TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD
        val musicalityBonus = when {
            recipe.abruptness != AbruptnessClass.ABRUPT && tempoDeltaPct <= 12.0 && healthyGrid -> 0.45
            recipe.abruptness == AbruptnessClass.ABRUPT && tempoDeltaPct <= 12.0 -> -0.25
            recipe.abruptness == AbruptnessClass.ABRUPT && (tempoDeltaPct > 12.0 || (tempoDeltaPct > 10.0 && genreChanged)) -> 0.20
            else -> 0.0
        }

        // Low-confidence Festival fallback preference: keep the blend family available but do not
        // let one recipe become the unconditional low-grid answer (vc95 selected F5 at 35% of the
        // track). F5 keeps only its structural fit bonus below; C2 stays as the neutral wash.
        val lowConfFallbackBonus = if (!healthyGrid && request.djLevel == DjLevel.FESTIVAL) {
            when (recipe.id) {
                "C2" -> 0.32
                else -> -0.25
            }
        } else {
            0.0
        }

        // Keep S5 simple fade for low confidence, incompatible tempo, or ballads.
        val balladOrIncompatible = !healthyGrid || tempoDeltaPct > request.djLevel.maxStretch * 100.0 ||
            outGenre == "BALLAD"
        val f5BridgeContext = !healthyGrid || tempoDeltaPct > 6.0 || (tempoDeltaPct > 4.0 && genreChanged)
        val recipeFitBonus = when {
            recipe.id == "S5" && !balladOrIncompatible -> -0.35
            recipe.id == "S5" && balladOrIncompatible -> 0.30
            recipe.id == "S4" && !balladOrIncompatible -> -0.10
            recipe.id == "F5" && !f5BridgeContext -> -3.00
            recipe.id == "F5" && f5BridgeContext -> 0.18
            else -> 0.14
        }

        val genreBonus = outGenre?.let { recipe.genreAffinity[it] } ?: (recipe.genreAffinity["UNKNOWN"] ?: 0.0)

        // Variety: penalize recent recipes and boost underrepresented fxTags. F1/F11 carry
        // drop/level/festival craft bonuses large enough to beat a weak repeat tax, so the
        // immediately-previous, last-3 and last-5 tiers are weighted progressively.
        val recent3 = request.recentRecipeIds.takeLast(VARIETY_RECENT_WINDOW)
        val recent5 = request.recentRecipeIds.takeLast(VARIETY_RECENT5_WINDOW)
        val repeatPenalty = when {
            request.recentRecipeIds.lastOrNull() == recipe.id -> 1.15
            recipe.id in recent3 -> 0.90
            recipe.id in recent5 -> 0.55
            else -> 0.0
        }
        val unseenFxCount = recipe.fxTags.count { (recentFxCounts[it] ?: 0) == 0 }
        val fxDiversityBoost = if (recipe.fxTags.isNotEmpty()) {
            min(0.12, unseenFxCount * 0.05)
        } else {
            0.0
        }

        // Bounded learned taste weight in [-0.3, +0.3] (Part B8).
        val tasteAdjustment = tasteAdjustment(request, recipe.id)

        val dropBoost = when {
            // vc103 Energy-Arc Landing: a verified build ride into the incoming drop is the
            // premier craft and must outrank a plain 16-bar drop-to-drop overlap.
            candidate.isBuildToDropRide && candidate.isDropAligned && recipe.isDropRecipe -> 0.34
            candidate.isDropAligned && recipe.isDropRecipe -> 0.18
            else -> 0.0
        }

        var festivalCraftBonus = 0.0
        var buildupLandingBonus = 0.0
        var festivalAudacityBonus = 0.0
        if (request.djLevel == DjLevel.FESTIVAL && healthyGrid && tempoDeltaPct <= request.djLevel.maxStretch * 100.0) {
            val barMs = candidate.barDurationMs
            val inBarMs = TrackSignalOps.barDurationMs(request.inTrack)
            val outEnergy = TrackSignalOps.meanEnergyInWindow(request.outTrack, candidate.swapMs - 4L * barMs, candidate.swapMs)
            val inEnergy = TrackSignalOps.meanEnergyInWindow(request.inTrack, candidate.entryMs, candidate.entryMs + 8L * inBarMs)
            if ((outEnergy == null || outEnergy >= 0.48) && (inEnergy == null || inEnergy >= 0.48)) {
                if (effectiveHarmony >= 0.50 && effectiveVocalOverlapSec <= 0.05 &&
                    recipe.requiresBeatMatch && recipe.id in EXPRESSIVE_FESTIVAL_IDS
                ) {
                    festivalCraftBonus = 0.10
                }
                // vc103: reward 16-bar craft on normal overlaps, but never let it outrank a
                // verified outgoing-build ride into the incoming drop (that ride has its own
                // dropBoost and is the higher form of buildup-to-buildup craft).
                if (effectiveHarmony >= 0.50 && candidate.overlapBars >= 16 && !candidate.isBuildToDropRide &&
                    recipe.id in setOf("C1", "C3", "C4", "F1", "F3", "F4", "F8", "F_LOOP_CARRY")
                ) {
                    festivalCraftBonus += 0.16
                }
                if (recipe.requiresBeatMatch && candidate.entryReasonTag == CandidateGenerator.ENTRY_BUILDUP_TAG) {
                    buildupLandingBonus = 0.14
                }
            }
            // Law 3 (vc104) festival audacity: on a beatmatchable high-energy pair, a bold
            // 16-bar showpiece outranks a timid 4-8 bar blend. On a key clash the stem
            // drum-only bridge (C1) is boosted again so it stays bold AND harmonically clean.
            // A verified outgoing-build ride into the incoming drop is the boldest move of
            // all (regardless of its bar count) and keeps its premier standing.
            val boldMove = candidate.isBuildToDropRide ||
                (candidate.overlapBars >= 16 &&
                    recipe.id in setOf("F_LOOP_CARRY", "F1", "C1")) ||
                recipe.id in setOf("F3", "F4", "F8")
            if (recipe.requiresBeatMatch && boldMove &&
                outEnergy != null && outEnergy >= 0.52 && inEnergy != null && inEnergy >= 0.52
            ) {
                festivalAudacityBonus = 0.18
                if (effectiveHarmony < 0.35 && recipe.id == "C1" &&
                    recipe.requiredStems.isNotEmpty() && !request.preferNoStemVariant
                ) {
                    festivalAudacityBonus += 0.12
                }
            }
        }

        // Trait-driven DJ craft diversification: match each recipe to actual musical traits
        // (vocal density on A & B, groove energy, drop/buildup structure, short-outro runway)
        // so pairs genuinely diversify across C1/C3/C4/C5/C7 and F1/F3/F4/F8/F_LOOP_CARRY.
        val barMs = candidate.barDurationMs
        val inBarMs = TrackSignalOps.barDurationMs(request.inTrack)
        val outSafeEnd = TrackSignalOps.safeOutEndMs(request.outTrack)
        val inSafeEnd = TrackSignalOps.safeInEndMs(request.inTrack)
        val outSwapVocal = TrackSignalOps.maxVocalInWindow(
            request.outTrack,
            candidate.exitMs,
            min(outSafeEnd, candidate.exitMs + candidate.overlapDurationMs),
        ) ?: 0f
        val inOpeningVocal = TrackSignalOps.maxVocalInWindow(
            request.inTrack,
            candidate.entryMs,
            min(inSafeEnd, candidate.entryMs + 4L * inBarMs),
        ) ?: 0f
        val inHasLeadVocal = TrackSignalOps.firstLeadVocalMsWithLyrics(request.inTrack, request.lyricsIn) != null
        val outTraitEnergy = TrackSignalOps.meanEnergyInWindow(
            request.outTrack, (candidate.swapMs - 4L * barMs).coerceAtLeast(0L), candidate.swapMs,
        ) ?: 0.6
        val inTraitEnergy = TrackSignalOps.meanEnergyInWindow(
            request.inTrack, candidate.entryMs, min(inSafeEnd, candidate.entryMs + 4L * inBarMs),
        ) ?: 0.6
        val shortOutroRunway = outSafeEnd < 110_000L || (outSafeEnd - candidate.exitMs) < candidate.overlapDurationMs

        val craftFitBonus = when (recipe.id) {
            "C3", "F4" -> when {
                // A sung outgoing phrase over an instrumental arrival is the acapella ride,
                // and it has to outrank a loop that would mute that vocal.
                outSwapVocal >= 0.45f && inOpeningVocal <= 0.35f -> 0.70
                inOpeningVocal > 0.45f -> -0.45
                outSwapVocal < 0.30f -> -0.35
                else -> -0.10
            }
            "C4" -> if (!request.preferNoStemVariant && outSwapVocal >= 0.40f && inHasLeadVocal) {
                0.55 + if (inOpeningVocal > 0.35f) 0.15 else 0.0
            } else 0.0
            "C1" -> if (!request.preferNoStemVariant && outTraitEnergy >= 0.65 && inTraitEnergy >= 0.65) {
                0.55 + if (effectiveHarmony < 0.55) 0.35 else 0.0
            } else 0.0
            "F3" -> if (!request.preferNoStemVariant && outTraitEnergy >= 0.65 && inTraitEnergy >= 0.65 && !candidate.isDropAligned) {
                0.55
            } else 0.0
            "F12" -> if (outTraitEnergy >= 0.60 && inTraitEnergy >= 0.60 && tempoDeltaPct <= 8.0 && effectiveVocalOverlapSec <= 0.5) {
                0.30
            } else 0.0
            "C7" -> if (candidate.isDropAligned && outTraitEnergy >= 0.60) {
                if (candidate.entryReasonTag == CandidateGenerator.ENTRY_BUILDUP_TAG || TrackSignalOps.headBuildup(request.inTrack) != null) 0.85 else 0.70
            } else 0.0
            "F1" -> if (candidate.isDropAligned && (candidate.entryReasonTag == CandidateGenerator.ENTRY_BUILDUP_TAG || TrackSignalOps.headBuildup(request.inTrack) != null)) {
                0.30
            } else 0.0
            "F8" -> if (candidate.isDropAligned && recipe.requiresOutDrop) 0.80 else 0.0
            "C5" -> if (
                !request.preferNoStemVariant &&
                candidate.geometry == TransitionGeometry.LOOP &&
                outTraitEnergy >= 0.65 &&
                outSwapVocal < 0.45f
            ) {
                0.40 + if (shortOutroRunway || TrackSignalOps.isRepeatableHookPhrase(request.outTrack, candidate.exitMs, barMs)) 0.20 else 0.0
            } else 0.0
            "F_LOOP_CARRY" -> if (shortOutroRunway) 0.35 else if (outSafeEnd >= 120_000L) -0.30 else 0.0
            else -> 0.0
        }

        val total = placementScore + levelMatchBonus + musicalityBonus + lowConfFallbackBonus +
            recipeFitBonus + genreBonus + fxDiversityBoost + dropBoost + festivalCraftBonus +
            buildupLandingBonus + festivalAudacityBonus + craftFitBonus +
            tasteAdjustment - repeatPenalty

        val fxSummary = if (recipe.fxTags.isEmpty()) "dry" else recipe.fxTags.joinToString("+") { it.name.lowercase() }
        return EvaluatedRecipeCandidate(
            recipe = recipe,
            candidate = candidate,
            totalScore = total,
            tasteAdjustment = tasteAdjustment,
            placementReasons = emptyList(),
            summaryReason = "${recipe.id} ${recipe.displayName} ($fxSummary)",
            effectiveVocalOverlapSec = effectiveVocalOverlapSec,
            effectiveHarmony = effectiveHarmony,
        )
    }

    private fun countRecentFx(
        recentRecipeIds: List<String>,
        catalog: List<RecipeCatalogEntry>,
    ): Map<RecipeFxType, Int> {
        if (recentRecipeIds.isEmpty()) return emptyMap()
        val byId = catalog.associateBy { it.id }
        val counts = LinkedHashMap<RecipeFxType, Int>()
        for (id in recentRecipeIds.takeLast(FX_HISTORY_WINDOW)) {
            val fxSet = byId[id]?.fxTags ?: BuiltInRecipeCatalog.byId(id)?.fxTags ?: continue
            for (fx in fxSet) {
                counts[fx] = (counts[fx] ?: 0) + 1
            }
        }
        return counts
    }

    private fun findNextEligiblePhraseMs(
        request: PlannerRequest,
        currentExitMs: Long,
        outBarMs: Long,
    ): Long? {
        val outTrack = request.outTrack
        val outSafeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val outBeatMs = TrackSignalOps.beatDurationMs(outTrack)
        val minRemainingMs = 2L * outBarMs
        val phrases = CandidateGenerator.phraseDownbeats(
            track = outTrack,
            earliestMs = currentExitMs + 1L,
            safeEndMs = outSafeEnd - minRemainingMs,
            barMs = outBarMs,
        )
        return phrases.firstOrNull { boundary ->
            if (TrackSignalOps.isInsideBuild(outTrack, boundary)) return@firstOrNull false
            val vocal = TrackSignalOps.maxVocalInWindow(outTrack, boundary - outBeatMs, boundary + outBeatMs)
            vocal == null || vocal <= TrackSignalOps.VOCAL_MID_LINE_THRESHOLD
        }
    }

    private fun selectLastResortRecipe(request: PlannerRequest, beatmatchFeasible: Boolean): RecipeCatalogEntry? {
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val tempoDeltaPct = TrackSignalOps.tempoDeltaPct(outTrack.bpm, inTrack.bpm)
        val gridConf = min(outTrack.gridConfidence, inTrack.gridConfidence)
        // Law 3 (vc104): the last resort obeys the same audacity bans as the main plan.
        fun law3Allowed(id: String): Boolean {
            if (request.djLevel == DjLevel.SUBTLE) return true
            val unstretchable = tempoDeltaPct > request.djLevel.maxStretch * 100.0
            return when (id) {
                "S5" -> false
                "S4", "C2" -> unstretchable || gridConf < 0.35f ||
                    (request.djLevel == DjLevel.CLUB && request.preferNoStemVariant &&
                        closeTempoKeyClash(request))
                else -> true
            }
        }
        val beatmatchIds = listOf("S2", "S1").filter { it !in request.excludedRecipeIds }
        val preferredIds: List<String>
        val enforceLaw3: Boolean
        if (beatmatchFeasible && beatmatchIds.isNotEmpty()) {
            // Law 3: a beatmatchable pair ALWAYS beat-matches out of the last resort.
            preferredIds = beatmatchIds
            enforceLaw3 = true
        } else if (beatmatchFeasible) {
            // Every beat-matching recipe was explicitly excluded: S4/S5 stay as the
            // emergency musical handoff (an echo-out still beats an abrupt hard cut).
            preferredIds = when (request.djLevel) {
                DjLevel.SUBTLE -> listOf("S4", "S5")
                DjLevel.CLUB, DjLevel.FESTIVAL -> listOf("S4", "C2", "S5")
            }
            enforceLaw3 = false
        } else {
            preferredIds = when (request.djLevel) {
                DjLevel.SUBTLE -> listOf("S4", "S5")
                DjLevel.CLUB, DjLevel.FESTIVAL -> listOf("S4", "C2", "S5")
            }
            enforceLaw3 = true
        }
        for (id in preferredIds) {
            if (id in request.excludedRecipeIds) continue
            if (ForbiddenFxGuard.modeRefusal(request.djLevel, id, null) != null) continue
            if (enforceLaw3 && !law3Allowed(id)) continue
            BuiltInRecipeCatalog.byId(id)?.let { return it }
        }
        return null
    }

    /** Law 2 Tier-2 gate 4: see [EvaluatedRecipeCandidate.inEarnedPayoffBand]. */
    internal fun applyEarnedPayoffMargin(
        best: EvaluatedRecipeCandidate?,
        bestLate: EvaluatedRecipeCandidate?,
    ): EvaluatedRecipeCandidate? {
        if (best == null || !best.inEarnedPayoffBand) return best
        if (bestLate == null) return best
        return if (best.totalScore >= bestLate.totalScore + EARNED_PAYOFF_MARGIN) best else bestLate
    }

    /**
     * Measured key-clash probe for the CLUB unbeatmatched escape hatch: the Camelot score
     * or the local chroma of a representative 8-bar overlap (the Tier-1 late exit into the
     * incoming intro) must fall below the 0.32 effective-harmony floor.
     */
    private fun closeTempoKeyClash(request: PlannerRequest): Boolean {
        val out = request.outTrack
        val inn = request.inTrack
        val camelot = CamelotKey.compatibilityScore(
            out.keyCamelot, inn.keyCamelot, out.keyConfidence, inn.keyConfidence,
        )
        if (camelot < 0.32) return true
        val exitMs = PlacementEvaluator.routineTier1FloorMs(out).takeIf { it > 0L }
            ?: (TrackSignalOps.safeOutEndMs(out) * 0.80).toLong()
        val local = TrackSignalOps.localOverlapHarmony(
            outTrack = out,
            inTrack = inn,
            exitMs = exitMs,
            entryMs = TrackSignalOps.firstIntroDownbeatMs(inn),
            overlapBars = 8,
            outBarMs = TrackSignalOps.barDurationMs(out),
            inBarMs = TrackSignalOps.barDurationMs(inn),
        ) ?: return false
        return (0.65 * local + 0.35 * camelot) < 0.32
    }

    private fun buildPlan(
        request: PlannerRequest,
        winner: EvaluatedRecipeCandidate,
        tempoDeltaPct: Double,
        topScores: List<CandidateScoreSummary>,
        isLastResort: Boolean,
        nextEligiblePhraseMs: Long?,
        lastPhraseDownbeatMs: Long?,
    ): TransitionPlanV1 {
        val cand = winner.candidate
        val recipe = winner.recipe
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val targetBpm = if (recipe.requiresBeatMatch && inTrack.bpm > 1.0 && outTrack.bpm > 1.0) {
            inTrack.bpm / TrackSignalOps.alignedFold(outTrack.bpm, inTrack.bpm)
        } else {
            outTrack.bpm
        }
        val swapOffsetMs = (cand.swapMs - cand.exitMs).coerceIn(0L, cand.overlapDurationMs)
        val releaseMs = cand.exitMs + cand.overlapDurationMs
        val knots = listOfNotNull(
            TempoKnot(
                mixTimeMs = 0L,
                trackPosMs = cand.exitMs,
                bpm = outTrack.bpm,
                exactMixSec = 0.0,
                exactTrackPosSec = cand.exitMs / 1000.0,
            ),
            if (swapOffsetMs > 0L && swapOffsetMs < cand.overlapDurationMs) {
                TempoKnot(
                    mixTimeMs = swapOffsetMs,
                    trackPosMs = cand.swapMs,
                    bpm = (outTrack.bpm + targetBpm) * 0.5,
                    exactMixSec = swapOffsetMs / 1000.0,
                    exactTrackPosSec = cand.swapMs / 1000.0,
                )
            } else null,
            TempoKnot(
                mixTimeMs = cand.overlapDurationMs,
                trackPosMs = releaseMs,
                bpm = targetBpm,
                exactMixSec = cand.overlapDurationMs / 1000.0,
                exactTrackPosSec = releaseMs / 1000.0,
            ),
        )
        val releaseSec = cand.overlapDurationMs / 1000.0
        val swapSec = swapOffsetMs / 1000.0
        val outPhraseEndMs = TrackSignalOps.straddledVocalPhraseEndMs(
            track = outTrack,
            lyrics = request.lyricsOut,
            pointMs = cand.swapMs,
            maxExtendMs = 4_000L,
        ) ?: TrackSignalOps.straddledVocalPhraseEndMs(
            track = outTrack,
            lyrics = request.lyricsOut,
            pointMs = cand.exitMs + (cand.overlapDurationMs * 0.60).toLong(),
            maxExtendMs = 4_000L,
        )
        val outVocalPresentAtSwap = TrackSignalOps.maxVocalInWindow(
            outTrack,
            (cand.swapMs - cand.barDurationMs / 2L).coerceAtLeast(0L),
            minOf(TrackSignalOps.safeOutEndMs(outTrack), cand.swapMs + cand.barDurationMs / 2L),
        )?.let { it >= TrackSignalOps.VOCAL_MID_LINE_THRESHOLD } == true
        val fallbackPhraseEndMs = if (outPhraseEndMs == null && outVocalPresentAtSwap && !recipe.isCut && cand.overlapBars >= 4) {
            val scanEnd = minOf(releaseMs - 500L, cand.swapMs + minOf(4_000L, cand.barDurationMs))
            val dipMs = if (scanEnd > cand.swapMs + 200L && outTrack.vocalPresence50fps.isNotEmpty()) {
                var bestMs = cand.swapMs + minOf(1_500L, scanEnd - cand.swapMs)
                var bestVal = Float.MAX_VALUE
                var t = cand.swapMs + 200L
                while (t <= scanEnd) {
                    val v = TrackSignalOps.vocalAtMs(outTrack, t)
                    if (v != null && v < bestVal) {
                        bestVal = v
                        bestMs = t
                    }
                    t += 40L
                }
                bestMs
            } else null
            dipMs ?: minOf(releaseMs - 500L, cand.swapMs + 1_200L).takeIf { it > cand.swapMs }
        } else null
        val outVocalReleaseSec = (outPhraseEndMs ?: fallbackPhraseEndMs)?.let { endMs ->
            ((endMs - cand.exitMs) / 1000.0).coerceIn(swapSec, releaseSec)
        }
        val inLeadMs = TrackSignalOps.firstLeadVocalMsWithLyrics(inTrack, request.lyricsIn)
        val stretchFactor = if (recipe.requiresBeatMatch && outTrack.bpm > 1.0 && targetBpm > 1.0) {
            (targetBpm / outTrack.bpm).coerceIn(0.75, 1.35)
        } else {
            1.0
        }
        val baseVocalEntrySec = if (inLeadMs != null && inLeadMs >= cand.entryMs) {
            (((inLeadMs - cand.entryMs) / 1000.0) / stretchFactor).coerceIn(0.0, releaseSec)
        } else {
            swapSec
        }
        val heldVocalEntrySec = if (outVocalReleaseSec != null && outVocalReleaseSec > baseVocalEntrySec &&
            outVocalReleaseSec < releaseSec - 0.12
        ) {
            minOf(releaseSec, maxOf(baseVocalEntrySec, outVocalReleaseSec + 0.08))
        } else {
            baseVocalEntrySec
        }

        val outBarMs = cand.barDurationMs
        val inBarMs = TrackSignalOps.barDurationMs(inTrack)
        val stemFit = if (recipe.requiresBeatMatch && request.djLevel != DjLevel.SUBTLE) {
            TrackSignalOps.localOverlapStemFit(
                outTrack = outTrack,
                inTrack = inTrack,
                exitMs = cand.exitMs,
                entryMs = cand.entryMs,
                overlapBars = cand.overlapBars,
                outBarMs = outBarMs,
                inBarMs = inBarMs,
                allowPitchMorph = true,
            )
        } else {
            null
        }
        val usePitchMorph = stemFit != null &&
            (stemFit.outgoingSemitones != 0 || stemFit.incomingSemitones != 0) &&
            stemFit.unshiftedScore < 0.45 &&
            stemFit.score >= stemFit.unshiftedScore + 0.25 &&
            stemFit.score >= 0.65
        val outPitchSemi = if (usePitchMorph) stemFit.outgoingSemitones else 0
        val inPitchSemi = if (usePitchMorph) stemFit.incomingSemitones else 0

        val recipeParams = buildMap<String, Double> {
            put("overlapBars", cand.overlapBars.toDouble())
            put("tempoDeltaPct", round3(tempoDeltaPct))
            if (outVocalReleaseSec != null) {
                put("outVocalReleaseSec", round3(outVocalReleaseSec))
                if (heldVocalEntrySec > baseVocalEntrySec + 1e-3) {
                    put("vocalEntrySec", round3(heldVocalEntrySec))
                }
            }
            if (outPitchSemi != 0) {
                put("outgoingSemitones", outPitchSemi.toDouble())
            }
        }

        val stems = if (request.preferNoStemVariant) emptySet() else recipe.requiredStems
        return TransitionPlanV1(
            planId = "plan-${request.generation}-${recipe.id}-${cand.exitMs}",
            generation = request.generation,
            outTrackId = outTrack.trackId,
            inTrackId = inTrack.trackId,
            outTitle = request.outTitle,
            inTitle = request.inTitle,
            djLevel = request.djLevel,
            geometry = cand.geometry,
            frozenExitMs = cand.exitMs,
            frozenEntryMs = cand.entryMs,
            swapDownbeatMs = cand.swapMs,
            overlapDurationMs = cand.overlapDurationMs,
            barDurationMs = cand.barDurationMs,
            tempoKnots = knots,
            recipeId = recipe.id,
            recipeName = recipe.displayName,
            recipeDescription = recipe.description,
            recipeParams = recipeParams,
            requiredStems = stems,
            hasNoStemVariant = recipe.hasNoStemVariant,
            placementReasons = winner.placementReasons,
            topScores = topScores,
            tasteAdjustment = round3(winner.tasteAdjustment),
            isLastResort = isLastResort,
            nextEligiblePhraseMs = nextEligiblePhraseMs,
            lastPhraseDownbeatMs = lastPhraseDownbeatMs,
            incomingKeyCamelot = inTrack.keyCamelot,
            outgoingPitchSemitones = outPitchSemi,
            incomingPitchSemitones = inPitchSemi,
        )
    }

    private fun pickPrimaryRefusal(refusals: List<Pair<RefusalReason, String>>): Pair<RefusalReason, String> {
        if (refusals.isEmpty()) {
            return RefusalReason.NO_ELIGIBLE_BOUNDARY to "No eligible transition candidate found"
        }
        return refusals.filter { it.first != RefusalReason.HARMONY_INCOMPATIBLE }.ifEmpty { refusals }.minBy { priorityOf(it.first) }
    }

    private fun priorityOf(reason: RefusalReason): Int {
        val idx = REFUSAL_PRIORITY.indexOf(reason)
        return if (idx >= 0) idx else REFUSAL_PRIORITY.size
    }

    private fun round3(v: Double): Double = ((v * 1000.0).toLong()) / 1000.0
}
