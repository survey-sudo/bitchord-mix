package com.music.bitchord.djmix.core.contracts

/**
 * Closed, total verdict for one ordered pair (master plan Batch 7C).
 *
 * Every planning/engine outcome is exactly one of these four tiers. An empty or null
 * plan is unrepresentable: musical abstention is [AbstainGapless] with a typed reason,
 * hardware thermal pause is [ThermalDeferred], and routine fallbacks are a real
 * [Floor] (the engine's native equal-power crossfade when [Floor.plan] is null).
 */
sealed interface MixVerdict {
    /** Stable wire/report name matching the master plan's tier names. */
    val tier: String

    /** Creative transition verified mode-legal and acoustically clean. */
    data class Planned(val plan: TransitionPlanV1) : MixVerdict {
        override val tier: String get() = "PLANNED"
    }

    /**
     * Safe musical floor without beat-stretching risk: a dry/gridless/last-resort floor
     * plan, or (when [plan] is null) the engine's native equal-power fallback crossfade.
     */
    data class Floor(
        val plan: TransitionPlanV1? = null,
        val detail: String = "",
    ) : MixVerdict {
        override val tier: String get() = "FLOOR"
    }

    /** No overlap plan: intentional gapless abstention, with the typed cause. */
    data class AbstainGapless(
        val reason: RefusalReason,
        val detail: String = "",
    ) : MixVerdict {
        override val tier: String get() = "ABSTAIN_GAPLESS"
    }

    /** Hardware thermal gate paused preparation; no plan is attempted. */
    data class ThermalDeferred(
        val reason: RefusalReason = RefusalReason.THERMAL_THROTTLED,
        val detail: String = "",
    ) : MixVerdict {
        override val tier: String get() = "THERMAL_DEFERRED"
    }
}
