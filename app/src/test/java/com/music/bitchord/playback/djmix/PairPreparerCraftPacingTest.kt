package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Test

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

    @Test
    fun armedCraftLoopMoveAppearsInHistorySnapshotBeforeItRecordsDone() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = PairPreparer(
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
}
