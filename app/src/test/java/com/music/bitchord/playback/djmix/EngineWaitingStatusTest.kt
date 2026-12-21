package com.music.bitchord.playback.djmix

import androidx.media3.common.MediaItem
import com.music.bitchord.data.settings.TrackAnalysisState
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachine.EngineStep
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.playback.engine.EnginePlayer
import com.music.bitchord.playback.smart.AutomixStatus
import com.music.bitchord.playback.smart.TrackAnalysis
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The engine's waiting line follows the plan: pending analysis stays pending, a real crossfade is named, and "No mix" is only a genuine fault. */
class EngineWaitingStatusTest {
    @After fun tearDown() { unmockkAll() }

    private val outItem = MediaItem.Builder().setMediaId("out-1").build()
    private val inItem = MediaItem.Builder().setMediaId("in-2").build()

    private fun status(
        step: EngineStep,
        prep: PrepState = PrepState.PLANNED,
        outState: TrackAnalysisState = TrackAnalysisState.ANALYSED,
        inState: TrackAnalysisState = TrackAnalysisState.ANALYSED,
        outUsable: Boolean = true,
        inUsable: Boolean = true,
        heatDeferred: Boolean = false,
    ): AutomixStatus {
        val idle = MixState.Idle(generation = 1L, djLevel = CoreDjLevel.CLUB)
        val uiFlow = MutableStateFlow(MixMachine.uiStateFor(idle, MixMachineConfig.DEFAULT))
        val executor = mockk<MixExecutor>(relaxed = true)
        every { executor.uiState } returns uiFlow
        every { executor.currentState() } returns idle

        val player = mockk<EnginePlayer>(relaxed = true)
        every { player.currentMediaItem } returns outItem
        every { player.nextMediaItemIndex } returns 1
        every { player.getMediaItemAt(1) } returns inItem
        every { player.upcomingMix } returns null
        every { player.automixScreen } returns null
        every { player.prepState() } returns prep
        every { player.stepName() } returns step.name
        every { player.deferredByHeat() } returns heatDeferred
        every { player.verdict() } returns when (step) {
            EngineStep.CROSSFADE ->
                if (heatDeferred) MixVerdict.ThermalDeferred(detail = "thermal_deferred")
                else MixVerdict.Floor(plan = null, detail = "fallback_crossfade")
            EngineStep.GAPLESS -> MixVerdict.AbstainGapless(RefusalReason.GAPLESS_HANDOFF, "gapless")
            EngineStep.EXO_BOUNDARY -> MixVerdict.AbstainGapless(RefusalReason.SOURCE_UNAVAILABLE, "source_unavailable")
            EngineStep.UPGRADE, EngineStep.FLOOR, EngineStep.LATER_FLOOR -> null
        }
        every { player.currentPosition } returns 0L

        val outAnalysis = TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = "out-1", bpm = if (outUsable) 120.0 else 0.0)
        val inAnalysis = TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = "in-2", bpm = if (inUsable) 124.0 else 0.0)
        val host = mockk<MixStatusHost>(relaxed = true)
        every { host.enginePlayer() } returns player
        every { host.mixExecutor } returns executor
        every { host.analysisFor(outItem) } returns outAnalysis
        every { host.analysisFor(inItem) } returns inAnalysis
        every { host.stateOf(outItem, any()) } returns outState
        every { host.stateOf(inItem, any()) } returns inState
        return MixStatusDescriber(host).describeAutomix(player, outItem)
    }

    @Test fun pendingAnalysisNeverShowsNoMix() {
        for (state in listOf(TrackAnalysisState.WAITING, TrackAnalysisState.ANALYSING)) {
            val s = status(EngineStep.UPGRADE, PrepState.BUILDING, outState = TrackAnalysisState.ANALYSED, inState = state)
            assertFalse("pending $state must not say No mix: ${s.headline}", s.headline.contains("No mix"))
            assertTrue("pending $state should be Analysing… or Preparing mix, got ${s.headline}",
                s.headline == "Analysing…" || s.headline == "Preparing mix")
        }
        // A refused ladder while REFINING still waits for the full pass: pending, not a no-mix outcome.
        val refining = status(EngineStep.UPGRADE, PrepState.PLANNED, inState = TrackAnalysisState.REFINING)
        assertEquals("Preparing mix", refining.headline)
        assertFalse(refining.headline.contains("No mix"))
        // Even if the step were somehow terminal, pending analysis wins over any no-mix / crossfade label.
        val pendingOverTerminal = status(EngineStep.CROSSFADE, PrepState.ARMED, inState = TrackAnalysisState.ANALYSING)
        assertEquals("Analysing…", pendingOverTerminal.headline)
    }

    @Test fun chosenCrossfadeIsNamedAsTheRealTransition() {
        val s = status(EngineStep.CROSSFADE, PrepState.ARMED)
        assertEquals("Crossfade", s.headline)
        assertEquals("crossfade", s.style)
        assertEquals("Crossfade", s.rung)
        assertEquals("Simple crossfade", s.reason)
        assertFalse(s.headline.contains("No mix"))
        // Heat deferral also lands on the plain crossfade, never "No mix · phone is hot".
        val hot = status(EngineStep.CROSSFADE, PrepState.ARMED, heatDeferred = true)
        assertEquals("Crossfade", hot.headline)
        assertFalse(hot.headline.contains("No mix"))
        // Failed analysis with a real crossfade available is still a crossfade, not "No mix · no clear beat".
        val failed = status(EngineStep.CROSSFADE, PrepState.ARMED,
            outState = TrackAnalysisState.FAILED, outUsable = false)
        assertEquals("Crossfade", failed.headline)
        assertFalse(failed.headline.contains("No mix"))
    }

    @Test fun gaplessIsOnlyStraightIntoTheNextAndNoMixIsOnlyASourceFault() {
        val gap = status(EngineStep.GAPLESS, PrepState.IDLE)
        assertEquals("Straight into the next track", gap.headline)
        assertFalse(gap.headline.contains("No mix"))
        val fault = status(EngineStep.EXO_BOUNDARY, PrepState.IDLE)
        assertTrue("only a genuine source fault keeps No mix: ${fault.headline}", fault.headline.contains("No mix"))
    }
}
