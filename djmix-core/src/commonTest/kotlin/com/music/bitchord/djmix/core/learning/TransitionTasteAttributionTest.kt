package com.music.bitchord.djmix.core.learning

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TransitionTasteAttributionTest {
    private val firstIn = 100_000L
    private val takeover = 200_000L

    @Test
    fun skipUsesTheCausalWindowAndRejectsEarlyTrackBrowsing() {
        assertNull(TransitionTasteAttribution.skip(firstIn, takeover, firstIn - 1, 100_000, 200_000))
        assertNull(TransitionTasteAttribution.skip(firstIn, takeover, firstIn, 39_999, 200_000))
        assertEquals(
            TasteSignal.EarlySkipWithin15s,
            TransitionTasteAttribution.skip(firstIn, takeover, firstIn, 40_000, 200_000),
        )
        assertEquals(
            TasteSignal.EarlySkipWithin15s,
            TransitionTasteAttribution.completedSkip(firstIn, takeover, takeover + 5_000 * 48),
        )
        assertNull(TransitionTasteAttribution.completedSkip(firstIn, takeover, takeover + 5_000 * 48 + 1))
    }

    @Test
    fun replayRequiresCrossingTheLandingBackwards() {
        assertEquals(
            TasteSignal.TransitionReplay,
            TransitionTasteAttribution.seek(firstIn, takeover, takeover + 10_000, takeover - 1),
        )
        assertEquals(
            TasteSignal.SeekBackDuringMix,
            TransitionTasteAttribution.seek(firstIn, takeover, takeover - 1_000, firstIn),
        )
        assertNull(TransitionTasteAttribution.seek(firstIn, takeover, takeover + 1, takeover + 2))
        assertNull(TransitionTasteAttribution.seek(firstIn, takeover, firstIn - 1_000, 0))
        assertEquals(0.30, ContextOutcome(replayAtMs = 1).value, 0.0)
    }
}
