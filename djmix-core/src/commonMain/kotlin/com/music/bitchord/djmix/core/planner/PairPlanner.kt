package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionPortfolio
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TempoKnot
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.DeckTarget
import kotlin.math.floor
import kotlin.math.abs
import kotlin.math.roundToLong
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker

/** Qualifies and ranks one musical move pool for every energy setting. */
object PairPlanner {
    internal fun tasteAdjustment(request: PlannerRequest, recipeId: String): Double =
        request.tasteWeights[recipeId]?.takeIf { it.isFinite() }
            ?.coerceIn(-com.music.bitchord.djmix.core.learning.TasteModel.MAX_WEIGHT,
                com.music.bitchord.djmix.core.learning.TasteModel.MAX_WEIGHT) ?: 0.0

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
        val generated = ClubEnginePlanner.generateCandidates(request, catalog, trace)
        val candidates = MaestroJointRanker.rank(request, generated.candidates, limit, trace)
        val detail = trace.detail(request)
        val portfolio = if (candidates.isNotEmpty()) TransitionPortfolio(candidates)
        else generated.copy(candidates = emptyList(), refusalDetail = generated.refusalDetail ?: detail)
        return portfolio to detail
    }

    /** A dry Club-engine floor at the already chosen musical moment. Never reranks the refused move. */
    fun planFloor(request: PlannerRequest, anchor: TransitionPlanV1): MixOutcome<TransitionPlanV1> {
        val out = request.outTrack
        val incoming = request.inTrack
        if (!out.isUsable || !incoming.isUsable) return MixOutcome.Refused(RefusalReason.WAITING_ON_ANALYSIS)
        if (anchor.outTrackId != out.trackId || anchor.inTrackId != incoming.trackId) {
            return MixOutcome.Refused(RefusalReason.QUEUE_CHANGED, "floor_pair_mismatch")
        }
        fun allowed(technique: DjTechnique): Boolean = BuiltInRecipeCatalog.byId(technique.trueDjRecipeId)?.let {
            it.enabled && it.id !in request.excludedRecipeIds
        } == true
        val shared = TempoBridgePlanner.sharedGlide(out.bpm, incoming.bpm)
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
            outgoingPitchSemitones = 0, incomingPitchSemitones = 0, isFloor = true, isLastResort = false,
            placementReasons = listOf("floor_after:${anchor.recipeId}", "same_exit_and_entry"),
        )
        return MixOutcome.Ok(MusicalEventAlignment.freeze(plan, out, incoming))
    }

    /** Select an anchor once, then build a different native floor instead of retrying that plan. */
    fun planLastResortMusicalExit(request: PlannerRequest): MixOutcome<TransitionPlanV1> {
        if (!request.outTrack.isUsable || !request.inTrack.isUsable) return MixOutcome.Refused(RefusalReason.WAITING_ON_ANALYSIS)
        val anchor = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates.firstOrNull()
            ?: run {
                // A musical floor must remain reachable even when every creative recipe was excluded.
                val out = request.outTrack
                val incoming = request.inTrack
                val bar = TrackSignalOps.barDurationMs(out)
                val minimum = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS,
                    request.minExitMs ?: 0L, TrackSignalOps.exitFloorMs(out),
                    (TrackSignalOps.safeOutEndMs(out) * .62).toLong(), request.outDecodeRangeMs?.startMs ?: 0L)
                val end = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550L - bar
                val phrases = out.structure.phrases.map { it.timeMs }.filter { it in minimum..end }
                val exit = phrases.ifEmpty { out.downbeatsMs.filter { it in minimum..end } }
                    .minByOrNull { abs(it - out.durationMs * .82) }
                    ?: return MixOutcome.Refused(RefusalReason.NO_ELIGIBLE_BOUNDARY, "floor_exit_unavailable")
                val cueFloor = maxOf(incoming.silentIntroEndMs, incoming.recommendedCueInMs, request.inDecodeRangeMs?.startMs ?: 0L)
                val entries = incoming.structure.phrases.map { it.timeMs } + incoming.downbeatsMs
                val cue = entries.filter { it >= cueFloor && TrackSignalOps.entryAllowed(incoming, it, false) }.minOrNull()
                    ?: return MixOutcome.Refused(RefusalReason.NO_ELIGIBLE_BOUNDARY, "floor_cue_unavailable")
                TransitionPlanV1(planId = "floor-anchor-${request.generation}", generation = request.generation,
                    outTrackId = out.trackId, inTrackId = incoming.trackId, outTitle = request.outTitle, inTitle = request.inTitle,
                    djLevel = request.djLevel, mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
                    frozenExitMs = exit, frozenEntryMs = cue, swapDownbeatMs = exit + 8 * bar,
                    overlapDurationMs = 16 * bar, barDurationMs = bar, recipeId = "S1", recipeName = "Floor anchor")
            }
        return planFloor(request, anchor)
    }
}
