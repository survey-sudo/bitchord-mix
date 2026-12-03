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
     * Allows cold streamed tracks time for download and analysis before terminalizing a
     * generation that never produces a usable plan.
     */
    val planlessPrepDeadlineMs: Long = 90_000L,
    /**
     * Overall wall-clock cap (ms) on a queued renderer build, measured from the queue stamp
     * (`queuedSinceMs`, stored as `rendererSinceMs`). Independent of remaining commit lead.
     * Lead must never shrink this budget: comparing elapsed queue time against a falling lead
     * fires at half the original window.
     */
    val rendererPrepareDeadlineMs: Long = 45_000L,
    /**
     * Arming cutoff (ms). A renderer that is still unbuilt is abandoned only once remaining
     * commit lead is at or below this floor, and only while some lead remains. Never abandon
     * because elapsed queue time has caught the falling lead.
     */
    val minArmFloorMs: Long = 1_500L,
    /**
     * Hard cap (ms) on native build compute, measured from the moment the build thread actually
     * starts ([MixEvent.RendererBuildStarted]). Does not apply before that stamp.
     */
    val rendererBuildComputeCapMs: Long = 10_000L,
    /**
     * Hard monotonic cap (ms) on preparation stages that are not renderer-eligible, from the first
     * elapsed observation. Bounds stages such as a frozen plan whose regions never arrive. Once a
     * renderer is eligible, [rendererPrepareDeadlineMs] governs its build; decoded stem plans with
     * a no-stem variant degrade to that bounded renderer path instead of being abandoned here.
     */
    val prepWallClockDeadlineMs: Long = 180_000L,
) {
    init {
        require(commitPointBars >= 1) { "commitPointBars must be >= 1, got $commitPointBars" }
        require(minCommitLeadMs >= 0L) { "minCommitLeadMs must be >= 0, got $minCommitLeadMs" }
        require(countdownToleranceMs >= 0L) { "countdownToleranceMs must be >= 0, got $countdownToleranceMs" }
        require(movedBannerDurationMs >= 0L) { "movedBannerDurationMs must be >= 0, got $movedBannerDurationMs" }
        require(remixMinLeadMs >= 0L) { "remixMinLeadMs must be >= 0, got $remixMinLeadMs" }
        require(planlessPrepDeadlineMs > 0L) { "planlessPrepDeadlineMs must be > 0, got $planlessPrepDeadlineMs" }
        require(rendererPrepareDeadlineMs > 0L) { "rendererPrepareDeadlineMs must be > 0, got $rendererPrepareDeadlineMs" }
        require(minArmFloorMs >= 0L) { "minArmFloorMs must be >= 0, got $minArmFloorMs" }
        require(rendererBuildComputeCapMs > 0L) { "rendererBuildComputeCapMs must be > 0, got $rendererBuildComputeCapMs" }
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
