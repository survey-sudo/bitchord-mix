package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.roundToLong

/** Recompile and re-probe this geometry before use; the original report cannot verify a new timeline. */
fun compressedFourBarPlan(plan: TransitionPlanV1): TransitionPlanV1 {
    val duration = minOf(plan.overlapDurationMs, 4 * plan.barDurationMs)
    if (duration == plan.overlapDurationMs) return plan
    val scale = duration.toDouble() / plan.overlapDurationMs
    fun time(ms: Long): Long = (ms * scale).roundToLong().coerceIn(0, duration)
    val move = plan.choreography
    return plan.copy(
        planId = "${plan.planId}:four-bars",
        overlapDurationMs = duration,
        swapDownbeatMs = plan.frozenExitMs + time(plan.swapDownbeatMs - plan.frozenExitMs),
        tempoKnots = emptyList(),
        recipeParams = plan.recipeParams.mapValues { (key, value) ->
            if (key == "incomingHoldSec") value * scale else value
        },
        choreography = move?.copy(
            approachSeconds = move.approachSeconds * scale,
            incomingVocalDelayMs = time(move.incomingVocalDelayMs),
            outgoingVocalMuteMs = move.outgoingVocalMuteMs?.let(::time),
            bassEdges = move.bassEdges?.map { it.copy(mixMs = time(it.mixMs)) },
            bedCarry = move.bedCarry?.let { it.copy(startMixMs = time(it.startMixMs)) },
            tempoGlide = move.tempoGlide?.let { it.copy(approachSeconds = it.approachSeconds * scale) },
        ),
        acousticVerification = null,
    )
}
