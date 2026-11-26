package com.music.bitchord.djmix.core.machine

import kotlinx.serialization.Serializable

/**
 * Pure configuration constants for [MixMachine], serving as the single source of truth
 * for commit lead, countdown tolerance, moved-banner duration, and remix cutoff.
 */
@Serializable
data class MixMachineConfig(
    /** Number of bars before frozen exit at which the pair must be READY to arm. */
    val commitPointBars: Int = 4,
    /** Minimum commit lead in milliseconds before the frozen exit. */
    val minCommitLeadMs: Long = 6_000L,
    /** Tolerance window (ms) around countdown 0 within which firing is triggered cleanly. */
    val countdownToleranceMs: Long = 50L,
    /** Duration (ms) for which the MOVED chip message is displayed before switching to READY text. */
    val movedBannerDurationMs: Long = 3_000L,
    /** Minimum remaining lead (ms) required before frozen exit to permit "Try another mix". */
    val remixMinLeadMs: Long = 20_000L,
    /**
     * Monotonic wall-clock cap (ms) on an admitted generation that never receives a plan.
     * Measured from the first elapsed observation of the planless stage, never refreshed by later
     * ticks, so retries and a frozen playhead cannot extend it. One adapter tick of slack.
     *
     * 8s is the spec's initial upper bound for the analysis wait on the real call path
     * (`PairPreparer.executePipeline` requests analysis and returns; this deadline is what
     * terminalizes the generation if analysis never produces a usable plan). Tune from phone
     * measurements, not from synthetic runs.
     */
    val planlessPrepDeadlineMs: Long = 8_000L,
    /**
     * Monotonic budget (ms) for an already-requested renderer build, from the first tick where the
     * generation became renderer-eligible. The remaining commit lead may only SHORTEN it.
     */
    val rendererPrepareDeadlineMs: Long = 4_000L,
    /**
     * Hard monotonic cap (ms) on one admitted preparation generation, from its first elapsed
     * observation. Bounds stages that are neither planless nor renderer-eligible (for example a
     * frozen plan whose regions never arrive), where a far cue or a frozen playhead would otherwise
     * leave PREPARING unbounded.
     */
    val prepWallClockDeadlineMs: Long = 40_000L,
) {
    init {
        require(commitPointBars >= 1) { "commitPointBars must be >= 1, got $commitPointBars" }
        require(minCommitLeadMs >= 0L) { "minCommitLeadMs must be >= 0, got $minCommitLeadMs" }
        require(countdownToleranceMs >= 0L) { "countdownToleranceMs must be >= 0, got $countdownToleranceMs" }
        require(movedBannerDurationMs >= 0L) { "movedBannerDurationMs must be >= 0, got $movedBannerDurationMs" }
        require(remixMinLeadMs >= 0L) { "remixMinLeadMs must be >= 0, got $remixMinLeadMs" }
        require(planlessPrepDeadlineMs > 0L) { "planlessPrepDeadlineMs must be > 0, got $planlessPrepDeadlineMs" }
        require(rendererPrepareDeadlineMs > 0L) { "rendererPrepareDeadlineMs must be > 0, got $rendererPrepareDeadlineMs" }
        require(prepWallClockDeadlineMs >= planlessPrepDeadlineMs) {
            "prepWallClockDeadlineMs ($prepWallClockDeadlineMs) must be >= planlessPrepDeadlineMs ($planlessPrepDeadlineMs)"
        }
    }

    /** Commit lead before the frozen exit in milliseconds for [barDurationMs]. */
    fun commitLeadMs(barDurationMs: Long): Long =
        maxOf(commitPointBars * barDurationMs, minCommitLeadMs)

    companion object {
        /** Default AE3 state-machine configuration. */
        val DEFAULT: MixMachineConfig = MixMachineConfig()
    }
}
