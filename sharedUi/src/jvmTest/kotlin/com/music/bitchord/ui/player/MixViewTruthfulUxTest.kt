package com.music.bitchord.ui.player

import com.music.bitchord.djmix.core.contracts.MixVerdict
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
            actualDeckOverlapMs = 16_000, overlapBars = 8,
            audibleOverlapSec = 16.0, audibleOverlapBars = 8.0))
        assertEquals("Drop Swap, about 8 bars together", reason)
    }

    @Test fun captionHoldsThroughTheTailAfterTakeoverButNotAfterSkip() {
        val heardKey = MixInspectorKey(7, "a", "b")
        val held = AutomixCaptionHeld("Mixing · Muffle-In", "164 → 130 BPM", heardKey)
        // Takeover shown: inspector already names the next pair, the incoming song
        // is playing and its tail is still sounding — the heard caption stays.
        val (shownTail, heldTail) = automixCaptionDisplay(
            "ready", MixInspectorPhase.ARMED, MixInspectorKey(8, "b", "c"),
            "Mix in 0:42", "130 → 100 BPM", held, liveCurrentId = "b",
        )
        assertEquals(held, shownTail); assertEquals(held, heldTail)
        // Skip away from that song: the hold releases at once.
        val (shownSkip, heldSkip) = automixCaptionDisplay(
            "ready", MixInspectorPhase.ARMED, MixInspectorKey(9, "x", "y"),
            "Mix in 0:42", "130 → 100 BPM", held, liveCurrentId = "x",
        )
        assertEquals("130 → 100 BPM", shownSkip.detail); assertNull(heldSkip)
        // Seek back to the outgoing song: also releases (current is the out track).
        val (shownBack, heldBack) = automixCaptionDisplay(
            "ready", MixInspectorPhase.ARMED, heardKey,
            "Mix in 0:18", "164 → 130 BPM", held, liveCurrentId = "a",
        )
        assertEquals("164 → 130 BPM", shownBack.detail); assertNull(heldBack)
    }

    @Test fun expandedDetailSaysTheMoveOnceAndCallsAQuickSwapQuick() {
        val status = AutomixStatus(
            headline = "Mixing · Muffle-In & Drop Open",
            detail = "164 → 130 BPM · Muffle-In & Drop Open",
            style = "mix", progress = 0.9f, state = "mixing",
            honestMove = "Muffle-In & Drop Open", overlapBars = 4,
            actualDeckOverlapMs = 6_314L, audibleOverlapSec = 0.6, audibleOverlapBars = 0.41,
        )
        val detail = automixCardDetail(status)
        assertEquals(
            "Quick swap, about 0.6 s together · 164 → 130 BPM",
            detail,
        )
        assertFalse(detail.contains("—"))
        // The heading names the move; the line below starts at the overlap.
        assertEquals(0, detail.split("Muffle-In & Drop Open").size - 1)
        // A fallback crossfade heading is not followed by restating it underneath.
        val crossfade = AutomixStatus(
            headline = "Crossfading", detail = "Simple crossfade", style = "crossfade",
            progress = 1f, state = "mixing", planType = "Crossfade", honestMove = "Crossfade",
        )
        assertEquals("", automixCardDetail(crossfade))
        // No audible evidence: no planned length is borrowed, absence is said instead.
        val unmeasured = automixCardDetail(status.copy(audibleOverlapSec = null, audibleOverlapBars = null))
        assertTrue(unmeasured.contains("isn't measured here"))
        assertFalse(unmeasured.contains("4 bars"))
    }

    @Test fun cardHeadlineUsesCountdownForPlannedMixesAndPillForOtherVerdicts() {
        val planned = AutomixStatus("Mix in 0:18 · Drop Swap", "", "mix", .2f,
            verdict = MixVerdict.ThermalDeferred())
        assertEquals("Cooling Down · Straight Through", automixCardHeadline(planned, "Drop Swap in 0:18"))
        val noVerdict = AutomixStatus("Mix in 0:18 · Drop Swap", "", "mix", .2f)
        assertEquals("Drop Swap in 0:18", automixCardHeadline(noVerdict, "Drop Swap in 0:18"))
    }
}
