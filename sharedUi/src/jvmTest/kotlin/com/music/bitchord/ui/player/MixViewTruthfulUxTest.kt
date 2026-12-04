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

    @Test fun popupReasonKeepsTechnicalTokensOutOfMusicalCopy() {
        val reason = automixReasonLine(AutomixStatus("Mix in 0:18 · 8 bars · Drop Swap", "", "mix", .2f,
            honestMove = "Drop Swap · LR4 EQ", reason = "renderMs=20 kickLagMs=2 lufsDelta=0 cpuUs=300 tier=SAFE_TIER0 NATIVE_PCM",
            actualDeckOverlapMs = 16_000, overlapBars = 8))
        assertEquals("Drop Swap · LR4 EQ, 8 bars", reason)
    }
}
