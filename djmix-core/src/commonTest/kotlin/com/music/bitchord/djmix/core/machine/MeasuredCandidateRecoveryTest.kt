package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.*
import kotlin.test.*

class MeasuredCandidateRecoveryTest {
    private val pair = PairKey("A", "B", "queue-slot-1")
    private fun plan() = TransitionPlanV1(
        planId = "candidate-1", generation = 7L, outTrackId = "A", inTrackId = "B",
        djLevel = DjLevel.FESTIVAL, geometry = TransitionGeometry.BRIDGE,
        frozenExitMs = 160_000L, frozenEntryMs = 8_000L, swapDownbeatMs = 168_000L,
        overlapDurationMs = 16_000L, barDurationMs = 2_000L, recipeId = "F1", recipeName = "Blend",
        requiredStems = emptySet(), hasNoStemVariant = true,
        acousticVerification = AcousticVerificationReport(emptyMap(),
            mapOf("sourceAlignedEnergyWindows" to 8.0), AcousticProbeSource.NATIVE_PCM,
            verdict = AcousticVerdict.FAILED, hardDefects = setOf(AcousticHardDefect.ENERGY_HOLE)),
    )

    private fun preparing(plan: TransitionPlanV1 = plan(), positionMs: Long = 20_000L,
        excluded: Set<String> = emptySet()) = MixState.Preparing(
        pair, 7L, DjLevel.FESTIVAL, plan = plan, regionsReady = true, stemsReady = true,
        outAnalysisLevel = AnalysisLevel.FULL, inAnalysisLevel = AnalysisLevel.FULL,
        lastPositionMs = positionMs, excludedRecipeIds = excluded,
    )

    @Test fun measuredDeclineRefreezesADifferentCandidateWithFreshGenerationAndPcm() {
        val state = preparing()
        val rejected = requireNotNull(state.plan)
        val (next, effects) = MixMachine.reduce(state,
            MixEvent.RendererBuildRefused(7L, "native-energy-hole", rejected.planId, rejectedPlan = rejected))
        val prep = assertIs<MixState.Preparing>(next)
        assertEquals(8L, prep.generation)
        assertEquals(pair, prep.pair)
        assertNull(prep.plan)
        assertFalse(prep.regionsReady)
        assertEquals(state.excludedRecipeIds, prep.excludedRecipeIds)
        assertEquals(1, effects.count { it is MixEffect.StartPrepare })
        assertEquals(rejected, effects.filterIsInstance<MixEffect.StartPrepare>().single().floorFrom)
        assertTrue(effects.none { it is MixEffect.CancelPrepare }, "StartPrepare must retain PCM while superseding the old generation")
        assertTrue(effects.none { it is MixEffect.Start || it is MixEffect.Arm || it is MixEffect.Retire })
        // A late refusal from the old candidate cannot cancel the fresh preparation.
        val (afterStale, staleEffects) = MixMachine.reduce(prep,
            MixEvent.RendererBuildRefused(7L, "late", rejected.planId, rejectedPlan = rejected))
        assertEquals(prep, afterStale)
        assertTrue(staleEffects.isEmpty())
    }

    @Test fun everyPreflightRefusalUsesFloorRegardlessOfProbeProvenanceOrCreativeExclusions() {
        val p = plan()
        val cases = listOf(
            preparing(positionMs = 150_000L) to p,
            preparing(excluded = setOf("F2", "F3", "F4")) to p,
            preparing() to p.copy(acousticVerification = null),
            preparing() to p.copy(acousticVerification = p.acousticVerification!!.copy(
                source = AcousticProbeSource.ENVELOPE_SIMULATION)),
        )
        for ((state, rejected) in cases) {
            val (next, effects) = MixMachine.reduce(state, MixEvent.RendererBuildRefused(
                7L, "declined", p.planId, rejectedPlan = rejected))
            assertEquals(p, assertIs<MixState.Preparing>(next).floorFrom)
            assertEquals(p, effects.filterIsInstance<MixEffect.StartPrepare>().single().floorFrom)
        }
    }

    @Test fun failedOptionalUpgradeKeepsTheReadyExecutable() {
        val p = plan()
        val state = MixState.Ready(pair, 7L, DjLevel.FESTIVAL, p, rendererPrepared = true,
            usingNoStemVariant = true, heroUpgradeOpen = true, lastPositionMs = 20_000L)
        val (next, effects) = MixMachine.reduce(state,
            MixEvent.RendererBuildRefused(7L, "upgrade-declined", p.planId, rejectedPlan = p))
        val ready = assertIs<MixState.Ready>(next)
        assertTrue(ready.rendererPrepared)
        assertFalse(ready.heroUpgradeOpen)
        assertTrue(effects.none { it is MixEffect.CancelPrepare || it is MixEffect.Retire || it is MixEffect.StartPrepare })
    }
}
