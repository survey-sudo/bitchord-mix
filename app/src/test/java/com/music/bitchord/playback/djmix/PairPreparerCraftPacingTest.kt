package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Next-pair planning snapshots recipe history before the armed transition records DONE
 * (legacy markDone at release, engine completeEngineMix at handover). The armed craft
 * loop move must appear in a LATER pair's snapshot or CraftPlanner.spaced cannot pace it,
 * but never in its own pair's replanning snapshot (remix probe, refined re-plan, engine
 * UPGRADE/retake all replan the same generation after arming).
 */
class PairPreparerCraftPacingTest {

    private fun craftPlan(generation: Long, move: CraftMove) = TransitionPlanV1(
        planId = "plan-$generation", generation = generation, outTrackId = "A", inTrackId = "B",
        djLevel = CoreDjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 0L, frozenEntryMs = 0L, swapDownbeatMs = 16_000L, overlapDurationMs = 32_000L,
        barDurationMs = 2_000L, recipeId = "S2", recipeName = "Phrase Blend",
        choreography = Vc108Choreography(
            DjTechnique.PHRASE_BLEND, beatMatched = true,
            craft = CraftBlend(move, 8, if (move == CraftMove.HOOK_BUILD_DROP) 0 else 4),
        ),
    )

    private fun newPreparer(scope: CoroutineScope): PairPreparer = PairPreparer(
            scope = scope,
            analysisFor = { TrackAnalysis(trackId = it) },
            analysisUpdates = MutableSharedFlow(),
            canUseStems = { false },
            planSelector = TransitionPlanSelector { null },
            capabilities = { 0 },
            decodeRegion = { _, _, _, _ -> null },
            separateStems = { _, _, _, _, _, _ -> null },
            mainDispatcher = Dispatchers.Unconfined,
            fullStructureWaitMs = 0L,
        )

    @Test
    fun armedCraftLoopMoveAppearsInHistorySnapshotBeforeItRecordsDone() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(8L))

            val hook = craftPlan(7L, CraftMove.HOOK_BUILD_DROP)
            preparer.noteArmedCraftMove(hook)
            // Same pair replanning (generation 7): its own armed move must not block itself.
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(7L))
            // Next pair (generation 8) planned before the armed move records done: carry it last.
            assertEquals(listOf("HOOK_BUILD_DROP"), preparer.recentRecipeIdsSnapshot(8L))

            preparer.recordCompletedPlan(7L, hook)
            // Recorded once at done: no duplicate entry.
            assertEquals(listOf("HOOK_BUILD_DROP"), preparer.recentRecipeIdsSnapshot(8L))
            assertEquals(listOf("HOOK_BUILD_DROP"), preparer.recentRecipeIdsSnapshot(7L))

            // A plain floor arm supersedes the pending move; a loop arm replaces it.
            preparer.noteArmedCraftMove(craftPlan(8L, CraftMove.MARRIED))
            assertEquals(listOf("HOOK_BUILD_DROP"), preparer.recentRecipeIdsSnapshot(9L))
            preparer.noteArmedCraftMove(craftPlan(9L, CraftMove.PHRASE_LOOP_CARRY))
            assertEquals(listOf("HOOK_BUILD_DROP"), preparer.recentRecipeIdsSnapshot(9L))
            assertEquals(listOf("HOOK_BUILD_DROP", "PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(10L))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun cancelledGenerationClearsItsPendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            preparer.noteArmedCraftMove(craftPlan(7L, CraftMove.HOOK_BUILD_DROP))
            assertEquals(listOf("HOOK_BUILD_DROP"), preparer.recentRecipeIdsSnapshot(8L))
            preparer.cancelPreparation(7L)
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(8L))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun invalidatedGenerationClearsItsPendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            preparer.noteArmedCraftMove(craftPlan(7L, CraftMove.PHRASE_LOOP_CARRY))
            assertEquals(listOf("PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(8L))
            preparer.invalidate("test")
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(8L))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun skippedGenerationClearsItsPendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        lateinit var preparer: PairPreparer
        val cancellations = CopyOnWriteArrayList<Long>()
        val adapter = object : MixDeckAdapter {
            override fun startPrepare(pair: PairKey, generation: Long, djLevel: CoreDjLevel, positionMs: Long,
                minExitMs: Long?, preferNoStemVariant: Boolean, excludedRecipeIds: Set<String>) = Unit
            // Mirrors PrepCoordinator.cancelPrepare: the machine's CancelPrepare effect lands here.
            override fun cancelPrepare(generation: Long) {
                cancellations += generation
                preparer.cancelPreparation(generation)
            }
            override fun prepareRendererOffThread(planId: String, generation: Long, useNoStemVariant: Boolean) = Unit
            override fun armTransition(planId: String, generation: Long, atMs: Long, btLatencyOffsetMs: Long) = Unit
            override fun disarmTransition(planId: String, generation: Long) = Unit
            override fun startTransition(planId: String, generation: Long) = Unit
            override fun pauseBothInSync(generation: Long, byUser: Boolean) = Unit
            override fun resumeBothInSync(generation: Long) = Unit
            override fun retireDeck(deck: DeckTarget, generation: Long, preserveSurvivor: Boolean) = Unit
            override fun completeHandover(planId: String, generation: Long) = Unit
        }
        val execution = MixExecutor(adapter)
        preparer = newPreparer(scope)
        try {
            preparer.attachExecutionBridge(execution)
            val gen = execution.dispatch(MixEvent.NextKnown(PairKey("A", "B", "slot"), 0L, CoreDjLevel.FESTIVAL))
                .first.generation
            preparer.noteArmedCraftMove(craftPlan(gen, CraftMove.HOOK_BUILD_DROP))
            assertEquals(listOf("HOOK_BUILD_DROP"), preparer.recentRecipeIdsSnapshot(gen + 1))
            execution.dispatch(MixEvent.UserSkip)
            assertTrue("skip must cancel prepare $gen, got $cancellations", cancellations.contains(gen))
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(gen + 1))
        } finally {
            preparer.release()
            execution.close()
            scope.cancel()
        }
    }

    @Test
    fun fallbackEngineCompletionClearsItsPendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            val hook = craftPlan(7L, CraftMove.HOOK_BUILD_DROP)
            preparer.noteArmedCraftMove(hook)
            preparer.completeEngineMix(hook, outcome = "FALLBACK")
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(8L))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun safetyNetDoneClearsItsPendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            val hook = craftPlan(7L, CraftMove.HOOK_BUILD_DROP)
            preparer.noteArmedCraftMove(hook)
            val receipt = EngineMixReceipt(
                planId = hook.planId, generation = 7L, outcome = "DONE", safetyNet = true,
                originFrame = 0L, firstInFrame = 0L, takeoverFrame = 0L, handoverFrame = 0L,
                plannedOverlapMs = 16_000L,
            )
            preparer.completeEngineMix(hook, outcome = "DONE", receipt = receipt)
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(8L))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun staleClearKeepsNewerPendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            preparer.noteArmedCraftMove(craftPlan(9L, CraftMove.PHRASE_LOOP_CARRY))
            preparer.clearPendingCraftMove(7L)
            assertEquals(listOf("PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(10L))
            preparer.cancelPreparation(7L)
            assertEquals(listOf("PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(10L))
            preparer.clearPendingCraftMove(9L)
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(10L))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun standalonePendingCraftMoveAppearsForMachinePairSnapshot() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            val standaloneGen = 1L shl 50
            preparer.noteArmedCraftMove(craftPlan(standaloneGen, CraftMove.PHRASE_LOOP_CARRY))
            assertEquals(listOf("PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(42L))
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(standaloneGen))
            assertEquals(listOf("PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(standaloneGen + 1))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun standaloneCompletionDoesNotSuppressLaterMachinePendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            val standaloneGen = (1L shl 50) + 5L
            preparer.recordCompletedPlan(standaloneGen, craftPlan(standaloneGen, CraftMove.PHRASE_LOOP_CARRY))
            preparer.noteArmedCraftMove(craftPlan(41L, CraftMove.HOOK_BUILD_DROP))
            assertEquals(
                listOf("PHRASE_LOOP_CARRY", "HOOK_BUILD_DROP"),
                preparer.recentRecipeIdsSnapshot(42L),
            )
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun completedPlanClearsOnlyItsOwnPendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            preparer.noteArmedCraftMove(craftPlan(41L, CraftMove.PHRASE_LOOP_CARRY))
            preparer.recordCompletedPlan(50L, craftPlan(50L, CraftMove.MARRIED))
            assertEquals(listOf("S2", "PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(42L))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun engineArmedDropWithoutCompletionClearsPendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = newPreparer(scope)
        try {
            preparer.noteArmedCraftMove(craftPlan(7L, CraftMove.HOOK_BUILD_DROP))
            assertEquals(listOf("HOOK_BUILD_DROP"), preparer.recentRecipeIdsSnapshot(8L))
            preparer.clearEngineArmedCraftMove()
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(8L))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun skipFromMachineArmedClearsPendingCraftMoveWithoutCompletion() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val adapter = object : MixDeckAdapter {
            override fun startPrepare(pair: PairKey, generation: Long, djLevel: CoreDjLevel, positionMs: Long,
                minExitMs: Long?, preferNoStemVariant: Boolean, excludedRecipeIds: Set<String>) = Unit
            // UserSkip from Armed reduces to Idle with CancelPrepare, whose adapter hook is a no-op
            // here, so clearing can only come from leaving the Armed state in MixExecutor.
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
        val execution = MixExecutor(adapter)
        val preparer = newPreparer(scope)
        try {
            preparer.attachExecutionBridge(execution)
            val gen = execution.dispatch(MixEvent.NextKnown(PairKey("A", "B", "slot"), 0L, CoreDjLevel.FESTIVAL))
                .first.generation
            val frozen = craftPlan(gen, CraftMove.MARRIED).copy(
                frozenExitMs = 28_000L, frozenEntryMs = 2_000L, swapDownbeatMs = 28_500L,
                overlapDurationMs = 1_000L, barDurationMs = 500L,
            )
            execution.dispatch(MixEvent.PlanFrozen(frozen, gen))
            execution.dispatch(MixEvent.RegionsReady(frozen.planId, gen))
            execution.dispatch(MixEvent.RendererPrepared(frozen.planId, gen))
            execution.dispatch(MixEvent.Tick(23_000L))
            assertTrue("expected Armed before skip, was ${execution.currentState()}", execution.currentState() is MixState.Armed)

            val loop = craftPlan(gen, CraftMove.PHRASE_LOOP_CARRY)
            preparer.noteArmedCraftMove(loop)
            execution.dispatch(MixEvent.UserSkip)
            assertTrue("expected exit from Armed after skip, was ${execution.currentState()}",
                execution.currentState() !is MixState.Armed)
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(gen + 1))
        } finally {
            preparer.release()
            execution.close()
            scope.cancel()
        }
    }

    @Test
    fun abandonPreparationKeepsStillArmedPairPendingCraftMove() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val inlineExecutor = object : java.util.concurrent.AbstractExecutorService() {
            private var shut = false
            override fun execute(command: Runnable) = command.run()
            override fun shutdown() { shut = true }
            override fun shutdownNow(): MutableList<Runnable> { shut = true; return mutableListOf() }
            override fun isShutdown(): Boolean = shut
            override fun isTerminated(): Boolean = shut
            override fun awaitTermination(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean = true
        }
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { TrackAnalysis(trackId = it) },
            analysisUpdates = MutableSharedFlow(),
            analysisRunningFor = { true },
            requestAnalysis = {},
            fullStructureWaitMs = 60_000L,
            analysisWaitTimeoutMs = 600_000L,
            canUseStems = { false },
            planSelector = TransitionPlanSelector { null },
            capabilities = { 0 },
            decodeRegion = { _, _, _, _ -> null },
            separateStems = { _, _, _, _, _, _ -> null },
            mainDispatcher = Dispatchers.Unconfined,
            executor = inlineExecutor,
        )
        try {
            val req = PrepRequest(
                PrepTrack("A", 200.0), PrepTrack("B", 200.0),
                com.music.bitchord.playback.smart.choreo.DjLevel.CLUB, 10.0, 8_000,
            )
            preparer.trigger(req, force = true)
            val gen = preparer.state.value!!.generation
            // While not armed/running, an abandon that takes effect drops its unplayed move.
            preparer.noteArmedCraftMove(craftPlan(gen, CraftMove.HOOK_BUILD_DROP))
            preparer.abandonPreparation(gen, req, RefusalReason.THERMAL_THROTTLED, "test_abandon", allowPrepared = true)
            assertEquals(PrepState.IDLE, preparer.state.value?.state)
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(gen + 1))

            // Once ARMED for playback, an abandon attempt that leaves it ARMED must keep its move.
            preparer.markArmed("A", "B")
            assertEquals(PrepState.ARMED, preparer.state.value?.state)
            preparer.noteArmedCraftMove(craftPlan(gen, CraftMove.PHRASE_LOOP_CARRY))
            preparer.abandonPreparation(gen, req, RefusalReason.THERMAL_THROTTLED, "test_abandon", allowPrepared = true)
            assertEquals(PrepState.ARMED, preparer.state.value?.state)
            assertEquals(listOf("PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(gen + 1))
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun handingOverKeepsPendingCraftMoveAndDoneRecordsItOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val adapter = object : MixDeckAdapter {
            override fun startPrepare(pair: PairKey, generation: Long, djLevel: CoreDjLevel, positionMs: Long,
                minExitMs: Long?, preferNoStemVariant: Boolean, excludedRecipeIds: Set<String>) = Unit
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
        val execution = MixExecutor(adapter)
        val preparer = newPreparer(scope)
        try {
            preparer.attachExecutionBridge(execution)
            val gen = execution.dispatch(MixEvent.NextKnown(PairKey("A", "B", "slot"), 0L, CoreDjLevel.FESTIVAL))
                .first.generation
            val frozen = craftPlan(gen, CraftMove.PHRASE_LOOP_CARRY).copy(
                frozenExitMs = 10_000L, frozenEntryMs = 2_000L, swapDownbeatMs = 10_500L,
                overlapDurationMs = 1_000L, barDurationMs = 500L,
            )
            execution.dispatch(MixEvent.PlanFrozen(frozen, gen))
            execution.dispatch(MixEvent.RegionsReady(frozen.planId, gen))
            execution.dispatch(MixEvent.RendererPrepared(frozen.planId, gen))
            execution.dispatch(MixEvent.Tick(8_000L))
            assertTrue("expected Armed, was ${execution.currentState()}", execution.currentState() is MixState.Armed)
            preparer.noteArmedCraftMove(frozen)
            execution.dispatch(MixEvent.Tick(10_000L))
            assertTrue("expected Running, was ${execution.currentState()}", execution.currentState() is MixState.Running)
            execution.dispatch(MixEvent.Tick(11_000L))
            assertTrue("expected HandingOver, was ${execution.currentState()}", execution.currentState() is MixState.HandingOver)

            assertEquals(listOf("PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(gen + 1))
            assertEquals(emptyList<String>(), preparer.recentRecipeIdsSnapshot(gen))

            // Production order in BailFallbackHandler: markDone (recordCompletedPlan) then HandoverComplete.
            preparer.recordCompletedPlan(gen, frozen)
            execution.dispatch(MixEvent.HandoverComplete)
            assertTrue("expected Done, was ${execution.currentState()}", execution.currentState() is MixState.Done)
            assertEquals(listOf("PHRASE_LOOP_CARRY"), preparer.recentRecipeIdsSnapshot(gen + 1))
        } finally {
            preparer.release()
            execution.close()
            scope.cancel()
        }
    }
}
