package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixEffect
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * vc104 PR-4 objective 4 (`ClubCraft` EQ-imitation rule): when SCNet stems miss the
 * `commitLead + 2 s` deadline (or a memory guard skips stems) on a beatmatchable LOOP pair
 * (`F_LOOP_CARRY` / `C5`), the runtime must degrade to the SAME plan's no-stem variant — the
 * recipe's All-Pass LR4 3-band isolator + mid-side vocal pocket dip compiled onto the
 * single-clock native renderer — and must never collapse to `S5`, unbeatmatched `S4`, or the
 * Classic ExoPlayer crossfade.
 */
class Vc104LoopStemDeadlineTest {

    /** JUnit-4 stand-in for `kotlin.test.assertIs` (app tests run on JUnit, not kotlin-test). */
    private inline fun <reified T> assertIs(value: Any?): T {
        assertTrue("expected ${T::class.simpleName}, got ${value?.let { it::class.simpleName }}", value is T)
        return value as T
    }

    private val pair = PairKey(outTrackId = "out-loop", inTrackId = "in-loop")
    private val config = MixMachineConfig.DEFAULT
    private val frozenExitMs = 200_000L
    private val barMs = 2_000L
    private val commitAtMs = frozenExitMs - config.commitLeadMs(barMs)
    private val deadlineMs = commitAtMs - 6_000L

    private fun loopPlan(): TransitionPlanV1 = TransitionPlanV1(
        planId = "plan-vc104-loop-carry",
        generation = 1L,
        outTrackId = pair.outTrackId,
        inTrackId = pair.inTrackId,
        djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.LOOP,
        frozenExitMs = frozenExitMs,
        frozenEntryMs = frozenExitMs - 16_000L,
        swapDownbeatMs = frozenExitMs,
        overlapDurationMs = 16_000L,
        barDurationMs = barMs,
        recipeId = "C5",
        recipeName = "Loop extend",
        requiredStems = setOf(DeckStemRequirement(DeckTarget.OUT, StemKind.BASS)),
        hasNoStemVariant = true,
    )

    private fun preparing(positionMs: Long): MixState.Preparing = MixState.Preparing(
        pair = pair,
        generation = 1L,
        djLevel = DjLevel.CLUB,
        plan = loopPlan(),
        regionsReady = true,
        stemsReady = false,
        stemsRequired = 1,
        stemsCompleted = 0,
        rendererPrepared = false,
        usingNoStemVariant = false,
        preferNoStemVariant = false,
        lastPositionMs = positionMs,
    )

    @Test
    fun stemDeadlinePreservesBeatmatchedLoopGeometryWithoutClassicCollapse() {
        // One millisecond before the deadline: still waiting for SCNet, nothing degraded yet.
        val early = MixMachine.reduce(preparing(deadlineMs - 1L), MixEvent.Tick(deadlineMs - 1L, true, elapsedMs = 1_000L), config)
        assertFalse(assertIs<MixState.Preparing>(early.first).usingNoStemVariant)
        assertTrue(early.second.none { it is MixEffect.PrepareRenderer })

        // At frozenExitMs - commitLead - 2s: degrade IN PLACE to the same plan's no-stem variant.
        val (degraded, effects) = MixMachine.reduce(
            preparing(deadlineMs), MixEvent.Tick(deadlineMs, true, elapsedMs = 1_001L), config,
        )
        val after = assertIs<MixState.Preparing>(degraded)
        assertTrue("the no-stem variant must be armed at the deadline", after.usingNoStemVariant)
        assertEquals(0, after.stemsRequired)

        // EXACT SAME beatmatched move geometry, including LOOP: plan identity and recipe are kept.
        assertEquals(loopPlan().planId, after.plan?.planId)
        assertEquals(TransitionGeometry.LOOP, after.plan?.geometry)
        assertEquals("C5", after.plan?.recipeId)
        assertEquals(frozenExitMs, after.plan?.frozenExitMs)
        assertEquals(16_000L, after.plan?.overlapDurationMs)

        // The renderer request is for the same LOOP plan compiled no-stem — not a re-plan.
        assertEquals(
            listOf(MixEffect.PrepareRenderer(loopPlan().planId, 1L, useNoStemVariant = true)),
            effects.filterIsInstance<MixEffect.PrepareRenderer>(),
        )
        // No cowardly collapse: no cancel, no retire, no failed/classic path.
        assertTrue(effects.none { it is MixEffect.CancelPrepare })
        assertTrue(effects.none { it is MixEffect.Retire })
        assertFalse(degraded is MixState.Failed)

        // Preparing that no-stem renderer promotes to Ready with the LOOP plan untouched.
        val (ready, _) = MixMachine.reduce(
            after, MixEvent.RendererPrepared(loopPlan().planId, 1L, usedNoStemVariant = true), config,
        )
        val readyState = assertIs<MixState.Ready>(ready)
        assertEquals(TransitionGeometry.LOOP, readyState.plan.geometry)
        assertEquals(loopPlan().planId, readyState.plan.planId)
        assertTrue(readyState.usingNoStemVariant)
    }

    @Test
    fun missedCommitWithLaggingStemsBuildsLoopNoStemInPlace() {
        // Commit lead already spent but the exit not yet reached: handleMissedCommit case 1 must
        // still build the SAME LOOP plan's no-stem variant instead of moving or failing.
        val positionMs = commitAtMs + 500L
        val (after, effects) = MixMachine.reduce(
            preparing(positionMs), MixEvent.Tick(positionMs, true, elapsedMs = 2_000L), config,
        )
        val preparingAfter = assertIs<MixState.Preparing>(after)
        assertTrue(preparingAfter.usingNoStemVariant)
        assertEquals(TransitionGeometry.LOOP, preparingAfter.plan?.geometry)
        assertEquals(loopPlan().planId, preparingAfter.plan?.planId)
        assertEquals(
            listOf(MixEffect.PrepareRenderer(loopPlan().planId, 1L, useNoStemVariant = true)),
            effects.filterIsInstance<MixEffect.PrepareRenderer>(),
        )
        assertFalse(after is MixState.Failed)
        assertFalse(after is MixState.Moved)
    }
}
