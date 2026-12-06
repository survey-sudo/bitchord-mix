package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionPortfolio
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
    ): TransitionPortfolio {
        val limit = maxCandidates.coerceIn(0, 3)
        if (limit == 0) return TransitionPortfolio(emptyList())
        val trace = PlanTrace()
        val generated = ClubEnginePlanner.generateCandidates(request, catalog, trace)
        val candidates = MaestroJointRanker.rank(request, generated.candidates, limit, trace)
        return if (candidates.isNotEmpty()) TransitionPortfolio(candidates)
        else generated.copy(candidates = emptyList(), refusalDetail = generated.refusalDetail ?: trace.detail(request))
    }

    /** Compatibility entry point: compact and unbridgeable placements already share the normal gates. */
    fun planLastResortMusicalExit(request: PlannerRequest): MixOutcome<TransitionPlanV1> = plan(request)
}
