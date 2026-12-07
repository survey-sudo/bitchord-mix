package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The renderer budget must not suicide at half the remaining lead, and a live refusal
 * must not sit silent until a deadline.
 */
class Vc108RendererLivenessTest {
    private val pair = PairKey("out-A", "in-A")
    private val config = MixMachineConfig.DEFAULT
    private val frozenExitMs = 200_000L
    private val commitAtMs = frozenExitMs - config.commitLeadMs(2_000L)

    private fun plan() = TransitionPlanV1(
        planId = "plan-vc108",
        generation = 1L,
        outTrackId = pair.outTrackId,
        inTrackId = pair.inTrackId,
        djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.BRIDGE,
        frozenExitMs = frozenExitMs,
        frozenEntryMs = frozenExitMs - 16_000L,
        swapDownbeatMs = frozenExitMs,
        overlapDurationMs = 16_000L,
        barDurationMs = 2_000L,
        recipeId = "C1",
        recipeName = "vc108",
    )

    private fun preparing(): MixState.Preparing = MixState.Preparing(
        pair = pair,
        generation = 1L,
        djLevel = DjLevel.CLUB,
        plan = plan(),
        outAnalysisLevel = AnalysisLevel.FULL,
        inAnalysisLevel = AnalysisLevel.FULL,
        regionsReady = true,
        lastPositionMs = atLead(5_400L),
        isPlaying = true,
    )

    private fun atLead(remainingLeadMs: Long): Long = commitAtMs - remainingLeadMs

    private fun tick(state: MixState, remainingLeadMs: Long, elapsedMs: Long): MixState =
        MixMachine.reduce(
            state,
            MixEvent.Tick(atLead(remainingLeadMs), isPlaying = true, elapsedMs = elapsedMs),
            config,
        ).first

    @Test
    fun defaultsSeparateArmFloorFromComputeCap() {
        assertEquals(1_500L, config.minArmFloorMs)
        assertEquals(10_000L, config.rendererBuildComputeCapMs)
        assertEquals(45_000L, config.rendererPrepareDeadlineMs)
    }

    @Test
    fun buildStartingAt5400msLeadSurvives2700AndPromotesAt2000() {
        var state: MixState = tick(preparing(), remainingLeadMs = 5_400L, elapsedMs = 1_000L)
        state = MixMachine.reduce(state, MixEvent.RendererBuildStarted(1L, 1_000L), config).first
        assertEquals(1_000L, assertIs<MixState.Preparing>(state).buildStartMs)
        assertEquals(1_000L, assertIs<MixState.Preparing>(state).queuedSinceMs)

        state = tick(state, remainingLeadMs = 2_700L, elapsedMs = 1_000L + 2_700L)
        assertIs<MixState.Preparing>(state, "half the original lead must not kill the build")

        state = tick(state, remainingLeadMs = 2_000L, elapsedMs = 1_000L + 3_400L)
        assertIs<MixState.Preparing>(state)
        val ready = MixMachine.reduce(
            state,
            MixEvent.RendererPrepared("plan-vc108", 1L),
            config,
        ).first
        assertIs<MixState.Ready>(ready)
    }

    @Test
    fun stillUnbuiltUpgradeRequestsFloorAtTheArmFloorNotAtHalfLead() {
        var state: MixState = tick(preparing(), remainingLeadMs = 5_400L, elapsedMs = 1_000L)
        state = MixMachine.reduce(state, MixEvent.RendererBuildStarted(1L, 1_000L), config).first
        state = tick(state, remainingLeadMs = 1_600L, elapsedMs = 1_000L + 3_800L)
        assertIs<MixState.Preparing>(state)

        val (floor, effects) = MixMachine.reduce(
            state,
            MixEvent.Tick(atLead(1_500L), isPlaying = true, elapsedMs = 1_000L + 3_900L),
            config,
        )
        val pending = assertIs<MixState.Preparing>(floor)
        assertEquals(plan(), pending.floorFrom)
        val detail = effects.filterIsInstance<MixEffect.Emit>().first().telemetry.detail.orEmpty()
        assertTrue(detail.contains("remaining_lead_ms=1500"), detail)
        assertTrue(detail.contains("min_arm_floor_ms=1500"), detail)
        assertTrue(detail.contains("compute_cap_ms=10000"), detail)
        assertFalse(
            detail.contains("renderer_prepare_deadline_ms"),
            "arm-floor cut must not be reported as the 45s wall clock: $detail",
        )
    }

    @Test
    fun computeCapRequestsFloorAndRefusalDoesNotWait() {
        var state: MixState = tick(preparing(), remainingLeadMs = 30_000L, elapsedMs = 5_000L)
        state = MixMachine.reduce(state, MixEvent.RendererBuildStarted(1L, 5_000L), config).first
        val stillRunning = tick(state, remainingLeadMs = 30_000L, elapsedMs = 5_000L + 9_999L)
        assertIs<MixState.Preparing>(stillRunning)

        val (stuck, stuckEffects) = MixMachine.reduce(
            stillRunning,
            MixEvent.Tick(atLead(30_000L), isPlaying = true, elapsedMs = 5_000L + 10_000L),
            config,
        )
        assertEquals(plan(), assertIs<MixState.Preparing>(stuck).floorFrom)
        val detail = stuckEffects.filterIsInstance<MixEffect.Emit>().first().telemetry.detail.orEmpty()
        assertTrue(detail.contains("compute_cap_ms=10000"), detail)
        assertTrue(detail.contains("build_elapsed_ms=10000"), detail)
        assertFalse(detail.contains("renderer_prepare_deadline_ms=45000"), detail)

        val queuedOnly = tick(preparing(), remainingLeadMs = 30_000L, elapsedMs = 1_000L)
        val notYetBuilding = tick(queuedOnly, remainingLeadMs = 30_000L, elapsedMs = 1_000L + 10_000L)
        assertIs<MixState.Preparing>(
            notYetBuilding,
            "the compute cap stays inert until RendererBuildStarted",
        )

        val (refused, effects) = MixMachine.reduce(
            notYetBuilding,
            MixEvent.RendererBuildRefused(1L, "oom"),
            config,
        )
        val immediate = assertIs<MixState.Preparing>(refused)
        assertEquals(plan(), immediate.floorFrom)
        assertTrue(effects.filterIsInstance<MixEffect.Emit>().any { it.telemetry.detail?.contains("oom") == true })
        assertTrue(effects.any { it is MixEffect.StartPrepare && it.generation == 2L })
        assertTrue(effects.none { it is MixEffect.CancelPrepare }, "floor supersession retains already decoded PCM")

        val (stale, staleFx) = MixMachine.reduce(
            notYetBuilding,
            MixEvent.RendererBuildRefused(99L, "late"),
            config,
        )
        assertEquals(notYetBuilding, stale)
        assertTrue(staleFx.isEmpty())
    }
}
