package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker

/** Diagnostic view of one pair's planning: every admitted candidate with its score parts. Host tools only. */
object PlanSurvey {
    data class Row(
        val technique: String,
        val recipeId: String,
        val total: Double,
        val fit: Double,
        val parts: Map<String, Double>,
        val exitMs: Long,
        val entryMs: Long,
        val overlapMs: Long,
    )

    data class Result(val rows: List<Row>, val generated: Int, val refusal: String?)

    fun explain(request: PlannerRequest, catalog: List<RecipeCatalogEntry> = BuiltInRecipeCatalog.entries): Result {
        val trace = PlanTrace()
        val generated = ClubEnginePlanner.generateCandidates(request, catalog, trace)
        val rows = MaestroJointRanker.scored(request, generated.candidates, trace).map { (plan, score) ->
            Row(plan.choreography?.technique?.name ?: plan.recipeId, plan.recipeId, score.total, score.fit, score.parts,
                plan.frozenExitMs, plan.frozenEntryMs, plan.overlapDurationMs)
        }
        return Result(rows, generated.candidates.size,
            if (rows.isEmpty()) (generated.refusalDetail ?: trace.detail(request)) else null)
    }
}
