package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.test.*

class FloorUpgradeRecoveryTest {
    private val pair = PairKey("out", "in", "queue-slot-7")
    private fun track(id: String, bpm: Double = 120.0) = TrackAnalysisV3(
        trackId = id, durationMs = 240_000, analysisLevel = AnalysisLevel.FULL,
        bpm = bpm, gridConfidence = .95f, beatsMs = (0L..239_500L step 500).toList(),
        downbeatsMs = (0L..238_000L step 2_000).toList(),
    )
    private fun upgrade() = TransitionPlanV1(
        planId = "refused-F10", generation = 7, outTrackId = "out", inTrackId = "in",
        djLevel = DjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 160_000, frozenEntryMs = 8_000, swapDownbeatMs = 168_000,
        overlapDurationMs = 16_000, barDurationMs = 2_000, recipeId = "F10", recipeName = "Bridge",
    )
    private fun preparing(plan: TransitionPlanV1 = upgrade()) = MixState.Preparing(
        pair, 7, DjLevel.FESTIVAL, outAnalysisLevel = AnalysisLevel.FULL, inAnalysisLevel = AnalysisLevel.FULL,
        plan = plan, regionsReady = true, stemsReady = true, lastPositionMs = 20_000,
    )

    @Test fun refusedUpgradeRefreezesDifferentNativeFloorAtSameExitAndCueAndCanArm() {
        val original = upgrade()
        val (next, effects) = MixMachine.reduce(preparing(), MixEvent.RendererBuildRefused(
            7, "canonical_frozen_strike_source_mismatch", original.planId))
        val pending = assertIs<MixState.Preparing>(next)
        val request = assertIs<MixEffect.StartPrepare>(effects.single { it is MixEffect.StartPrepare })
        assertEquals(pair, request.pair)
        assertEquals(original, request.floorFrom)
        assertEquals(8L, pending.generation)
        assertNull(pending.plan)
        assertTrue(effects.none { it is MixEffect.Retire || it is MixEffect.Start })
        val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planFloor(
            PlannerRequest(8, track("out"), track("in"), djLevel = DjLevel.FESTIVAL, positionMs = 20_000),
            requireNotNull(request.floorFrom))).value
        assertTrue(floor.isFloor)
        assertNotEquals(original.planId, floor.planId)
        assertEquals(original.frozenExitMs, floor.frozenExitMs)
        assertEquals(original.frozenEntryMs, floor.frozenEntryMs)
        assertTrue(floor.requiredStems.isEmpty())

        val (stale, staleEffects) = MixMachine.reduce(pending, MixEvent.RendererBuildRefused(7, "late", original.planId))
        assertEquals(pending, stale)
        assertTrue(staleEffects.isEmpty())
        val frozen = MixMachine.reduce(pending, MixEvent.PlanFrozen(floor, 8)).first
        val (decoded, builds) = MixMachine.reduce(frozen, MixEvent.RegionsReady(floor.planId, 8))
        assertTrue(builds.any { it is MixEffect.PrepareRenderer && it.planId == floor.planId && it.useNoStemVariant })
        val ready = assertIs<MixState.Ready>(MixMachine.reduce(decoded, MixEvent.RendererPrepared(floor.planId, 8)).first)
        val (running, fire) = MixMachine.reduce(ready, MixEvent.Tick(floor.frozenExitMs, true))
        assertIs<MixState.Running>(running)
        assertTrue(fire.any { it is MixEffect.Start && it.planId == floor.planId })
        assertTrue(fire.filterIsInstance<MixEffect.Emit>().all { it.telemetry.eventType != TelemetryEventType.MIX_CLASSIC })
    }

    @Test fun floorIsLegalAtEveryEnergyAndLargeTempoGapUsesPhraseHandover() {
        for (level in DjLevel.entries) for (energy in listOf(0, 25, 50, 75, 100)) {
            for (incomingBpm in listOf(124.0, 190.0)) {
                val req = PlannerRequest(8, track("out"), track("in", incomingBpm), djLevel = level,
                    positionMs = 20_000, mixEnergy = energy)
                val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planFloor(req,
                    upgrade().copy(djLevel = level, mixEnergy = energy))).value
                val move = assertNotNull(floor.choreography)
                assertNull(ForbiddenFxGuard.modeRefusal(level, floor.recipeId, move.technique))
                assertEquals(incomingBpm == 124.0, move.beatMatched)
                assertEquals(if (move.beatMatched) DjTechnique.PHRASE_BLEND else DjTechnique.CLEAN_PHRASE_HANDOVER, move.technique)
                assertEquals(energy, floor.mixEnergy)
                assertNull(ForbiddenFxGuard.modeRefusal(level, "S5", DjTechnique.BREATH_CROSSFADE))
            }
        }
    }

    @Test fun failedFloorCannotRetryItselfAndMissingAnalysisStillUsesClassicFault() {
        val failedFloor = upgrade().copy(isFloor = true)
        val (failed, effects) = MixMachine.reduce(preparing(failedFloor), MixEvent.RendererBuildRefused(7, "no_native_audio"))
        assertIs<MixState.Failed>(failed)
        assertTrue(effects.none { it is MixEffect.StartPrepare })
        val (missing, faults) = MixMachine.reduce(preparing().copy(plan = null),
            MixEvent.RendererError(FailureKind.ANALYSIS_ERROR, "missing analysis", recoverable = false))
        assertIs<MixState.Failed>(missing)
        assertTrue(faults.filterIsInstance<MixEffect.Emit>().any { it.telemetry.eventType == TelemetryEventType.MIX_CLASSIC })
        assertTrue(faults.none { it is MixEffect.StartPrepare })
        assertIs<MixOutcome.Refused>(PairPlanner.planFloor(PlannerRequest(8, track("out").copy(analysisLevel = AnalysisLevel.NONE),
            track("in"), djLevel = DjLevel.FESTIVAL, positionMs = 20_000), upgrade()))
    }

    @Test fun timeoutAndRetainedPcmRecoveryUseTheSameReducerOwnedFloorRung() {
        val plan = upgrade()
        val state = preparing().copy(rendererSinceMs = 1_000)
        val (timedOut, effects) = MixMachine.reduce(state, MixEvent.Tick(20_000, true, elapsedMs = 46_000))
        assertIs<MixState.Preparing>(timedOut)
        assertEquals(plan, effects.filterIsInstance<MixEffect.StartPrepare>().single().floorFrom)
        val failed = MixState.Failed(FailureKind.RENDERER_PREPARE_ERROR, pair = pair, generation = 7,
            djLevel = DjLevel.FESTIVAL, plan = plan)
        val recovered = MixMachine.reduce(failed, MixEvent.RendererBuildRefused(7, "retained_pcm_floor", plan.planId,
            positionMs = plan.frozenExitMs - 2_500)).first
        assertEquals(plan, assertIs<MixState.Preparing>(recovered).floorFrom)
        val tooLate = MixMachine.reduce(failed, MixEvent.RendererBuildRefused(7, "retained_pcm_floor", plan.planId,
            positionMs = plan.frozenExitMs - 2_499)).first
        assertEquals(failed, tooLate)
    }

    @Test fun floorGetsBuildTimeInsideNormalCommitWindowWithoutMovingItsExit() {
        val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planFloor(
            PlannerRequest(7, track("out"), track("in"), djLevel = DjLevel.FESTIVAL, positionMs = 20_000),
            upgrade().copy(nextEligiblePhraseMs = 184_000))).value
        val pending = preparing(floor).copy(usingNoStemVariant = true, rendererSinceMs = 1_000)
        val (same, effects) = MixMachine.reduce(pending, MixEvent.Tick(floor.frozenExitMs - 2_500, true, elapsedMs = 1_500))
        assertIs<MixState.Preparing>(same)
        assertEquals(floor, same.plan)
        assertTrue(effects.none { it is MixEffect.StartPrepare || it is MixEffect.CancelPrepare })
    }

    @Test fun floorRemainsReachableWithNoCreativeRecipeAvailable() {
        val request = PlannerRequest(8, track("out"), track("in"), djLevel = DjLevel.FESTIVAL, positionMs = 20_000,
            excludedRecipeIds = com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog.entries.map { it.id }.toSet())
        val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(request)).value
        assertTrue(floor.isFloor)
        assertTrue(floor.frozenExitMs in request.outTrack.downbeatsMs)
        assertTrue(floor.frozenEntryMs in request.inTrack.downbeatsMs)
    }

    @Test fun refusedFloorCanUseAdvertisedLaterPhraseWithoutRepeatingEitherPlan() {
        val floor = upgrade().copy(isFloor = true, nextEligiblePhraseMs = 184_000)
        val (next, effects) = MixMachine.reduce(preparing(floor), MixEvent.RendererBuildRefused(7, "source_runway", floor.planId))
        val moved = assertIs<MixState.Moved>(next)
        val anchor = assertNotNull(moved.floorFrom)
        assertEquals(8L, moved.generation)
        assertEquals(184_000L, anchor.frozenExitMs)
        assertEquals(floor.frozenEntryMs, anchor.frozenEntryMs)
        assertNull(anchor.nextEligiblePhraseMs)
        assertEquals(anchor, effects.filterIsInstance<MixEffect.StartPrepare>().single().floorFrom)
    }
}
