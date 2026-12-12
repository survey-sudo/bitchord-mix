package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.test.*
import kotlinx.serialization.json.*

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

    @Test fun unscoredFloorSerializesExplicitZeroTasteAndReasonWithoutInventingMusicalScore() {
        val scoredAnchor = upgrade().copy(tasteAdjustment = .005,
            scoreParts = mapOf("musical" to .8, "taste" to .005, "fit" to .8),
            personalization = PersonalizationDecision(reason = "applied"))
        val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planFloor(
            PlannerRequest(8, track("out"), track("in"), djLevel = DjLevel.FESTIVAL, positionMs = 20_000),
            scoredAnchor)).value
        val json = Json { encodeDefaults = true }
        val planJson = json.encodeToJsonElement(TransitionPlanV1.serializer(), floor).jsonObject
        val ready = MixTelemetryV3(timestampMs = 100, eventType = TelemetryEventType.MIX_READY,
            state = "Ready", planId = floor.planId, generation = floor.generation).withFrozenScore(floor)
        val readyJson = json.encodeToJsonElement(MixTelemetryV3.serializer(), ready).jsonObject
        for (export in listOf(planJson, readyJson)) {
            val parts = export.getValue("scoreParts").jsonObject
            assertEquals(setOf("taste", "taste_reason_disabled"), parts.keys)
            assertEquals(0.0, parts.getValue("taste").jsonPrimitive.double)
            assertEquals(0.0, parts.getValue("taste_reason_disabled").jsonPrimitive.double)
            assertFalse("musical" in parts)
            val decision = export.getValue("personalization").jsonObject
            assertEquals("disabled", decision.getValue("reason").jsonPrimitive.content)
            assertEquals("floor", decision.getValue("scope").jsonPrimitive.content)
        }
        assertEquals(0.0, floor.tasteAdjustment)
        assertTrue(floor.topScores.isEmpty())
        assertEquals(floor, json.decodeFromString(TransitionPlanV1.serializer(), json.encodeToString(TransitionPlanV1.serializer(), floor)))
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

    @Test fun missingEvidenceAndLiveRendererFaultNeverStartAFloor() {
        val plan = upgrade()
        for (state in listOf(preparing().copy(outAnalysisLevel = AnalysisLevel.NONE),
                preparing().copy(inAnalysisLevel = AnalysisLevel.NONE), preparing().copy(regionsReady = false))) {
            val (failed, effects) = MixMachine.reduce(state, MixEvent.RendererBuildRefused(7, "script_refused", plan.planId))
            assertIs<MixState.Failed>(failed)
            assertTrue(effects.none { it is MixEffect.StartPrepare })
        }
        for (event in listOf(MixEvent.RendererError(FailureKind.RENDERER_RUNTIME_ERROR, "live_fault", generation = 7),
                MixEvent.RendererBuildRefused(7, "renderer_unavailable", plan.planId),
                MixEvent.PrepAbandoned(7, RefusalReason.PCM_COVERAGE_INCOMPLETE, "decode_exhausted", FailureKind.DECODE_ERROR))) {
            val (failed, effects) = MixMachine.reduce(preparing(), event)
            assertIs<MixState.Failed>(failed)
            assertTrue(effects.none { it is MixEffect.StartPrepare })
        }
        val foreign = plan.copy(inTrackId = "foreign")
        val (same, effects) = MixMachine.reduce(preparing(), MixEvent.RendererBuildRefused(7, "script_refused", plan.planId,
            rejectedPlan = foreign))
        assertEquals(preparing(), same)
        assertTrue(effects.isEmpty())
    }

    @Test fun excludedPhraseBlendCanOnlyUseAnAllowedFloorRecipe() {
        val excluded = setOf(DjTechnique.PHRASE_BLEND.trueDjRecipeId)
        val request = PlannerRequest(8, track("out"), track("in"), djLevel = DjLevel.FESTIVAL, positionMs = 20_000,
            excludedRecipeIds = excluded)
        val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planFloor(request, upgrade())).value
        assertTrue(floor.isFloor)
        assertTrue(floor.recipeId !in excluded)
        assertEquals(DjTechnique.CLEAN_PHRASE_HANDOVER, floor.choreography?.technique)
        assertIs<MixOutcome.Refused>(PairPlanner.planFloor(request.copy(excludedRecipeIds =
            excluded + DjTechnique.CLEAN_PHRASE_HANDOVER.trueDjRecipeId), upgrade()))
    }

    @Test fun planTimeoutCanUseFloorButTerminalFaultCannotInventRetainedPcmEvidence() {
        val plan = upgrade()
        val state = preparing().copy(rendererSinceMs = 1_000)
        val (timedOut, effects) = MixMachine.reduce(state, MixEvent.Tick(20_000, true, elapsedMs = 46_000))
        assertIs<MixState.Preparing>(timedOut)
        assertEquals(plan, effects.filterIsInstance<MixEffect.StartPrepare>().single().floorFrom)
        val failed = MixState.Failed(FailureKind.RENDERER_PREPARE_ERROR, pair = pair, generation = 7,
            djLevel = DjLevel.FESTIVAL, plan = plan)
        val recovered = MixMachine.reduce(failed, MixEvent.RendererBuildRefused(7, "retained_pcm_floor", plan.planId,
            positionMs = plan.frozenExitMs - 2_500)).first
        assertEquals(failed, recovered)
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
        val floorIds = setOf(DjTechnique.PHRASE_BLEND.trueDjRecipeId, DjTechnique.CLEAN_PHRASE_HANDOVER.trueDjRecipeId)
        val request = PlannerRequest(8, track("out"), track("in"), djLevel = DjLevel.FESTIVAL, positionMs = 20_000,
            excludedRecipeIds = com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog.entries.map { it.id }.toSet() - floorIds)
        val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(request)).value
        assertTrue(floor.isFloor)
        assertTrue(floor.frozenExitMs in request.outTrack.downbeatsMs)
        assertTrue(floor.frozenEntryMs in request.inTrack.downbeatsMs)
        assertIs<MixOutcome.Refused>(PairPlanner.planLastResortMusicalExit(request.copy(
            excludedRecipeIds = request.excludedRecipeIds + floorIds)))
    }

    @Test fun refusedFloorCanUseAdvertisedLaterPhraseWithoutRepeatingEitherPlan() {
        val floor = upgrade().copy(isFloor = true, nextEligiblePhraseMs = 184_000)
        val (next, effects) = MixMachine.reduce(preparing(floor), MixEvent.RendererBuildRefused(7, "source_runway", floor.planId))
        val moved = assertIs<MixState.Moved>(next)
        assertNull(moved.floorFrom)
        assertTrue(moved.floorAttempted)
        assertEquals(8L, moved.generation)
        assertEquals(184_000L, moved.newExitMs)
        val request = effects.filterIsInstance<MixEffect.StartPrepare>().single()
        assertNull(request.floorFrom)
        assertEquals(moved.newExitMs, request.minExitMs)
        val later = floor.copy(planId = "later-creative", generation = moved.generation, isFloor = false,
            frozenExitMs = moved.newExitMs, nextEligiblePhraseMs = null)
        val (repeatedFloor, repeatedEffects) = MixMachine.reduce(moved, MixEvent.PlanFrozen(later.copy(isFloor = true)))
        assertIs<MixState.Failed>(repeatedFloor)
        assertTrue(repeatedEffects.none { it is MixEffect.StartPrepare })
        val frozen = MixMachine.reduce(moved, MixEvent.PlanFrozen(later)).first
        val decoded = MixMachine.reduce(frozen, MixEvent.RegionsReady(later.planId, later.generation)).first
        val (failed, retry) = MixMachine.reduce(decoded, MixEvent.RendererBuildRefused(later.generation, "script_refused", later.planId))
        assertIs<MixState.Failed>(failed)
        assertTrue(retry.none { it is MixEffect.StartPrepare })
    }

    @Test fun inFlightDryBuildNearCommitLeadIsNotCancelledForReactiveFloor() {
        val dryPlan = upgrade().copy(
            planId = "plan-8-S2-PHRASE_BLEND-202435-62772-25449",
            recipeId = "S2",
            frozenExitMs = 202_435L,
            barDurationMs = 1_585L,
            requiredStems = emptySet(),
        )
        val pending = preparing(dryPlan).copy(
            rendererSinceMs = 1_000L,
            buildStartMs = 1_100L,
        )
        // Commit lead is ~6 s before frozenExitMs; position 195_000 is inside commitAt - minArmFloorMs
        // but still 7.435 s before frozenExitMs. Do not cancel the in-flight dry build to start a reactive floor.
        val (kept, tickEffects) = MixMachine.reduce(pending, MixEvent.Tick(195_000L, true, elapsedMs = 2_100L))
        assertIs<MixState.Preparing>(kept)
        assertEquals(dryPlan, kept.plan)
        assertTrue(tickEffects.none { it is MixEffect.StartPrepare || it is MixEffect.CancelPrepare })
        // Once the dry build finishes before commitAt it promotes to Ready, and arms cleanly on the commit tick.
        val (ready, _) = MixMachine.reduce(kept, MixEvent.RendererPrepared(dryPlan.planId, dryPlan.generation, usedNoStemVariant = false))
        assertIs<MixState.Ready>(ready)
        assertEquals(dryPlan.planId, ready.plan.planId)
        val (armed, armEffects) = MixMachine.reduce(ready, MixEvent.Tick(196_500L, true, elapsedMs = 2_600L))
        assertIs<MixState.Armed>(armed)
        assertEquals(dryPlan.planId, armed.plan.planId)
        assertTrue(armEffects.any { it is MixEffect.Arm })
    }
}
