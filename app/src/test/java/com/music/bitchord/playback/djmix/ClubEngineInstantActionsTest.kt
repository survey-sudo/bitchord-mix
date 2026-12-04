package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.machine.*
import com.music.bitchord.playback.smart.*
import com.music.bitchord.ui.player.mixNowPermitted
import org.junit.Assert.*
import org.junit.Test

class ClubEngineInstantActionsTest {
    private val report = AcousticVerificationReport(AcousticGate.entries.associateWith { true },
        mapOf("truePeakDbtp" to -1.0), AcousticProbeSource.NATIVE_PCM, verdict = AcousticVerdict.PASSED)
    private fun plan(technique: DjTechnique) = TransitionPlanV1(planId = technique.name, generation = 5, outTrackId = "a", inTrackId = "b",
        djLevel = DjLevel.FESTIVAL, geometry = TransitionGeometry.BRIDGE, frozenExitMs = 120_000,
        frozenEntryMs = 0, swapDownbeatMs = 128_000, overlapDurationMs = 16_000, barDurationMs = 2_000,
        recipeId = technique.festivalRecipeId!!, recipeName = technique.displayName,
        choreography = Vc108Choreography(technique), acousticVerification = report)

    @Test fun readyPortfolioCyclesThreeVerifiedTechniquesWithoutNewGenerationOrPreparation() {
        val plans = listOf(DjTechnique.DROP_SWAP, DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.LOOP_ROLL_DROP_SLAM).map(::plan)
        var state: MixState = MixState.Ready(PairKey("a", "b"), 5, plan = plans[0], djLevel = DjLevel.FESTIVAL, rendererTier = RendererTier.SAFE_TIER0,
            usingNoStemVariant = true, lastPositionMs = 30_000)
        for (next in plans.drop(1) + plans.take(1)) {
            val old = state.plan!!
            val (updated, effects) = MixMachine.reduce(state, MixEvent.PlanUpgradeReady(old.planId, next, 5, true, userRequested = true))
            assertTrue(updated is MixState.Ready)
            assertEquals(next.planId, updated.plan!!.planId)
            assertEquals(5L, updated.generation)
            assertFalse(effects.any { it is MixEffect.PrepareRenderer })
            state = updated
        }
    }

    @Test fun simulatedPortfolioAndLateOrArmedSwitchAreRefused() {
        val first = plan(DjTechnique.DROP_SWAP)
        val next = plan(DjTechnique.STAGGERED_STEM_SHUFFLE)
        val ready = MixState.Ready(PairKey("a", "b"), 5, plan = first, djLevel = DjLevel.FESTIVAL, lastPositionMs = 30_000)
        val simulated = next.copy(acousticVerification = report.copy(source = AcousticProbeSource.ENVELOPE_SIMULATION))
        assertEquals(ready, MixMachine.reduce(ready, MixEvent.PlanUpgradeReady(first.planId, simulated, 5, true, true)).first)
        val late = ready.copy(lastPositionMs = 110_000)
        assertEquals(late, MixMachine.reduce(late, MixEvent.PlanUpgradeReady(first.planId, next, 5, true, true)).first)
    }

    @Test fun mixNowAcceptsReadyHeroAndSafeWithoutLabelComparisons() {
        for (tier in RendererTier.entries) {
            val original = plan(DjTechnique.DROP_SWAP)
            val ready = MixState.Ready(PairKey("a", "b"), 5, plan = original, djLevel = DjLevel.FESTIVAL,
                rendererTier = tier, lastPositionMs = 30_000)
            val compressed = compressedFourBarPlan(original).copy(acousticVerification = report)
            val result = MixMachine.reduce(ready, MixEvent.PlanUpgradeReady(original.planId, compressed, 5,
                usedNoStemVariant = tier == RendererTier.SAFE_TIER0, userRequested = true, mixNow = true)).first
            assertEquals(8_000L, result.plan!!.overlapDurationMs)
            assertEquals(tier, (result as MixState.Ready).rendererTier)
            assertTrue("$tier", mixNowPermitted(false, MixInspectorPhase.PREPARED, nativeSessionReady = true))
            assertFalse(mixNowPermitted(true, MixInspectorPhase.RUNNING, nativeSessionReady = true))
        }
        assertFalse(mixNowPermitted(false, MixInspectorPhase.STEMMING, nativeSessionReady = false))
    }

    @Test fun bannerIsolatesEveryRawToken() {
        val raw = "renderMs=2 kickLagMs=1 lufsDelta=-0.4 cpuUs=100 tier=SAFE_TIER0 source=NATIVE_PCM"
        val status = truthfulAutomixStatus("Mix in 0:18 · 8 bars · Drop Swap | $raw", raw, "mix", .2f)
        assertEquals("Mix in 0:18 · 8 bars · Drop Swap", status.headline)
        assertEquals("", status.detail)
        for (token in listOf("renderMs", "kickLagMs", "lufsDelta", "cpuUs", "tier", "NATIVE_PCM"))
            assertTrue(token, status.technicalDetail.contains(token))
    }
}
