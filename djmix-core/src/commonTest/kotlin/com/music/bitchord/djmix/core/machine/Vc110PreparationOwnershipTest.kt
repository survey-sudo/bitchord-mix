package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Vc110PreparationOwnershipTest {
    private val pair = PairKey("a", "b")
    private fun plan(id: String = "active") = TransitionPlanV1(
        planId = id, generation = 7, outTrackId = "a", inTrackId = "b", djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.BRIDGE, frozenExitMs = 180_000, frozenEntryMs = 0,
        swapDownbeatMs = 188_000, overlapDurationMs = 16_000, barDurationMs = 2_000,
        recipeId = "C1", recipeName = "test", hasNoStemVariant = true,
        requiredStems = setOf(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)),
    )

    @Test fun staleSameGenerationRefusalCannotKillReplacementPlan() {
        val preparing = MixState.Preparing(pair, 7, DjLevel.CLUB, plan = plan(), regionsReady = true)
        val (next, effects) = MixMachine.reduce(preparing,
            MixEvent.RendererBuildRefused(7, "obsolete_native_failure", planId = "old", variantRevision = 1))
        assertSame(preparing, next)
        assertTrue(effects.isEmpty())
    }

    @Test fun staleSameGenerationRendererCannotPromoteReplacementPlan() {
        val preparing = MixState.Preparing(pair, 7, DjLevel.CLUB, plan = plan(), regionsReady = true)
        val (next, effects) = MixMachine.reduce(preparing,
            MixEvent.RendererPrepared("old", 7, true, RendererTier.SAFE_TIER0, variantRevision = 1))
        assertSame(preparing, next)
        assertTrue(effects.isEmpty())
    }

    @Test fun optionalStemBuildFailureKeepsReadyDryPerformance() {
        val ready = MixState.Ready(pair, 7, DjLevel.CLUB, plan(), usingNoStemVariant = true,
            rendererTier = RendererTier.SAFE_TIER0, heroUpgradeOpen = true, lastPositionMs = 10_000, variantRevision = 2)
        val (next, effects) = MixMachine.reduce(ready,
            MixEvent.RendererBuildRefused(7, "stem_native_failure", "active", 2, RendererTier.HERO_TIER1))
        val kept = assertIs<MixState.Ready>(next)
        assertTrue(kept.rendererPrepared)
        assertTrue(kept.usingNoStemVariant)
        assertSame(ready.plan, kept.plan)
        assertFalse(kept.heroUpgradeOpen)
        assertFalse(effects.any { it is MixEffect.CancelPrepare || it is MixEffect.Retire })
        val (armed, _) = MixMachine.reduce(kept, MixEvent.Tick(178_000, true))
        assertIs<MixState.Armed>(armed)
    }

    @Test fun levelChangeRecoversFailedPairImmediately() {
        val failed = MixState.Failed(FailureKind.RENDERER_PREPARE_ERROR, pair = pair, generation = 7,
            djLevel = DjLevel.CLUB, plan = plan())
        val (next, effects) = MixMachine.reduce(failed, MixEvent.LevelChanged(DjLevel.FESTIVAL, 125_000, true))
        val preparing = assertIs<MixState.Preparing>(next)
        assertEquals(8L, preparing.generation)
        assertEquals(DjLevel.FESTIVAL, preparing.djLevel)
        assertEquals(125_000L, preparing.lastPositionMs)
        assertEquals(1, effects.filterIsInstance<MixEffect.StartPrepare>().size)
    }

    @Test fun continuousEnergyReplansReadyPairWithinLegacyLevelAndProtectsArmedExecution() {
        val frozen = plan().copy(mixEnergy = 40)
        val ready = MixState.Ready(pair, 7, DjLevel.CLUB, frozen, usingNoStemVariant = true, lastPositionMs = 10_000)
        val event = MixEvent.LevelChanged(DjLevel.CLUB, 20_000, true, mixEnergy = 52)
        val (next, effects) = MixMachine.reduce(ready, event)
        assertIs<MixState.Preparing>(next)
        assertEquals(8L, next.generation)
        assertEquals(1, effects.filterIsInstance<MixEffect.CancelPrepare>().size)
        assertEquals(1, effects.filterIsInstance<MixEffect.StartPrepare>().size)

        val (armed, _) = MixMachine.reduce(ready, MixEvent.Tick(178_000, true))
        assertIs<MixState.Armed>(armed)
        for (change in listOf(event, MixEvent.LevelChanged(DjLevel.FESTIVAL, 179_000, true, mixEnergy = 90))) {
            val (kept, noEffects) = MixMachine.reduce(armed, change)
            assertSame(armed, kept)
            assertSame(frozen, kept.plan)
            assertTrue(noEffects.isEmpty())
        }
    }

    @Test fun identicalMediaIdsAtNewQueueOccurrenceGetFreshPreparation() {
        val oldPair = pair.copy(occurrenceToken = "slot-1")
        val preparing = MixState.Preparing(oldPair, 7, DjLevel.CLUB, plan = plan(), regionsReady = true)
        val nextPair = pair.copy(occurrenceToken = "slot-2")
        val (next, effects) = MixMachine.reduce(preparing, MixEvent.NextKnown(nextPair))
        assertEquals(nextPair, next.pair)
        assertEquals(8L, next.generation)
        assertEquals(1, effects.filterIsInstance<MixEffect.StartPrepare>().size)
    }

    @Test fun explicitRepeatedOccurrenceBypassesMediaIdDeduplication() {
        val preparing = MixState.Preparing(pair, 7, DjLevel.CLUB, plan = plan())
        val (next, _) = MixMachine.reduce(preparing, MixEvent.NextKnown(pair, isRepeatedMediaOccurrence = true))
        assertIs<MixState.Preparing>(next)
        assertEquals(8L, next.generation)
    }

    @Test fun staleVariantOfSamePlanCannotFailOrPromoteActiveRevision() {
        val active = MixState.Preparing(pair, 7, DjLevel.CLUB, plan = plan(), regionsReady = true, variantRevision = 3)
        for (event in listOf(
            MixEvent.RendererBuildRefused(7, "old_variant", "active", 2),
            MixEvent.RendererPrepared("active", 7, true, RendererTier.SAFE_TIER0, variantRevision = 2),
            MixEvent.RendererBuildStarted(7, 500, "active", 2),
        )) {
            val (next, effects) = MixMachine.reduce(active, event)
            assertSame(active, next)
            assertTrue(effects.isEmpty())
        }
    }

    @Test fun queueOccurrenceChangeRecoversFailedIdenticalMediaPair() {
        val failed = MixState.Failed(FailureKind.RENDERER_PREPARE_ERROR,
            pair = pair.copy(occurrenceToken = "old-slot"), generation = 7, djLevel = DjLevel.CLUB)
        val (next, effects) = MixMachine.reduce(failed, MixEvent.QueueEdited("b", 20_000, "new-slot"))
        assertIs<MixState.Preparing>(next)
        assertEquals(8L, next.generation)
        assertEquals("new-slot", next.pair.occurrenceToken)
        assertEquals(1, effects.filterIsInstance<MixEffect.StartPrepare>().size)
    }
}
