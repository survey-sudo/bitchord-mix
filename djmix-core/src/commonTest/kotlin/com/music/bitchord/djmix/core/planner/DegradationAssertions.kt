package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.test.assertTrue

/** Level name as the planner writes it into a degradation note ("Degraded from Festival to Club"). */
internal fun DjLevel.noteLabel(): String = name.lowercase().replaceFirstChar { it.uppercase() }

/**
 * The mode policy tests were written when a level with nothing to play could only refuse. The planner now walks
 * FESTIVAL -> CLUB -> SUBTLE instead, so what those policies still guarantee is: a plan is never *labelled*
 * with a level it does not belong to. Either the request is refused, or the plan was planned at a strictly lower
 * level, says so, and is legal at that level.
 */
internal fun assertRefusedOrDegraded(outcome: MixOutcome<TransitionPlanV1>, requested: DjLevel, message: String = "") {
    val plan = (outcome as? MixOutcome.Ok<TransitionPlanV1>)?.value ?: return
    assertDegraded(plan, requested, message)
}

internal fun assertDegraded(plan: TransitionPlanV1, requested: DjLevel, message: String = "") {
    assertTrue(plan.djLevel.ordinal < requested.ordinal, "$message: planned at ${plan.djLevel}, not below $requested")
    assertTrue(plan.placementReasons.any { it.startsWith("Degraded from ${requested.noteLabel()}") },
        "$message: missing degradation note in ${plan.placementReasons}")
    val refusal = ForbiddenFxGuard.modeRefusal(plan.djLevel, plan.recipeId, plan.choreography?.technique)
    assertTrue(refusal == null, "$message: ${plan.recipeId} is not legal at ${plan.djLevel}: $refusal")
}
