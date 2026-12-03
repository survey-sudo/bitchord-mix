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
 * Tier-0 arms from PCM alone. Tier-1 replaces it only when stems finish before the commit
 * lead. A commit that arrives first cancels Lane 2 and keeps the safe session.
 */
class Vc108DualTierReadinessTest {
    private val pair = PairKey(outTrackId = "out-tier", inTrackId = "in-tier")
    private val config = MixMachineConfig.DEFAULT
    private val frozenExitMs = 180_000L
    private val barMs = 2_000L
    private val commitAtMs = frozenExitMs - config.commitLeadMs(barMs)

    private fun stemPlan() = TransitionPlanV1(
        planId = "plan-tier",
        generation = 1L,
        outTrackId = pair.outTrackId,
        inTrackId = pair.inTrackId,
        djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.BRIDGE,
        frozenExitMs = frozenExitMs,
        frozenEntryMs = frozenExitMs - 16_000L,
        swapDownbeatMs = frozenExitMs,
        overlapDurationMs = 16_000L,
        barDurationMs = barMs,
        recipeId = "C3",
        recipeName = "Acapella ride",
        requiredStems = setOf(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)),
        hasNoStemVariant = true,
    )

    private fun preparing(positionMs: Long) = MixState.Preparing(
        pair = pair,
        generation = 1L,
        djLevel = DjLevel.CLUB,
        plan = stemPlan(),
        regionsReady = true,
        stemsReady = false,
        stemsRequired = 1,
        stemsCompleted = 0,
        rendererPrepared = false,
        usingNoStemVariant = false,
        lastPositionMs = positionMs,
    )

    @Test
    fun safeTierPromotesBeforeStemsAndDoesNotRequestARendererOnRegionsAlone() {
        val early = MixMachine.reduce(preparing(10_000L), MixEvent.RegionsReady("plan-tier", 1L), config)
        assertIs<MixState.Preparing>(early.first)
        assertTrue(early.second.none { it is MixEffect.PrepareRenderer })

        val (ready, effects) = MixMachine.reduce(
            preparing(10_000L),
            MixEvent.RendererPrepared("plan-tier", 1L, usedNoStemVariant = true, tier = RendererTier.SAFE_TIER0),
            config,
        )
        val safe = assertIs<MixState.Ready>(ready)
        assertEquals(RendererTier.SAFE_TIER0, safe.rendererTier)
        assertTrue(safe.heroUpgradeOpen)
        assertTrue(safe.usingNoStemVariant)
        assertTrue(safe.rendererPrepared)
        assertTrue(effects.none { it is MixEffect.CancelStemCompute })
        assertFalse(effects.any { it is MixEffect.Start })
    }

    @Test
    fun heroUpgradeBeforeCommitAndCancelWhenCommitArrivesFirst() {
        val (safeState, _) = MixMachine.reduce(
            preparing(10_000L),
            MixEvent.RendererPrepared("plan-tier", 1L, usedNoStemVariant = true, tier = RendererTier.SAFE_TIER0),
            config,
        )
        val safe = assertIs<MixState.Ready>(safeState)

        val (heroEffectsState, heroEffects) = MixMachine.reduce(
            safe,
            MixEvent.StemsReady("plan-tier", 1L, stemsCompleted = 1, stemsRequired = 1),
            config,
        )
        val waiting = assertIs<MixState.Ready>(heroEffectsState)
        assertEquals(RendererTier.SAFE_TIER0, waiting.rendererTier)
        assertEquals(
            RendererTier.HERO_TIER1,
            heroEffects.filterIsInstance<MixEffect.PrepareRenderer>().single().tier,
        )

        val (hero, _) = MixMachine.reduce(
            waiting,
            MixEvent.RendererPrepared("plan-tier", 1L, usedNoStemVariant = false, tier = RendererTier.HERO_TIER1),
            config,
        )
        val upgraded = assertIs<MixState.Ready>(hero)
        assertEquals(RendererTier.HERO_TIER1, upgraded.rendererTier)
        assertFalse(upgraded.heroUpgradeOpen)
        assertFalse(upgraded.usingNoStemVariant)

        val stillSafe = assertIs<MixState.Ready>(
            MixMachine.reduce(
                safe,
                MixEvent.Tick(commitAtMs - 1L, isPlaying = true),
                config,
            ).first,
        )
        assertEquals(RendererTier.SAFE_TIER0, stillSafe.rendererTier)
        assertTrue(stillSafe.heroUpgradeOpen)

        val (armedState, armedEffects) = MixMachine.reduce(
            safe,
            MixEvent.Tick(commitAtMs, isPlaying = true),
            config,
        )
        val armed = assertIs<MixState.Armed>(armedState)
        assertEquals(RendererTier.SAFE_TIER0, armed.rendererTier)
        assertFalse(armed.heroUpgradeOpen)
        assertTrue(armed.usingNoStemVariant)
        assertTrue(armedEffects.any { it is MixEffect.CancelStemCompute && it.generation == 1L })
        assertTrue(armedEffects.any { it is MixEffect.Arm })
        assertTrue(armedEffects.none { it is MixEffect.Start })
    }
}
