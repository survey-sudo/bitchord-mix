package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1

internal fun requirePlanVerdict(verdict: MixVerdict, message: String? = null): TransitionPlanV1 = when (verdict) {
    is MixVerdict.Planned -> verdict.plan
    is MixVerdict.Floor -> verdict.plan ?: error("${message ?: "floor"} has no plan: ${verdict.detail}")
    is MixVerdict.AbstainGapless -> error("${message ?: "expected plan"} abstained ${verdict.reason}: ${verdict.detail}")
    is MixVerdict.ThermalDeferred -> error("${message ?: "expected plan"} thermally deferred ${verdict.reason}: ${verdict.detail}")
}

internal fun requireAbstainVerdict(verdict: MixVerdict, message: String? = null): MixVerdict.AbstainGapless = when (verdict) {
    is MixVerdict.AbstainGapless -> verdict
    is MixVerdict.Planned -> error("${message ?: "expected abstain"} planned ${verdict.plan.planId}")
    is MixVerdict.Floor -> error("${message ?: "expected abstain"} floored ${verdict.plan?.planId ?: verdict.detail}")
    is MixVerdict.ThermalDeferred -> error("${message ?: "expected abstain"} thermally deferred ${verdict.reason}")
}

internal fun verdictPlan(verdict: MixVerdict): TransitionPlanV1? = when (verdict) {
    is MixVerdict.Planned -> verdict.plan
    is MixVerdict.Floor -> verdict.plan
    is MixVerdict.AbstainGapless -> null
    is MixVerdict.ThermalDeferred -> null
}
