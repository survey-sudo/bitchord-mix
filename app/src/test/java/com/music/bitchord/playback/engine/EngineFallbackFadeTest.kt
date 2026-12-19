package com.music.bitchord.playback.engine

import com.music.bitchord.playback.smart.TrackAnalysis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The safety-net fade ends where A's music ends and is long enough to hear B come in under A. */
class EngineFallbackFadeTest {
    private val rate = 48_000L

    @Test fun withNoAnalysisItFadesTheLastEightSecondsOfTheTape() {
        val fade = fallbackFadeFor(null, 200 * rate, nowFrame = 0, leadFrames = rate)!!
        assertEquals(192 * rate, fade.startFrame)
        assertEquals(8 * rate, fade.lengthFrames)
    }

    @Test fun itEndsAtTheContentEndOnFourBarsStartingOnADownbeat() {
        // 120 BPM: a bar is 2 s, four bars 8 s; content ends at 180 s on a 200 s tape.
        val analysis = TrackAnalysis(duration = 200.0, bpm = 120.0, contentEndTime = 180.0,
            downbeats = (0 until 100).map { it * 2.0 + .5 })
        val fade = fallbackFadeFor(analysis, 200 * rate, nowFrame = 0, leadFrames = rate)!!
        assertEquals(172.5, fade.startFrame / rate.toDouble(), 1e-6)
        assertEquals(180.0, (fade.startFrame + fade.lengthFrames) / rate.toDouble(), 1e-6)
    }

    @Test fun aLatePlayheadShortensItAndTooLateSkipsIt() {
        val late = fallbackFadeFor(null, 200 * rate, nowFrame = 195 * rate, leadFrames = rate)!!
        assertEquals(196 * rate, late.startFrame)
        assertTrue(late.lengthFrames in (3 * rate)..(4 * rate))
        assertNull(fallbackFadeFor(null, 200 * rate, nowFrame = 199 * rate, leadFrames = rate))
    }
}
