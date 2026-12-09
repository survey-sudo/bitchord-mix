package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TelemetryEventType
import com.music.bitchord.djmix.core.contracts.ThermalLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Lane 1 (1.10-mix+1): every admitted preparation generation must reach a truthful terminal
 * outcome or a real Ready/Armed promotion.
 *
 * These tests exercise the real reducer entry points (`MixMachine.reduce`) with the same
 * events production emits, including the monotonic `elapsedMs` observations the adapter
 * threads from its injected clock. No helper-only shims: each scenario is the incident shape.
 */
class MixPrepLifecycleTest {

    private val pair = PairKey(outTrackId = "out-A", inTrackId = "in-A")
    private val config = MixMachineConfig.DEFAULT

    private fun plan(
        generation: Long = 1L,
        frozenExitMs: Long = 180_000L,
        nextEligiblePhraseMs: Long? = null,
        lastPhraseDownbeatMs: Long? = null,
        planId: String = "plan-lane1",
    ): TransitionPlanV1 = TransitionPlanV1(
        planId = planId,
        generation = generation,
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
        recipeName = "Lane One",
        placementReasons = listOf("phrase-aligned"),
        nextEligiblePhraseMs = nextEligiblePhraseMs,
        lastPhraseDownbeatMs = lastPhraseDownbeatMs,
    )

    /** `NextKnown` is what the coordinator dispatches for a freshly known pair. */
    private fun admitPair(positionMs: Long = 10_000L, isPlaying: Boolean = true): MixState {
        val (next, _) = MixMachine.reduce(
            MixState.Idle(generation = 0L, djLevel = DjLevel.CLUB),
            MixEvent.NextKnown(pair, positionMs, DjLevel.CLUB, isPlaying),
            config,
        )
        assertIs<MixState.Preparing>(next)
        assertEquals(1L, next.generation)
        return next
    }

    private fun MixState.generationOf(): Long = generation

    @Test fun frozenAutoPlanSetsInternalLevelWithoutChangingGeneration() {
        val preparing = admitPair()
        val frozen = plan().copy(djLevel = DjLevel.FESTIVAL, mixEnergy = 88)
        val (next, effects) = MixMachine.reduce(preparing, MixEvent.PlanFrozen(frozen, preparing.generation), config)
        assertEquals(preparing.generation, next.generation)
        assertEquals(DjLevel.FESTIVAL, next.djLevel)
        assertEquals(88, next.plan?.mixEnergy)
        assertTrue(effects.none { it is MixEffect.StartPrepare || it is MixEffect.CancelPrepare })
    }

    @Test fun modeChangeRepreparesEvenWhenManualValueEqualsAutoValue() {
        val preparing = admitPair()
        val frozen = plan().copy(mixEnergy = 50)
        val planned = MixMachine.reduce(preparing, MixEvent.PlanFrozen(frozen, preparing.generation), config).first
        val (unchanged, _) = MixMachine.reduce(planned, MixEvent.LevelChanged(DjLevel.CLUB, 10_000L, mixEnergy = 50), config)
        assertEquals(planned.generation, unchanged.generation)
        val (changed, effects) = MixMachine.reduce(planned,
            MixEvent.LevelChanged(DjLevel.CLUB, 10_000L, mixEnergy = 50, energyModeChanged = true), config)
        assertEquals(planned.generation + 1L, changed.generation)
        assertTrue(effects.any { it is MixEffect.CancelPrepare })
    }

    @Test
    fun defaultPreparationBudgetsAllowColdAnalysisAndRendererBuilds() {
        assertEquals(90_000L, MixMachineConfig.DEFAULT.planlessPrepDeadlineMs)
        assertEquals(45_000L, MixMachineConfig.DEFAULT.rendererPrepareDeadlineMs)
        assertEquals(180_000L, MixMachineConfig.DEFAULT.prepWallClockDeadlineMs)
    }

    @Test
    fun readyAndArmedIgnoreLateRefinementAndFireOnlyTheAcceptedIdentity() {
        val frozen = plan()
        var state: MixState = MixState.Ready(pair, frozen.generation, frozen.djLevel, frozen, lastPositionMs = 10_000L)
        val late = frozen.copy(planId = "late-refinement", frozenEntryMs = frozen.frozenEntryMs + 32_000L)
        for (position in listOf(10_000L, frozen.frozenExitMs - 1_000L)) {
            state = MixMachine.reduce(state, MixEvent.Tick(position, true), config).first
            val (unchanged, effects) = MixMachine.reduce(state, MixEvent.PlanFrozen(late, frozen.generation, variantRevision = 2L), config)
            assertEquals(state, unchanged)
            assertTrue(effects.isEmpty())
        }
        val armed = assertIs<MixState.Armed>(state)
        val (running, effects) = MixMachine.reduce(state, MixEvent.Tick(frozen.frozenExitMs, true), config)
        assertEquals(armed.plan.planId, assertIs<MixState.Running>(running).plan.planId)
        assertEquals(listOf(armed.plan.planId), effects.filterIsInstance<MixEffect.Start>().map { it.planId })
    }

    @Test
    fun onlyCompletedHandoverMarksRetirementAsNatural() {
        val p = plan(frozenExitMs = 120_000L)
        val handing = MixState.HandingOver(
            pair = pair,
            generation = p.generation,
            djLevel = p.djLevel,
            plan = p,
            lastPositionMs = p.frozenExitMs + p.overlapDurationMs,
        )

        val interrupted = MixMachine.reduce(handing, MixEvent.UserSkip, config).second
            .filterIsInstance<MixEffect.Retire>().single()
        assertFalse(interrupted.naturalHandover, "user skip must use interruption/bail retirement")

        val completed = MixMachine.reduce(handing, MixEvent.HandoverComplete, config).second
            .filterIsInstance<MixEffect.Retire>().single()
        assertTrue(completed.naturalHandover, "only reducer handover completion may use finishLoop")
    }

    // ---- 1. Planless preparation reaches a terminal outcome on a frozen playhead ---------------


    @Test
    fun planlessPreparationTerminalizesOnElapsedBudgetWithFrozenPlayhead() {
        var state = admitPair()
        val gen = state.generationOf()
        // The incident shape: the playhead does not move (paused-at-EOF / far cue) and the tick
        // keeps arriving. Position alone must never be the budget.
        var elapsed = 1_000L
        var effects: List<MixEffect> = emptyList()
        while (elapsed <= 1_000L + config.planlessPrepDeadlineMs) {
            val (next, fx) = MixMachine.reduce(
                state,
                MixEvent.Tick(positionMs = 10_000L, isPlaying = true, elapsedMs = elapsed),
                config,
            )
            state = next
            effects = fx
            if (state is MixState.Failed) break
            elapsed += 1_000L
        }
        val failed = assertIs<MixState.Failed>(state, "planless prep must terminalize: $state")
        assertEquals(gen, failed.generation, "terminal state keeps the admitted generation")
        assertEquals(RefusalReason.WAITING_ON_ANALYSIS, failed.reason)
        assertEquals(FailureKind.ANALYSIS_ERROR, failed.kind)
        assertTrue(effects.any { it is MixEffect.CancelPrepare && it.generation == gen }, "cancels its own generation")
        assertTrue(effects.any { it is MixEffect.Emit && it.telemetry.eventType == TelemetryEventType.MIX_FAILED })
        // No audio: a prep abandonment never starts a transition.
        assertFalse(effects.any { it is MixEffect.Start }, "prep abandonment must never fire audio")
    }

    @Test
    fun planlessDeadlineIsNotExtendedByRetriesOrRepeatedTicks() {
        var state = admitPair()
        val firstTick = MixMachine.reduce(state, MixEvent.Tick(10_000L, true, elapsedMs = 5_000L), config).first
        // A long stream of ticks past the budget must not reset the stamp.
        var current = firstTick
        var firedAt: Long? = null
        for (elapsed in 6_000L..120_000L step 1_000L) {
            val (next, _) = MixMachine.reduce(current, MixEvent.Tick(10_000L, true, elapsedMs = elapsed), config)
            current = next
            if (next is MixState.Failed) {
                firedAt = elapsed
                break
            }
        }
        val at = assertNotNull(firedAt, "planless generation never terminalized")
        assertTrue(
            at >= 5_000L + config.planlessPrepDeadlineMs,
            "budget must be measured from the first observation, got $at",
        )
        assertEquals(1L, current.generation)
    }

    // ---- 2. Renderer budget: hard, shortened by lead, never disabled by lead -------------------

    @Test
    fun rendererSilenceTerminalizesWithLargeRemainingLeadAndFrozenPosition() {
        val frozenExit = 600_000L
        val gen = 1L
        var state: MixState = MixState.Preparing(
            pair = pair,
            generation = gen,
            djLevel = DjLevel.CLUB,
            plan = plan(generation = gen, frozenExitMs = frozenExit).copy(isFloor = true),
            regionsReady = true,
            lastPositionMs = 10_000L,
            isPlaying = true,
        )
        // Plenty of lead left: the old gate (`stalledFor >= budget && remainingLead <= budget`)
        // would have stayed inert here forever with a frozen playhead.
        var elapsed = 1_000L
        var terminal: MixState? = null
        var effects: List<MixEffect> = emptyList()
        while (elapsed < 1_000L + config.rendererPrepareDeadlineMs + 2_000L) {
            val (next, fx) = MixMachine.reduce(
                state,
                MixEvent.Tick(positionMs = 10_000L, isPlaying = true, elapsedMs = elapsed),
                config,
            )
            state = next
            effects = fx
            if (next is MixState.Failed) {
                terminal = next
                break
            }
            elapsed += 500L
        }
        val failed = assertIs<MixState.Failed>(terminal ?: state, "renderer silence must terminalize")
        assertEquals(RefusalReason.RENDERER_UNAVAILABLE, failed.reason)
        assertTrue(
            effects.any { it is MixEffect.CancelPrepare && it.generation == gen },
            "renderer deadline cancels its own generation",
        )
        assertFalse(effects.any { it is MixEffect.Start })
    }

    @Test
    fun floorBuildIsBoundedByTheActualExitArmFloor() {
        val frozenExit = 120_000L
        val gen = 1L
        // Commit point = 120_000 - commitLead(2_000ms bar) = 120_000 - 8_000 = 112_000.
        var state: MixState = MixState.Preparing(
            pair = pair,
            generation = gen,
            djLevel = DjLevel.CLUB,
            plan = plan(generation = gen, frozenExitMs = frozenExit).copy(isFloor = true),
            regionsReady = true,
            lastPositionMs = 118_500L,
            isPlaying = true,
        )
        // Remaining lead is 1_500ms, well under the renderer budget.
        var elapsed = 1_000L
        var terminal = false
        while (elapsed < 4_000L) {
            val (next, _) = MixMachine.reduce(
                state,
                MixEvent.Tick(positionMs = 118_500L, isPlaying = true, elapsedMs = elapsed),
                config,
            )
            state = next
            if (next is MixState.Failed) {
                terminal = true
                break
            }
            elapsed += 100L
        }
        assertTrue(terminal, "a smaller remaining lead must shorten, not disable, the renderer budget")
        assertEquals(RefusalReason.RENDERER_UNAVAILABLE, (state as MixState.Failed).reason)
    }

    @Test
    fun frozenPlanWithoutRegionsIsBoundedByWallClockCap() {
        val gen = 1L
        var state: MixState = MixState.Preparing(
            pair = pair,
            generation = gen,
            djLevel = DjLevel.CLUB,
            plan = plan(generation = gen, frozenExitMs = 900_000L).copy(isFloor = true),
            regionsReady = false,
            lastPositionMs = 10_000L,
            isPlaying = true,
        )
        var elapsed = 1_000L
        while (elapsed < 1_000L + config.prepWallClockDeadlineMs + 2_000L) {
            val (next, _) = MixMachine.reduce(
                state,
                MixEvent.Tick(positionMs = 10_000L, isPlaying = true, elapsedMs = elapsed),
                config,
            )
            state = next
            if (next is MixState.Failed) break
            elapsed += 1_000L
        }
        val failed = assertIs<MixState.Failed>(state, "frozen plan with no regions must not stay PREPARING")
        assertEquals(RefusalReason.COMMIT_DEADLINE_MISSED, failed.reason)
        assertTrue(elapsed >= 1_000L + config.prepWallClockDeadlineMs)
    }

    @Test
    fun wallClockCapDegradesDecodedStemPlanInsteadOfAbandoningIt() {
        val shortBudget = MixMachineConfig(
            planlessPrepDeadlineMs = 1_000L,
            rendererPrepareDeadlineMs = 2_000L,
            prepWallClockDeadlineMs = 3_000L,
        )
        val gen = 1L
        val stemPlan = plan(generation = gen).copy(
            requiredStems = setOf(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)),
            hasNoStemVariant = true,
        )
        var state: MixState = MixState.Preparing(
            pair = pair,
            generation = gen,
            djLevel = DjLevel.CLUB,
            plan = stemPlan,
            outAnalysisLevel = AnalysisLevel.FULL,
            inAnalysisLevel = AnalysisLevel.FULL,
            regionsReady = true,
            stemsReady = false,
            stemsRequired = 1,
            lastPositionMs = 10_000L,
            isPlaying = true,
        )
        state = MixMachine.reduce(state, MixEvent.Tick(10_000L, true, elapsedMs = 1_000L), shortBudget).first

        val (degradedState, effects) = MixMachine.reduce(
            state,
            MixEvent.Tick(10_000L, true, elapsedMs = 4_000L),
            shortBudget,
        )

        val degraded = assertIs<MixState.Preparing>(degradedState)
        assertTrue(degraded.regionsReady, "decoded regions must remain available")
        assertTrue(degraded.usingNoStemVariant, "use the declared no-stem variant")
        assertEquals(0, degraded.stemsRequired)
        assertEquals(
            listOf(MixEffect.PrepareRenderer(stemPlan.planId, gen, useNoStemVariant = true)),
            effects.filterIsInstance<MixEffect.PrepareRenderer>(),
        )
        assertFalse(effects.any { it is MixEffect.CancelPrepare })
        assertFalse(effects.any { it is MixEffect.Emit && it.telemetry.eventType == TelemetryEventType.MIX_FAILED })

        val stillBuilding = MixMachine.reduce(
            degraded,
            MixEvent.Tick(10_000L, true, elapsedMs = 5_000L),
            shortBudget,
        )
        assertIs<MixState.Preparing>(stillBuilding.first, "the renderer gets its configured build budget")
        assertTrue(stillBuilding.second.none { it is MixEffect.CancelPrepare })

        val rendererTimedOut = MixMachine.reduce(
            stillBuilding.first,
            MixEvent.Tick(10_000L, true, elapsedMs = 7_000L),
            shortBudget,
        )
        assertEquals(stemPlan, assertIs<MixState.Preparing>(rendererTimedOut.first).floorFrom)
    }

    // ---- 3. Paused: truthful status, no audio, no transport restart ----------------------------

    @Test
    fun expiredDeadlineWhilePausedClearsStatusWithoutFiringOrResuming() {
        var state = admitPair()
        val gen = state.generation
        // One playing tick stamps the stage; the budget then keeps running off elapsed observations.
        state = MixMachine.reduce(state, MixEvent.Tick(10_000L, true, elapsedMs = 1_000L), config).first
        // User pauses immediately; the elapsed budget still runs out while paused.
        state = MixMachine.reduce(state, MixEvent.UserPause, config).first
        assertTrue(state.userPaused)
        val (next, effects) = MixMachine.reduce(
            state,
            MixEvent.Tick(
                positionMs = 10_000L,
                isPlaying = false,
                elapsedMs = 1_000L + config.planlessPrepDeadlineMs + 5_000L,
            ),
            config,
        )
        val failed = assertIs<MixState.Failed>(next, "a paused generation must still be cleared truthfully")
        assertEquals(gen, failed.generation)
        assertFalse(effects.any { it is MixEffect.Start }, "no audio while paused")
        assertFalse(effects.any { it is MixEffect.Arm }, "no arming while paused")
        assertFalse(effects.any { it is MixEffect.ResumeSync }, "never restarts transport")
        assertFalse(effects.any { it is MixEffect.PauseSync && !it.byUser }, "no synthetic transport writes")
        assertTrue(effects.any { it is MixEffect.CancelPrepare && it.generation == gen })
        // The stale preparation chip is replaced by a terminal projection.
        assertTrue(effects.any { it is MixEffect.ShowUi && it.uiState.phase != com.music.bitchord.djmix.core.contracts.MixUiPhase.PREPARING })
    }

    @Test
    fun pausedPrepTickNeverCommitsEvenPastTheCommitPoint() {
        val gen = 1L
        val frozenExit = 120_000L
        var state: MixState = MixState.Preparing(
            pair = pair,
            generation = gen,
            djLevel = DjLevel.CLUB,
            plan = plan(generation = gen, frozenExitMs = frozenExit),
            regionsReady = true,
            stemsReady = true,
            rendererPrepared = true,
            lastPositionMs = 118_000L,
            isPlaying = false,
            userPaused = true,
        )
        val (next, effects) = MixMachine.reduce(
            state,
            MixEvent.Tick(positionMs = 118_000L, isPlaying = false, elapsedMs = 2_000L),
            config,
        )
        state = next
        assertTrue(state is MixState.Preparing, "paused preparation must not promote/fire: $state")
        assertFalse(effects.any { it is MixEffect.Start })
        assertFalse(effects.any { it is MixEffect.Arm })
    }

    // ---- 4. Generation scoping: stale outcomes are inert --------------------------------------

    @Test
    fun staleGenerationRefusalDuringNewerGenerationRunningIsInert() {
        val planN = plan(generation = 1L, frozenExitMs = 180_000L, planId = "plan-N")
        // Generation N is Running; generation N+1 was admitted then superseded.
        var running: MixState = MixState.Running(
            pair = pair,
            generation = 1L,
            djLevel = DjLevel.CLUB,
            plan = planN,
            startedAtMs = 164_000L,
            lastPositionMs = 170_000L,
        )
        val before = running
        for (staleGen in listOf(0L, 2L, 3L, 99L)) {
            val (next, effects) = MixMachine.reduce(
                running,
                MixEvent.PrepAbandoned(staleGen, RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "late"),
                config,
            )
            assertEquals(before, next, "stale prep refusal must not move a running blend")
            assertTrue(effects.isEmpty(), "stale prep refusal must have no effects")
        }
        // Same for a stale renderer fault carrying an explicit generation.
        val (next, effects) = MixMachine.reduce(
            running,
            MixEvent.RendererError(FailureKind.RENDERER_PREPARE_ERROR, "late", false, generation = 3L),
            config,
        )
        assertEquals(before, next)
        assertTrue(effects.isEmpty())
        running = next
    }

    @Test
    fun matchingGenerationRefusalTerminalizesThePreparingGeneration() {
        val state = admitPair()
        val gen = state.generation
        val (next, effects) = MixMachine.reduce(
            state,
            MixEvent.PrepAbandoned(gen, RefusalReason.PCM_COVERAGE_INCOMPLETE, "coverage", FailureKind.DECODE_ERROR),
            config,
        )
        val failed = assertIs<MixState.Failed>(next)
        assertEquals(gen, failed.generation)
        assertEquals(RefusalReason.PCM_COVERAGE_INCOMPLETE, failed.reason)
        assertEquals(FailureKind.DECODE_ERROR, failed.kind)
        assertTrue(effects.any { it is MixEffect.CancelPrepare && it.generation == gen })
    }

    @Test
    fun activeMatchingRendererFaultIsStillHandled() {
        val gen = 1L
        val state = MixState.Preparing(
            pair = pair,
            generation = gen,
            djLevel = DjLevel.CLUB,
            plan = plan(generation = gen, frozenExitMs = 180_000L),
            regionsReady = true,
            lastPositionMs = 20_000L,
        )
        val (next, effects) = MixMachine.reduce(
            state,
            MixEvent.RendererError(FailureKind.RENDERER_PREPARE_ERROR, "renderer_unavailable", false, generation = gen),
            config,
        )
        assertIs<MixState.Failed>(next, "a live renderer fault must still fail the generation")
        assertEquals(RefusalReason.RENDERER_UNAVAILABLE, (next as MixState.Failed).reason)
        assertTrue(effects.any { it is MixEffect.Emit && it.telemetry.eventType == TelemetryEventType.MIX_CLASSIC })
    }

    @Test
    fun duplicateTerminalRefusalIsNotAppliedTwice() {
        val state = admitPair()
        val gen = state.generation
        val (failed, first) = MixMachine.reduce(
            state,
            MixEvent.PrepAbandoned(gen, RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "no-plan"),
            config,
        )
        assertIs<MixState.Failed>(failed)
        val (again, second) = MixMachine.reduce(
            failed,
            MixEvent.PrepAbandoned(gen, RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "no-plan"),
            config,
        )
        assertEquals(failed, again, "a duplicate terminal refusal is inert")
        assertTrue(second.isEmpty(), "duplicate terminal refusal emits nothing")
        assertEquals(1, first.count { it is MixEffect.Emit && it.telemetry.eventType == TelemetryEventType.MIX_FAILED })
    }

    @Test
    fun abandonedPreparationBumpsGenerationSoTheSamePairIsNotReAdmittedForever() {
        val state = admitPair()
        val gen = state.generation
        val (failed, _) = MixMachine.reduce(
            state,
            MixEvent.PrepAbandoned(gen, RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "no-plan"),
            config,
        )
        assertIs<MixState.Failed>(failed)
        // TickEngine re-admits only when the pair differs, so the terminal state must persist and
        // keep the same generation instead of silently re-entering Preparing for the same pair.
        val (afterTick, tickEffects) = MixMachine.reduce(
            failed,
            MixEvent.Tick(positionMs = 12_000L, isPlaying = true, elapsedMs = 60_000L),
            config,
        )
        assertEquals(failed, afterTick)
        assertTrue(tickEffects.isEmpty())
    }

    // ---- 5. Generation must never rewind -----------------------------------------------------

    @Test
    fun generationNeverRewindsAcrossSupersedeAndRefusal() {
        var state = admitPair()
        assertEquals(1L, state.generation)
        // A newer pair supersedes generation 1.
        val (g2, effects2) = MixMachine.reduce(
            state,
            MixEvent.QueueEdited(nextTrackId = "in-B", positionMs = 10_000L),
            config,
        )
        assertIs<MixState.Preparing>(g2)
        assertEquals(2L, g2.generation, "a new pair must advance the generation")
        assertTrue(effects2.any { it is MixEffect.CancelPrepare && it.generation == 1L })
        // A late refusal for generation 1 must not terminate or rewind generation 2.
        val (stillG2, lateEffects) = MixMachine.reduce(
            g2,
            MixEvent.PrepAbandoned(1L, RefusalReason.QUEUE_CHANGED, "stale"),
            config,
        )
        assertEquals(g2, stillG2)
        assertTrue(lateEffects.isEmpty())
        state = stillG2
        // The live generation's own refusal advances nothing and keeps its identity.
        val (failed, _) = MixMachine.reduce(
            state,
            MixEvent.PrepAbandoned(2L, RefusalReason.WAITING_ON_ANALYSIS, "budget"),
            config,
        )
        assertEquals(2L, failed.generation, "terminalization must not rewind the generation")
    }

    // ---- 6. Real promotion still works with elapsed ticks ------------------------------------

    @Test
    fun replacementPlanWaitsForItsOwnPcmAndStemsBeforeBuildingRenderer() {
        val first = plan().copy(requiredStems = setOf(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)))
        val replacement = first.copy(planId = "replacement-plan")
        var state = admitPair()
        state = MixMachine.reduce(state, MixEvent.PlanFrozen(first, first.generation), config).first
        state = MixMachine.reduce(state, MixEvent.RegionsReady(first.planId, first.generation), config).first
        state = MixMachine.reduce(state, MixEvent.StemsReady(first.planId, first.generation, 1, 1), config).first

        val (replanned, replacementEffects) = MixMachine.reduce(
            state, MixEvent.PlanFrozen(replacement, replacement.generation), config,
        )
        val preparing = assertIs<MixState.Preparing>(replanned)
        assertFalse(preparing.regionsReady, "the old plan's PCM is not readiness for a different plan")
        assertFalse(preparing.stemsReady)
        assertEquals(0, preparing.stemsCompleted)
        assertFalse(replacementEffects.any { it is MixEffect.PrepareRenderer })

        val (stale, staleEffects) = MixMachine.reduce(
            replanned, MixEvent.RegionsReady(first.planId, first.generation), config,
        )
        assertEquals(replanned, stale)
        assertTrue(staleEffects.isEmpty())
        val (decoded, decodedEffects) = MixMachine.reduce(
            stale, MixEvent.RegionsReady(replacement.planId, replacement.generation), config,
        )
        assertFalse(decodedEffects.any { it is MixEffect.PrepareRenderer }, "the replacement still needs its own stems")
        val (stemmed, stemEffects) = MixMachine.reduce(
            decoded, MixEvent.StemsReady(replacement.planId, replacement.generation, 1, 1), config,
        )
        assertEquals(1, stemEffects.count { it is MixEffect.PrepareRenderer && it.planId == replacement.planId })
        val (ready, _) = MixMachine.reduce(
            stemmed, MixEvent.RendererPrepared(replacement.planId, replacement.generation), config,
        )
        assertIs<MixState.Ready>(ready)
        val (running, startEffects) = MixMachine.reduce(
            ready, MixEvent.Tick(replacement.frozenExitMs, true), config,
        )
        assertIs<MixState.Running>(running)
        assertEquals(1, startEffects.count { it is MixEffect.Start && it.planId == replacement.planId })
    }

    @Test
    fun commitLeadWaitsForPcmInsteadOfRequestingAnImpossibleRenderer() {
        val frozen = plan(lastPhraseDownbeatMs = 180_000L)
        var state = admitPair()
        state = MixMachine.reduce(state, MixEvent.PlanFrozen(frozen, frozen.generation), config).first
        val (decoding, deadlineEffects) = MixMachine.reduce(
            state, MixEvent.Tick(174_000L, true), config,
        )
        assertIs<MixState.Preparing>(decoding)
        assertFalse(deadlineEffects.any { it is MixEffect.PrepareRenderer }, "no PCM has been published")
        assertFalse(deadlineEffects.any { it is MixEffect.CancelPrepare })
        val (decoded, pcmEffects) = MixMachine.reduce(
            decoding, MixEvent.RegionsReady(frozen.planId, frozen.generation), config,
        )
        assertEquals(1, pcmEffects.count { it is MixEffect.PrepareRenderer })
        val (armed, _) = MixMachine.reduce(
            decoded, MixEvent.RendererPrepared(frozen.planId, frozen.generation), config,
        )
        assertIs<MixState.Armed>(armed)
        val (running, startEffects) = MixMachine.reduce(
            armed, MixEvent.Tick(frozen.frozenExitMs, true), config,
        )
        assertIs<MixState.Running>(running)
        assertEquals(frozen.frozenExitMs, running.startedAtMs)
        assertEquals(1, startEffects.count { it is MixEffect.Start })
    }

    @Test
    fun normalPreparationStillPromotesToReadyWithElapsedTicks() {
        var state = admitPair()
        val gen = state.generation
        val plan = plan(generation = gen, frozenExitMs = 180_000L)
        state = MixMachine.reduce(state, MixEvent.AnalysisReady(pair.outTrackId, AnalysisLevel.FULL, gen), config).first
        state = MixMachine.reduce(state, MixEvent.AnalysisReady(pair.inTrackId, AnalysisLevel.FULL, gen), config).first
        state = MixMachine.reduce(state, MixEvent.PlanFrozen(plan, gen), config).first
        state = MixMachine.reduce(state, MixEvent.Tick(10_000L, true, elapsedMs = 1_000L), config).first
        state = MixMachine.reduce(state, MixEvent.RegionsReady(plan.planId, gen), config).first
        val (prepared, prepareEffects) = MixMachine.reduce(
            state,
            MixEvent.RendererPrepared(plan.planId, gen, usedNoStemVariant = true),
            config,
        )
        assertEquals(MixStateKind.READY, prepared.stateKind, "a real preparation still reaches READY")
        assertTrue(prepareEffects.any { it is MixEffect.Emit && it.telemetry.eventType == TelemetryEventType.MIX_READY })
    }

    @Test
    fun rendererBudgetStartsOnlyAfterRequiredStemsAreReady() {
        val plan = plan().copy(requiredStems = setOf(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)))
        val generation = plan.generation
        var state = admitPair()
        state = MixMachine.reduce(state, MixEvent.PlanFrozen(plan, generation), config).first
        val (decodingDone, regionEffects) = MixMachine.reduce(
            state, MixEvent.RegionsReady(plan.planId, generation), config,
        )
        assertFalse(regionEffects.any { it is MixEffect.PrepareRenderer })
        val started = MixMachine.reduce(decodingDone, MixEvent.Tick(10_000L, true, elapsedMs = 1_000L), config).first
        val stemsDoneAt = 1_000L + config.rendererPrepareDeadlineMs + 1L
        val stillWaiting = MixMachine.reduce(started, MixEvent.Tick(10_000L, true, elapsedMs = stemsDoneAt), config).first
        assertNull(assertIs<MixState.Preparing>(stillWaiting).rendererSinceMs)

        val (building, stemEffects) = MixMachine.reduce(
            stillWaiting, MixEvent.StemsReady(plan.planId, generation, 1, 1), config,
        )
        assertEquals(
            listOf(MixEffect.PrepareRenderer(plan.planId, generation, useNoStemVariant = false)),
            stemEffects.filterIsInstance<MixEffect.PrepareRenderer>(),
        )
        val buildingTick = MixMachine.reduce(building, MixEvent.Tick(10_000L, true, elapsedMs = stemsDoneAt), config).first
        assertEquals(stemsDoneAt, assertIs<MixState.Preparing>(buildingTick).rendererSinceMs)
        val prepared = MixMachine.reduce(
            buildingTick, MixEvent.RendererPrepared(plan.planId, generation, usedNoStemVariant = false), config,
        ).first
        assertIs<MixState.Ready>(prepared)
    }

    @Test
    fun lateStemsAndDuplicateRegionsDoNotRestartNoStemCommitBuild() {
        val plan = plan().copy(requiredStems = setOf(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)))
        val generation = plan.generation
        val frozen = MixMachine.reduce(admitPair(), MixEvent.PlanFrozen(plan, generation), config).first
        val regionsReady = MixMachine.reduce(frozen, MixEvent.RegionsReady(plan.planId, generation), config).first
        val commitAt = plan.frozenExitMs - config.commitLeadMs(plan.barDurationMs)
        val commit = MixEvent.Tick(commitAt, true, elapsedMs = 1_000L)
        val (building, effects) = MixMachine.reduce(regionsReady, commit, config)
        assertEquals(
            listOf(MixEffect.PrepareRenderer(plan.planId, generation, useNoStemVariant = true)),
            effects.filterIsInstance<MixEffect.PrepareRenderer>(),
        )
        var state = building
        for (event in listOf(
            MixEvent.StemsReady(plan.planId, generation, 1, 1),
            MixEvent.RegionsReady(plan.planId, generation),
            MixEvent.PlanFrozen(plan, generation),
            commit.copy(elapsedMs = 2_000L),
        )) {
            val (next, followUpEffects) = MixMachine.reduce(state, event, config)
            assertTrue(assertIs<MixState.Preparing>(next).usingNoStemVariant)
            assertFalse(followUpEffects.any { it is MixEffect.PrepareRenderer })
            state = next
        }
        val armed = MixMachine.reduce(
            state, MixEvent.RendererPrepared(plan.planId, generation, usedNoStemVariant = true), config,
        ).first
        assertTrue(assertIs<MixState.Armed>(armed).usingNoStemVariant)
    }

    @Test
    fun seekFromFailedStartsFreshPreparationAndPreservesPause() {
        for (paused in listOf(false, true)) {
            val admitted = admitPair()
            val previous = if (paused) MixMachine.reduce(admitted, MixEvent.UserPause, config).first else admitted
            val failed = MixMachine.reduce(
                previous,
                MixEvent.PrepAbandoned(admitted.generation, RefusalReason.WAITING_ON_ANALYSIS, "no analysis"),
                config,
            ).first
            assertIs<MixState.Failed>(failed)
            val (next, effects) = MixMachine.reduce(failed, MixEvent.UserSeek(35_000L), config)
            val preparing = assertIs<MixState.Preparing>(next)
            val generation = failed.generation + 1
            assertEquals(generation, preparing.generation)
            assertEquals(35_000L, preparing.lastPositionMs)
            assertEquals(paused, preparing.userPaused)
            assertEquals(!paused, preparing.isPlaying)
            assertEquals(
                listOf(MixEffect.StartPrepare(pair, generation, failed.djLevel, positionMs = 35_000L)),
                effects.filterIsInstance<MixEffect.StartPrepare>(),
            )
            assertFalse(effects.any { it is MixEffect.CancelPrepare || it is MixEffect.Retire })
        }
    }

    @Test
    fun preparationProjectionNamesTheActiveStage() {
        val prep = assertIs<MixState.Preparing>(admitPair())
        val plan = plan().copy(requiredStems = setOf(
            DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS),
            DeckStemRequirement(DeckTarget.IN, StemKind.BASS),
        ))
        val analyzed = prep.copy(outAnalysisLevel = AnalysisLevel.FULL, inAnalysisLevel = AnalysisLevel.FULL)
        val planned = analyzed.copy(plan = plan, stemsRequired = plan.requiredStems.size)
        val decodingDone = planned.copy(regionsReady = true, stemsCompleted = 1)
        val stages = listOf(
            prep to "Analyzing tracks",
            analyzed to "Planning mix",
            planned to "Decoding overlap",
            decodingDone to "Separating stems (1/2)",
            decodingDone.copy(stemsReady = true, stemsCompleted = 2) to "Building mix",
        )
        for ((state, stage) in stages) {
            val ui = MixMachine.uiStateFor(state)
            assertEquals("$stage · ${ui.progressPct}%", ui.chipText)
        }
    }

    @Test
    fun elapsedIsOptionalSoReplayAndJsonContractsStayCompatible() {
        val tick = MixEvent.Tick(10_000L, true)
        assertNull(tick.elapsedMs, "elapsedMs stays optional for replay/JSON compatibility")
        // A legacy tick (no elapsed observation) leaves every deadline inert instead of guessing.
        var state = admitPair()
        repeat(50) {
            val (next, _) = MixMachine.reduce(state, MixEvent.Tick(10_000L, true), config)
            state = next
        }
        assertIs<MixState.Preparing>(state, "no elapsed observation means no deadline can be evaluated")
    }

    @Test
    fun lateRefusalForAnAlreadyReadyGenerationIsInert() {
        // Preparation already succeeded: Ready is the truthful terminal outcome for the generation.
        // A late producer refusal carrying that generation must not tear down the prepared deck.
        val gen = 1L
        val plan = plan(generation = gen, frozenExitMs = 180_000L)
        val ready = MixState.Ready(
            pair = pair,
            generation = gen,
            djLevel = DjLevel.CLUB,
            plan = plan,
            rendererPrepared = true,
            lastPositionMs = 20_000L,
        )
        val (next, effects) = MixMachine.reduce(
            ready,
            MixEvent.PrepAbandoned(gen, RefusalReason.RENDERER_UNAVAILABLE, "renderer", FailureKind.RENDERER_PREPARE_ERROR),
            config,
        )
        assertEquals(ready, next, "a late prep refusal must not fail an already-ready generation")
        assertTrue(effects.isEmpty())
    }

    @Test
    fun preparedIncomingDeckIsRetiredWithPreserveSurvivorWhenPrepFails() {
        // Abandoning from LastResort (renderer already built the incoming deck) must retire the
        // incoming deck without touching the audible one.
        val gen = 1L
        val plan = plan(generation = gen, frozenExitMs = 180_000L).copy(isFloor = true)
        val lastResort = MixState.LastResort(
            pair = pair,
            generation = gen,
            djLevel = DjLevel.CLUB,
            plan = plan,
            targetDownbeatMs = 176_000L,
            rendererPrepared = true,
            lastPositionMs = 20_000L,
        )
        val (next, effects) = MixMachine.reduce(
            lastResort,
            MixEvent.RendererError(FailureKind.RENDERER_PREPARE_ERROR, "renderer_unavailable", false, generation = gen),
            config,
        )
        assertIs<MixState.Failed>(next)
        val retire = effects.filterIsInstance<MixEffect.Retire>().singleOrNull()
        assertNotNull(retire)
        assertEquals(DeckTarget.IN, retire.deck)
        assertTrue(retire.preserveSurvivor, "the audible deck must survive a prep refusal")
    }

    @Test
    fun adjacentDistinctOccurrenceOfOneMediaReachesReadyAndRefusalTerminalizes() {
        // Queue [A, A, B]: occurrence 1 -> occurrence 2 is a legitimate self-pair. The machine
        // keys the pair by media id, so both sides carry the same id; it must still promote to
        // READY on a real plan, and must terminate (never spin) if the planner refuses.
        val selfPair = PairKey(outTrackId = "A", inTrackId = "A")
        val gen = 1L
        var state: MixState = MixState.Preparing(
            pair = selfPair,
            generation = gen,
            djLevel = DjLevel.CLUB,
            lastPositionMs = 10_000L,
            isPlaying = true,
        )
        val plan = TransitionPlanV1(
            planId = "plan-self", generation = gen, outTrackId = "A", inTrackId = "A",
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.BRIDGE,
            frozenExitMs = 180_000L, frozenEntryMs = 164_000L, swapDownbeatMs = 180_000L,
            overlapDurationMs = 16_000L, barDurationMs = 2_000L, recipeId = "C1", recipeName = "Lane One",
        )
        state = MixMachine.reduce(state, MixEvent.AnalysisReady("A", AnalysisLevel.FULL, gen), config).first
        state = MixMachine.reduce(state, MixEvent.PlanFrozen(plan, gen), config).first
        state = MixMachine.reduce(state, MixEvent.RegionsReady(plan.planId, gen), config).first
        val (ready, _) = MixMachine.reduce(state, MixEvent.RendererPrepared(plan.planId, gen, true), config)
        assertEquals(MixStateKind.READY, ready.stateKind, "a distinct-occurrence self-pair must reach READY: $ready")

        // A refused self-pair is terminal and the same pair is not re-admitted by the next tick.
        val preparing = MixState.Preparing(selfPair, gen, DjLevel.CLUB, lastPositionMs = 10_000L, isPlaying = true)
        val (failed, effects) = MixMachine.reduce(
            preparing,
            MixEvent.PrepAbandoned(gen, RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "no-plan"),
            config,
        )
        assertIs<MixState.Failed>(failed)
        val (afterTick, tickEffects) = MixMachine.reduce(
            failed,
            MixEvent.Tick(positionMs = 12_000L, isPlaying = true, elapsedMs = 60_000L),
            config,
        )
        assertEquals(failed, afterTick, "a terminal self-pair must not re-admit on every tick")
        assertTrue(tickEffects.isEmpty())
        assertTrue(effects.any { it is MixEffect.CancelPrepare && it.generation == gen })
    }

    @Test
    fun thermalAndBackgroundDoNotBypassTheDeadline() {
        var state = admitPair()
        val gen = state.generation
        state = MixMachine.reduce(state, MixEvent.Tick(10_000L, true, elapsedMs = 1_000L), config).first
        state = MixMachine.reduce(state, MixEvent.ThermalChanged(ThermalLevel.SEVERE), config).first
        state = MixMachine.reduce(state, MixEvent.Backgrounded(true), config).first
        val (next, effects) = MixMachine.reduce(
            state,
            MixEvent.Tick(10_000L, true, elapsedMs = 1_000L + config.planlessPrepDeadlineMs + 1_000L),
            config,
        )
        assertIs<MixState.Failed>(next)
        assertEquals(gen, next.generation)
        assertFalse(effects.any { it is MixEffect.Start })
    }

    @Test
    fun movedProjectionUsesMovedReasonAndFrozenEnergyWithoutLegacyDegradationNoise() {
        val dryPlan = plan(generation = 1L).copy(
            requiredStems = emptySet(),
            djLevel = DjLevel.CLUB,
            placementReasons = listOf("chorus_end", "Degraded from Festival to Club"),
        )
        val explicitMoved = MixState.Moved(
            pair = pair,
            generation = 1L,
            djLevel = DjLevel.CLUB,
            fromExitMs = 150_000L,
            newExitMs = 185_000L,
            movedAtPositionMs = 148_000L,
            outAnalysisLevel = AnalysisLevel.FULL,
            inAnalysisLevel = AnalysisLevel.FULL,
            plan = dryPlan,
            regionsReady = true,
            rendererPrepared = false,
            usingNoStemVariant = true,
            movedReason = "waiting for phrase boundary",
        )
        val explicitUi = MixMachine.uiStateFor(explicitMoved, config)
        assertEquals("waiting for phrase boundary", explicitUi.movedReason)
        assertTrue(explicitUi.chipText.contains("waiting for phrase boundary"))
        assertTrue(explicitUi.inspectorReason.contains("Mix Energy ${dryPlan.mixEnergy}"))
        assertTrue(explicitUi.inspectorReason.contains("chorus_end"))
        assertFalse(explicitUi.inspectorReason.contains("Degraded from"))

        val decodingDryMoved = explicitMoved.copy(
            regionsReady = false,
            stemsRequired = 0,
            movedReason = null,
        )
        val decodingUi = MixMachine.uiStateFor(decodingDryMoved, config)
        assertEquals("decoding overlap", decodingUi.movedReason)
        assertFalse(decodingUi.chipText.contains("stems ready soon"))
    }
}
