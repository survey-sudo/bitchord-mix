package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.RefusalReason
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

    data class Result(
        val rows: List<Row>,
        val generated: Int,
        val refusal: String?,
        val evaluatedPlacements: Int = 0,
        val verdict: MixVerdict,
        /** Full plan trace (including the hook funnel), rendered after scoring so rank outcomes are included.
         * Present on success as well as refusal: a winning non-hook plan still records why the hook move was absent. */
        val trace: String = "",
    )

    fun explain(request: PlannerRequest, catalog: List<RecipeCatalogEntry> = BuiltInRecipeCatalog.entries): Result {
        val trace = PlanTrace()
        val stats = ClubEnginePlanner.SearchStats()
        val generated = ClubEnginePlanner.generateCandidates(request, catalog, trace, stats)
        val strictScored = MaestroJointRanker.scored(request, generated.candidates, trace)
        // Same second pass as production (PairPlanner): a relaxed-evidence MARRIED stand-in
        // for an unearned sub-two-bar wide-tier swap leads the rows when it stands in, so
        // the survey winner is the winner the app would play. Strict rows follow unchanged.
        val strictWinner = strictScored.firstOrNull()
        val standIn = strictWinner?.let { (plan, score) ->
            PairPlanner.relaxedMarriedStandIn(request, catalog, generated.candidates, plan, score.parts)
                ?.let { MaestroJointRanker.scored(request, it, trace).firstOrNull() }
                ?.takeIf { (_, replacement) ->
                    PairPlanner.prefersStandIn(plan, score.total, replacement.total)
                }
        }
        val scored = if (standIn != null) listOf(standIn) + strictScored else strictScored
        val rows = scored.map { (plan, score) ->
            val move = plan.choreography
            val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
            val finish = if (move?.nativeDrop == true) plan.outgoingRhythmAt(strike) else
                plan.outgoingRhythmAt(plan.overlapDurationMs.toDouble())
            // Source positions distinguish the solo preparation start from the
            // audible handover; flags measure real loop geometry, not its name.
            val geometry = mapOf(
                "activeOutMs" to plan.outgoingAt(plan.approachMs).toDouble(),
                "outStrikeMs" to (plan.recipeParams[MusicalEventAlignment.OUT_SOURCE_MS] ?: plan.outgoingRhythmAt(strike).toDouble()),
                "inStrikeMs" to with(MaestroJointRanker) { plan.incomingStrikeMs() },
                "outFinishMs" to finish.toDouble(),
                "outLoop" to (if (move?.outgoingLoopStartSec != null) 1.0 else 0.0),
                "inLoop" to (if (move?.incomingLoopStartSec != null) 1.0 else 0.0),
                "naturalFade" to (if (plan.recipeParams["naturalFadeOut"] == 1.0) 1.0 else 0.0),
                "longSweep" to (if (move?.longSweep == true) 1.0 else 0.0),
                "keyMask" to if (move?.craft?.mask?.keyClash == true) 1.0 else 0.0,
                "grooveMask" to if (move?.craft?.mask?.grooveClash == true) 1.0 else 0.0,
                "vocalMask" to if (move?.craft?.mask?.vocalClash == true) 1.0 else 0.0,
                "teaseBars" to (move?.craft?.teaseBars?.toDouble() ?: 0.0),
                "carryBars" to (move?.craft?.carryBars?.toDouble() ?: 0.0),
            )
            Row(move?.craft?.move?.name ?: move?.technique?.name ?: plan.recipeId, plan.recipeId, score.total, score.fit, score.parts + geometry,
                plan.frozenExitMs, plan.frozenEntryMs, plan.overlapDurationMs)
        }
        val refusal = if (rows.isEmpty()) {
            val detail = generated.refusalDetail ?: trace.detail(request)
            val reason = generated.refusalReason?.name
            when {
                reason != null && !detail.isNullOrBlank() -> "$reason:$detail"
                reason != null -> reason
                else -> detail
            }
        } else null
        val top = scored.firstOrNull()?.first
        val verdict = when {
            top == null -> MixVerdict.AbstainGapless(
                generated.refusalReason ?: RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                generated.refusalDetail ?: trace.detail(request),
            )
            top.isFloor -> MixVerdict.Floor(top)
            else -> MixVerdict.Planned(top)
        }
        return Result(rows, generated.candidates.size, refusal, stats.evaluatedPlacements, verdict,
            trace.detail(request))
    }
}
