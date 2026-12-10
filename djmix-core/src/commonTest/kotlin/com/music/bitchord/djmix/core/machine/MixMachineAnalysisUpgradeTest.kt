package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TelemetryEventType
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
