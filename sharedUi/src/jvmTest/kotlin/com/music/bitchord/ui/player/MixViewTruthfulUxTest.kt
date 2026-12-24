package com.music.bitchord.ui.player

import com.music.bitchord.playback.smart.*
import com.music.bitchord.playback.smart.choreo.DjLevel
import kotlin.test.*

class MixViewTruthfulUxTest {
    private val ready = MixInspectorState(1, MixInspectorTrack("a", "A"), MixInspectorTrack("b", "B"),
        DjLevel.FESTIVAL, phase = MixInspectorPhase.PREPARED, nativeSessionReady = true)

    @Test fun mixNowReadinessUsesExecutionFactsForBothNativeTiers() {
        for (label in listOf("4-Stem", "LR4 EQ", "Native", "Vocal-Stem"))
            assertTrue(mixNowActionReady(false, ready.copy(engineTierLabel = label)))
        assertFalse(mixNowActionReady(false, ready.copy(nativeSessionReady = false)))
        for (phase in listOf(MixInspectorPhase.ARMED, MixInspectorPhase.RUNNING, MixInspectorPhase.DONE))
            assertFalse(mixNowActionReady(true, ready.copy(phase = phase)))
    }

    @Test fun captionHoldsTheMixBeingHeardUntilItEnds() {
        val key = MixInspectorKey(7, "a", "b")
        val heard = AutomixCaptionHeld("Seamless Mix", "164 → 130 BPM", key)
        // While mixing, the caption is captured under that mix's key.
        val (shownMixing, held) = automixCaptionDisplay("mixing", MixInspectorPhase.RUNNING, key, heard.headline, heard.detail, null)
        assertEquals(heard, shownMixing); assertEquals(heard, held)
        // At the hand-over the live status is already the next pair, but the
        // heard mix is still running under the same key: its numbers stay.
        val (shownTail, heldTail) = automixCaptionDisplay("ready", MixInspectorPhase.RUNNING, key, "Seamless Mix", "130 → 100 BPM", held)
        assertEquals(heard, shownTail); assertEquals(heard, heldTail)
        // Once that mix has ended, the next pair's caption takes over.
        val (shownNext, heldNext) = automixCaptionDisplay("ready", MixInspectorPhase.ARMED, key, "Seamless Mix", "130 → 100 BPM", heldTail)
        assertEquals("130 → 100 BPM", shownNext.detail); assertNull(heldNext)
    }

    @Test fun captionCannotStickToAnEarlierGenerationStillReadingRunning() {
        val heardKey = MixInspectorKey(7, "a", "b")
        val held = AutomixCaptionHeld("Seamless Mix", "164 → 130 BPM", heardKey)
        // Skip/seek/queue change: a new generation still reads RUNNING, but
        // under a different key — the held caption must not survive it.
        val (shown, nextHeld) = automixCaptionDisplay(
            "ready", MixInspectorPhase.RUNNING, MixInspectorKey(8, "b", "c"), "Seamless Mix", "130 → 100 BPM", held,
        )
        assertEquals("130 → 100 BPM", shown.detail); assertNull(nextHeld)
        // And with no inspector at all (skip before the next pair publishes).
        val (shownSkip, heldSkip) = automixCaptionDisplay("ready", null, null, "Seamless Mix", "130 → 100 BPM", held)
        assertEquals("130 → 100 BPM", shownSkip.detail); assertNull(heldSkip)
    }

    @Test fun popupReasonKeepsTechnicalTokensOutOfMusicalCopy() {
        val reason = automixReasonLine(AutomixStatus("Mix in 0:18 · 8 bars · Drop Swap", "", "mix", .2f,
            honestMove = "Drop Swap · LR4 EQ", reason = "renderMs=20 kickLagMs=2 lufsDelta=0 cpuUs=300 tier=SAFE_TIER0 NATIVE_PCM",
            actualDeckOverlapMs = 16_000, overlapBars = 8))
        assertEquals("Drop Swap, 8 bars", reason)
    }
}
