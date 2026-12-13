package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class GaplessStartTest {
    @Test fun usesSoundNotTheFirstBeat() {
        assertEquals(12001L, gaplessStartFrame(0.25002, 48000L))
    }

    @Test fun invalidOrStaleAnalysisNeverSkipsTheTrack() {
        for (value in listOf(null, -0.5, Double.NaN, Double.POSITIVE_INFINITY, 1.0, 2.0)) {
            assertEquals(0L, gaplessStartFrame(value, 48000L))
        }
    }
}
