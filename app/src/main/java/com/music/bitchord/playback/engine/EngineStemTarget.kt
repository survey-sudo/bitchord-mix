package com.music.bitchord.playback.engine

import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachineConfig

/** A variant of an admitted recipe has a different deadline from a newly ranked placement. */
internal class EngineStemTarget private constructor(
    private val dry: TransitionPlanV1,
    val samePlan: Boolean,
    val recipeId: String,
    val exitMs: Long,
    val entryMs: Long,
    val overlapMs: Long,
) {
    companion object {
        fun from(plan: TransitionPlanV1, dryVariant: Boolean): EngineStemTarget? {
            if (plan.requiredStems.isNotEmpty()) {
                if (!dryVariant) return null
                return EngineStemTarget(plan, true, plan.recipeId, plan.frozenExitMs, plan.frozenEntryMs, plan.overlapDurationMs)
            }
            if (plan.isFloor) return null
            val hint = plan.candidateEvidence?.assumed?.firstOrNull() ?: return null
            if (!hint.needsStems || hint.stemsReady != false || hint.exitMs < 0 || hint.entryMs < 0 || hint.overlapMs <= 0) return null
            return EngineStemTarget(plan, false, hint.recipeId, hint.exitMs, hint.entryMs, hint.overlapMs)
        }
    }

    fun deadlineMs(replacement: TransitionPlanV1? = null): Long = if (samePlan)
        dry.frozenExitMs - MixMachineConfig.DEFAULT.commitLeadMs(dry.barDurationMs)
    else MixMachine.fullUpgradeDeadlineMs(dry, replacement ?: dry.copy(frozenExitMs = exitMs))

    /** Plan IDs do not encode renderer variants. Require actual attachments and the same clocks. */
    fun accepts(plan: TransitionPlanV1): Boolean =
        plan.generation == dry.generation && plan.outTrackId == dry.outTrackId && plan.inTrackId == dry.inTrackId &&
            plan.recipeId == recipeId && plan.frozenExitMs == exitMs && plan.frozenEntryMs == entryMs &&
            plan.overlapDurationMs == overlapMs && plan.requiredStems.isNotEmpty() &&
            plan.attachedStems?.containsAll(plan.requiredStems) == true &&
            (!samePlan || (plan.planId == dry.planId && plan.requiredStems == dry.requiredStems &&
                plan.swapDownbeatMs == dry.swapDownbeatMs && plan.tempoKnots == dry.tempoKnots))
}
