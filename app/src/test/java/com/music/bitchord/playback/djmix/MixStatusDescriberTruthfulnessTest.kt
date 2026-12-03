package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.machine.RendererTier
import com.music.bitchord.playback.MixDebug
import com.music.bitchord.playback.smart.AutomixStatus
import com.music.bitchord.playback.smart.CommittedExecutionFacts
import com.music.bitchord.playback.smart.CommittedPhase
import com.music.bitchord.playback.smart.MixInspectorPhase
import com.music.bitchord.playback.smart.automixStatusLine
import com.music.bitchord.playback.smart.describeCommitted
import com.music.bitchord.ui.player.mixNowPermitted
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MixStatusDescriberTruthfulnessTest {
    @Test
    fun tier0BannerStaysOnTheDryMove() {
        val described = describeCommitted(
            CommittedExecutionFacts(
                phase = CommittedPhase.READY,
                usingNoStemVariant = true,
                rendererTier = RendererTier.SAFE_TIER0,
                heroUpgradeOpen = true,
                stemCount = 0,
                overlapMs = 8_000L,
                overlapBars = 4,
                recipeId = "C3",
                recipeName = "Acapella Ride",
                secondsLeft = 14,
                rawDiagnostics = "renderer_prepare_deadline_ms=45000 | remaining_lead_ms=2703",
            ),
        )
        MixDebug.reset()
        val status = truthfulAutomixStatus(
            headline = described.headline,
            detail = described.tempoKeyStrategy,
            style = "mix",
            progress = 0.4f,
            rung = described.honestMoveName,
            reason = "renderer_prepare_deadline_ms=45000 | remaining_lead_ms=2703 u0 g0 10",
            overlapBars = 4,
            actualDeckOverlapMs = 8_000L,
            technicalDetail = described.technicalDiagnostics,
            honestMove = described.honestMoveName,
            engineTierLabel = described.engineTierLabel,
        )
        assertFalse(status.headline.contains("Acapella Ride"))
        assertFalse(status.headline.contains("Stem Shuffle"))
        assertFalse(status.headline.contains("Vocal Release"))
        assertFalse(status.headline.contains("renderer_prepare_deadline_ms"))
        assertFalse(status.headline.contains("u0 g0"))
        assertFalse(status.headline.contains("fallback"))
        assertTrue(status.headline.contains("Phrase Ride · EQ"))
        assertEquals("Native LR4 EQ", status.engineTierLabel)
        assertTrue(status.technicalDetail.contains("renderer_prepare_deadline_ms=45000"))
        assertTrue(status.technicalDetail.contains("u0 g0 10"))
        val why = automixStatusLine(status)
        assertFalse(why.contains("no overlap"))
        assertFalse(why.contains("renderer_prepare_deadline_ms"))
    }

    @Test
    fun noOverlapIsAbsentWhileDecksStillShareTime() {
        val why = automixStatusLine(
            AutomixStatus(
                headline = "Mixing",
                detail = "",
                style = "mix",
                progress = 0.5f,
                rung = "Classic fallback",
                reason = "renderer still late",
                overlapBars = 0,
                actualDeckOverlapMs = 4_200L,
            ),
        )
        assertFalse(why.contains("no overlap"))
        assertFalse(why.contains("Classic fallback — no overlap"))
        val clean = automixStatusLine(
            AutomixStatus(
                headline = "Handover",
                detail = "",
                style = "mix",
                progress = 1f,
                rung = "Clean Handover",
                actualDeckOverlapMs = 180L,
                cleanHandover = true,
            ),
        )
        assertTrue(clean.contains("Clean Handover"))
    }

    @Test
    fun countdownAndMixNowKeepTheTier0Session() {
        val countdown = describeCommitted(
            CommittedExecutionFacts(phase = CommittedPhase.READY, overlapMs = 16_000L, overlapBars = 8, secondsLeft = 14),
        )
        assertEquals("Mix in 0:14 · 8 bars", countdown.headline)
        assertTrue(mixNowPermitted(canMixNow = true, phase = MixInspectorPhase.PREPARED, heroUpgradeOpen = true, safeTierReady = true))
        assertTrue(mixNowPermitted(canMixNow = false, phase = MixInspectorPhase.STEMMING, heroUpgradeOpen = true, safeTierReady = true))
        assertFalse(mixNowPermitted(canMixNow = true, phase = MixInspectorPhase.ARMED, heroUpgradeOpen = true, safeTierReady = true))
        val stamps = describeCommitted(
            CommittedExecutionFacts(
                phase = CommittedPhase.READY,
                gates = mapOf(AcousticGate.G5_KICK_LOCK to false, AcousticGate.G1_PHRASE to true),
                unavailableGates = setOf(AcousticGate.G3_SUB_BASS),
            ),
        )
        assertTrue(stamps.passedStamps.isEmpty())
        assertFalse(stamps.passedStamps.contains("Beat Locked"))
        assertFalse(stamps.passedStamps.contains("Phrase Safe"))
        assertTrue(stamps.unavailableLabels.contains("Single bass"))
    }
}
