package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.djmix.core.machine.RendererTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MixExecutorRefusalStampTest {

    private fun plan(generation: Long) = TransitionPlanV1(
        planId = "plan-$generation", generation = generation, outTrackId = "out", inTrackId = "in",
        djLevel = DjLevel.SUBTLE, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 10_000L,
        frozenEntryMs = 2_000L, swapDownbeatMs = 10_500L, overlapDurationMs = 1_000L, barDurationMs = 500L,
        recipeId = "S1", recipeName = "S1",
    )

    private fun rejectedPlan(generation: Long) = plan(generation).copy(
        acousticVerification = AcousticVerificationReport(
            gates = emptyMap(), metrics = emptyMap(), source = AcousticProbeSource.NATIVE_PCM,
            verdict = AcousticVerdict.FAILED,
            hardDefects = setOf(AcousticHardDefect.NON_FINITE_PCM),
        ),
    )

    private fun adapter() = object : MixDeckAdapter {
        override fun startPrepare(pair: PairKey, generation: Long, djLevel: DjLevel, positionMs: Long, minExitMs: Long?, preferNoStemVariant: Boolean, excludedRecipeIds: Set<String>) = Unit
        override fun cancelPrepare(generation: Long) = Unit
        override fun prepareRendererOffThread(planId: String, generation: Long, useNoStemVariant: Boolean) = Unit
        override fun armTransition(planId: String, generation: Long, atMs: Long, btLatencyOffsetMs: Long) = Unit
        override fun disarmTransition(planId: String, generation: Long) = Unit
        override fun startTransition(planId: String, generation: Long) = Unit
        override fun pauseBothInSync(generation: Long, byUser: Boolean) = Unit
        override fun resumeBothInSync(generation: Long) = Unit
        override fun retireDeck(deck: DeckTarget, generation: Long, preserveSurvivor: Boolean) = Unit
        override fun completeHandover(planId: String, generation: Long) = Unit
    }

    @Test
    fun rejectedPreparedForwardsPlanIdVariantRevisionAndTier() {
        val executor = MixExecutor(adapter())
        try {
            val refused = executor.refusalForRejectedPrepared(
                MixEvent.RendererPrepared(
                    planId = "plan-7", generation = 7L, usedNoStemVariant = true,
                    tier = RendererTier.HERO_TIER1, verifiedPlan = rejectedPlan(7L), variantRevision = 3L,
                ),
            )
            assertEquals(7L, refused?.generation)
            assertTrue(refused?.reason.orEmpty().startsWith("native_acoustic_report_missing_or_failed:"))
            assertEquals("plan-7", refused?.planId)
            assertEquals(3L, refused?.variantRevision)
            assertEquals(RendererTier.HERO_TIER1, refused?.tier)
        } finally {
            executor.close()
        }
    }

    @Test
    fun forwardedStampsMakeStaleRejectedBuildInertInMachine() {
        val config = MixMachineConfig.DEFAULT
        var state: MixState = MixState.Idle(generation = 7L)
        state = MixMachine.reduce(state, MixEvent.NextKnown(PairKey("out", "in")), config).first
        val generation = state.generation
        state = MixMachine.reduce(state, MixEvent.PlanFrozen(plan(generation), generation), config).first
        assertTrue("plan must freeze for the stamp guard to engage", state is MixState.Preparing && state.plan != null)
        val executor = MixExecutor(adapter())
        try {
            val stale = executor.refusalForRejectedPrepared(
                MixEvent.RendererPrepared(
                    planId = (state.plan?.planId ?: "plan-$generation"), generation = generation,
                    tier = RendererTier.SAFE_TIER0, verifiedPlan = rejectedPlan(generation), variantRevision = 2L,
                ),
            )!!
            val (afterStale, staleEffects) = MixMachine.reduce(state, stale, config)
            assertTrue("stale stamped refusal must stay inert", afterStale is MixState.Preparing)
            assertTrue(staleEffects.isEmpty())

            val current = executor.refusalForRejectedPrepared(
                MixEvent.RendererPrepared(
                    planId = (state.plan?.planId ?: "plan-$generation"), generation = generation,
                    tier = RendererTier.SAFE_TIER0, verifiedPlan = rejectedPlan(generation),
                    variantRevision = (state as? MixState.Preparing)?.variantRevision,
                ),
            )!!
            assertEquals((state as MixState.Preparing).variantRevision, current.variantRevision)
            assertEquals(state.plan?.planId, current.planId)
            val (afterCurrent, _) = MixMachine.reduce(state, current, config)
            assertTrue("current stamped refusal must terminalize", afterCurrent is MixState.Failed)
        } finally {
            executor.close()
        }
    }

    @Test
    fun unstampedRejectedPreparedKeepsNullTierAndRevision() {
        val executor = MixExecutor(adapter())
        try {
            val refused = executor.refusalForRejectedPrepared(
                MixEvent.RendererPrepared(
                    planId = "p", generation = 1L, verifiedPlan = rejectedPlan(1L).copy(planId = "p"),
                ),
            )
            assertTrue(refused != null)
            assertEquals("p", refused?.planId)
            assertNull(refused?.variantRevision)
            assertNull(refused?.tier)
        } finally {
            executor.close()
        }
    }
}
