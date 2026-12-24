package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TelemetryEventType
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MixMachineAnalysisUpgradeTest {
    private val pair = PairKey("A", "B", "slot-1")

    private fun refused(): MixState.Failed {
        var state = MixMachine.reduce(MixState.Idle(), MixEvent.NextKnown(pair, 10_000L, DjLevel.CLUB)).first
        state = MixMachine.reduce(state, MixEvent.AnalysisReady("A", AnalysisLevel.HEAD_TAIL, state.generation)).first
        state = MixMachine.reduce(state, MixEvent.AnalysisReady("B", AnalysisLevel.FULL, state.generation)).first
        return MixMachine.reduce(state, MixEvent.PrepAbandoned(state.generation,
            RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "no-compatible-acoustic-placement")).first as MixState.Failed
    }

    private fun upgrade(generation: Long) = MixEvent.AnalysisUpgradeAvailable(
        pair, generation, AnalysisLevel.FULL, AnalysisLevel.FULL,
        positionMs = 100_000L, exitMs = 160_000L, barDurationMs = 2_000L,
    )

    @Test
    fun refusedHeadTailReplansOnceOnFullWithLeadAndLogsReason() {
        val failed = refused()
        assertEquals(AnalysisLevel.HEAD_TAIL, failed.outAnalysisLevel)
        assertEquals(AnalysisLevel.FULL, failed.inAnalysisLevel)
        val event = upgrade(failed.generation)
        val (next, effects) = MixMachine.reduce(failed, event)
        val preparing = assertIs<MixState.Preparing>(next)
        assertEquals(failed.generation + 1L, preparing.generation)
        assertEquals(pair, preparing.pair)
        assertEquals(event.positionMs, preparing.lastPositionMs)
        assertEquals(AnalysisLevel.FULL, preparing.outAnalysisLevel)
        val start = effects.filterIsInstance<MixEffect.StartPrepare>().single()
        assertEquals(preparing.generation, start.generation)
        assertEquals(event.positionMs, start.positionMs)
        assertTrue(effects.filterIsInstance<MixEffect.Emit>().any {
            it.telemetry.eventType == TelemetryEventType.MIX_PREP_STARTED &&
                it.telemetry.detail?.startsWith("replanned_on_analysis_upgrade|") == true
        })
        assertSame(preparing, MixMachine.reduce(preparing, event).first)

        val refusedFull = MixMachine.reduce(preparing, MixEvent.PrepAbandoned(preparing.generation,
            RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "still-no-placement")).first
        val (unchanged, repeatedEffects) = MixMachine.reduce(refusedFull, upgrade(refusedFull.generation))
        assertSame(refusedFull, unchanged)
        assertTrue(repeatedEffects.isEmpty(), "Identical FULL evidence must not retry a refused plan")
    }

    @Test
    fun refusesAtOrAfterUpgradeDeadlineAndRejectsUnchangedOrStaleEvidence() {
        val failed = refused()
        val event = upgrade(failed.generation)
        val deadline = event.exitMs - MixMachineConfig.DEFAULT.commitLeadMs(event.barDurationMs) - 15_000L
        for (rejected in listOf(
            event.copy(positionMs = deadline), event.copy(positionMs = event.exitMs),
            event.copy(outLevel = AnalysisLevel.HEAD_TAIL), event.copy(inLevel = AnalysisLevel.NONE),
            event.copy(generation = failed.generation - 1L),
            event.copy(pair = pair.copy(occurrenceToken = "slot-2")),
        )) {
            val (next, effects) = MixMachine.reduce(failed, rejected)
            assertSame(failed, next)
            assertTrue(effects.isEmpty())
        }
        assertIs<MixState.Preparing>(MixMachine.reduce(failed, event.copy(positionMs = deadline - 1L)).first)
    }

    private fun handoff(planId: String, exitMs: Long, recipeId: String) = TransitionPlanV1(
        planId = planId, generation = 1L, outTrackId = pair.outTrackId, inTrackId = pair.inTrackId,
        djLevel = DjLevel.CLUB, geometry = TransitionGeometry.BRIDGE,
        frozenExitMs = exitMs, frozenEntryMs = exitMs - 16_000L, swapDownbeatMs = exitMs,
        overlapDurationMs = 8_000L, barDurationMs = 2_000L, recipeId = recipeId, recipeName = recipeId,
    )

    @Test
    fun lateFullAnalysisLeavesTheHandoffTimelineIdenticalToNoAnalysis() {
        val config = MixMachineConfig.DEFAULT
        val accepted = handoff("head-tail", exitMs = 160_000L, recipeId = "S5")
        val full = handoff("full-upgrade", exitMs = 190_000L, recipeId = "S3")
        val deadline = MixMachine.fullUpgradeDeadlineMs(accepted, full, config)
        assertEquals(137_000L, deadline)

        // Control: before the deadline the same replacement is admitted, and even then it only swaps the ready plan.
        val early = MixState.Ready(pair, 1L, DjLevel.CLUB, accepted, rendererPrepared = true, lastPositionMs = deadline - 1L)
        val (swapped, swapEffects) = MixMachine.reduce(early, MixEvent.PlanUpgradeReady(accepted.planId, full, 1L), config)
        assertEquals(full, assertIs<MixState.Ready>(swapped).plan)
        assertEquals(listOf(TelemetryEventType.MIX_PLAN_FROZEN, TelemetryEventType.MIX_READY),
            swapEffects.filterIsInstance<MixEffect.Emit>().map { it.telemetry.eventType })
        assertEquals(3, swapEffects.size)

        // One handoff, two runs over the same playback positions: one without the optional analysis, one where it lands after the deadline.
        val ticks = listOf(100_000L, deadline, deadline + 1L, 152_000L, 160_000L, 168_000L)
        val lateArrivals = listOf(
            MixEvent.AnalysisUpgradeAvailable(pair, 1L, AnalysisLevel.FULL, AnalysisLevel.FULL,
                positionMs = deadline + 1L, exitMs = accepted.frozenExitMs, barDurationMs = accepted.barDurationMs),
            MixEvent.PlanUpgradeReady(accepted.planId, full, 1L),
        )
        var neverArrives: MixState = MixState.Ready(pair, 1L, DjLevel.CLUB, accepted, rendererPrepared = true, lastPositionMs = 10_000L)
        var arrivesLate: MixState = neverArrives
        val steps = mutableListOf<Pair<MixState, List<MixEffect>>>()
        for (position in ticks) {
            val baseline = MixMachine.reduce(neverArrives, MixEvent.Tick(position, true), config)
            val late = MixMachine.reduce(arrivesLate, MixEvent.Tick(position, true), config)
            assertEquals(baseline, late, "tick at $position must reduce identically")
            neverArrives = baseline.first
            arrivesLate = late.first
            steps += baseline
            if (arrivesLate !is MixState.Ready || position >= deadline) {
                for (event in lateArrivals) {
                    val (unchanged, effects) = MixMachine.reduce(arrivesLate, event, config)
                    assertSame(arrivesLate, unchanged, "$event at $position must be inert in ${arrivesLate.stateKind}")
                    assertTrue(effects.isEmpty(), "$event at $position must not emit effects in ${arrivesLate.stateKind}")
                }
            }
        }

        val armed = assertIs<MixState.Armed>(steps[3].first)
        assertEquals(accepted.planId, armed.plan.planId)
        val arm = steps[3].second.filterIsInstance<MixEffect.Arm>().single()
        assertEquals(accepted.planId, arm.planId)
        assertEquals(accepted.frozenExitMs, arm.atMs)
        val running = assertIs<MixState.Running>(steps[4].first)
        assertEquals(accepted.planId, running.plan.planId)
        assertEquals(accepted.frozenExitMs, running.startedAtMs)
        assertEquals(listOf(accepted.planId), steps[4].second.filterIsInstance<MixEffect.Start>().map { it.planId })
        assertEquals(accepted.planId, assertIs<MixState.HandingOver>(steps[5].first).plan.planId)
        assertEquals(neverArrives, arrivesLate)
    }

    @Test
    fun skipSeekAndQueueChangeInvalidateTheOldUpgrade() {
        val failed = refused()
        for (invalidate in listOf(
            MixEvent.UserSkip, MixEvent.UserSeek(20_000L),
            MixEvent.QueueEdited("C", 20_000L, "slot-2"),
        )) {
            val invalidated = MixMachine.reduce(failed, invalidate).first
            val (next, effects) = MixMachine.reduce(invalidated, upgrade(failed.generation))
            assertSame(invalidated, next)
            assertTrue(effects.isEmpty())
        }
    }
}
