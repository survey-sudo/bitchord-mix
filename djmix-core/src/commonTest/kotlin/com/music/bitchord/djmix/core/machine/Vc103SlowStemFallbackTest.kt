package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * vc103 Phase 2D: slow SCNet stems must never fall back to Classic ExoPlayer. Two seconds
 * before the commit deadline the machine arms the native beat-matched no-stem variant.
 */
class Vc103SlowStemFallbackTest {

    private val pair = PairKey(outTrackId = "out-vc103", inTrackId = "in-vc103")
    private val config = MixMachineConfig.DEFAULT
    private val frozenExitMs = 180_000L
    private val barMs = 2_000L
    private val commitAtMs = frozenExitMs - config.commitLeadMs(barMs) // 172_000L
    private val triggerAtMs = commitAtMs - 2_000L // 170_000L

    private fun stemPlan(): TransitionPlanV1 = TransitionPlanV1(
        planId = "plan-vc103-slow-stems",
        generation = 1L,
        outTrackId = pair.outTrackId,
        inTrackId = pair.inTrackId,
        djLevel = DjLevel.FESTIVAL,
        geometry = TransitionGeometry.BRIDGE,
        frozenExitMs = frozenExitMs,
        frozenEntryMs = frozenExitMs - 16_000L,
        swapDownbeatMs = frozenExitMs,
        overlapDurationMs = 16_000L,
        barDurationMs = barMs,
        recipeId = "C1",
        recipeName = "Drum swap",
        requiredStems = setOf(DeckStemRequirement(DeckTarget.IN, StemKind.DRUMS)),
        hasNoStemVariant = true,
    )

    private fun preparing(): MixState.Preparing = MixState.Preparing(
        pair = pair,
        generation = 1L,
        djLevel = DjLevel.FESTIVAL,
        plan = stemPlan(),
        regionsReady = true,
        stemsReady = false,
        stemsRequired = 1,
        stemsCompleted = 0,
        rendererPrepared = false,
        usingNoStemVariant = false,
        preferNoStemVariant = false,
        lastPositionMs = triggerAtMs - 1L,
    )

    @Test
    fun slowStemsArmNoStemVariantTwoSecondsBeforeCommit() {
        // One millisecond early: still waiting for SCNet, no renderer request yet.
        val early = MixMachine.reduce(preparing(), MixEvent.Tick(triggerAtMs - 1L, true, elapsedMs = 1_000L), config)
        assertFalse(assertIs<MixState.Preparing>(early.first).usingNoStemVariant)
        assertTrue(early.second.none { it is MixEffect.PrepareRenderer })

        // Exactly frozenExitMs - commitLeadMs - 2_000L: arm the native no-stem renderer.
        val (degraded, effects) = MixMachine.reduce(
            preparing(), MixEvent.Tick(triggerAtMs, true, elapsedMs = 1_001L), config,
        )
        val preparingAfter = assertIs<MixState.Preparing>(degraded)
        assertTrue(preparingAfter.usingNoStemVariant, "must switch to useNoStemVariant = true at $triggerAtMs")
        assertEquals(0, preparingAfter.stemsRequired)
        assertEquals(
            listOf(MixEffect.PrepareRenderer(stemPlan().planId, 1L, useNoStemVariant = true)),
            effects.filterIsInstance<MixEffect.PrepareRenderer>(),
        )

        // Late stems must not revert the already armed no-stem path.
        val lateStems = MixMachine.reduce(
            degraded, MixEvent.StemsReady(stemPlan().planId, 1L, 1, 1), config,
        ).first
        assertTrue(assertIs<MixState.Preparing>(lateStems).usingNoStemVariant)
    }
}
