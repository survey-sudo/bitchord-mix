package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BeatTrackerDpBarPhaseTest {

    @Test
    fun dpBarPhaseFixesSingleFalseDownbeatOnBeat3() {
        // 16 beats spaced 25 frames (0.5 s) apart = 4 bars of 4/4 at 120 BPM.
        val beatFrames = List(16) { i -> (i * 25).toDouble() }
        val downbeatLogits = FloatArray(420) { -4.0f }
        for (b in listOf(0, 4, 8, 12)) {
            downbeatLogits[beatFrames[b].toInt()] = 4.0f
        }
        // Inject one false downbeat spike on beat 6 (beat 3 of bar 2).
        downbeatLogits[beatFrames[6].toInt()] = 2.5f

        val (downbeats, beatsPerBar) = BeatTracker.trackDownbeatsDp(beatFrames, downbeatLogits)
        assertEquals(4, beatsPerBar)
        assertEquals(listOf(0, 4, 8, 12), downbeats)

        // Even if beat 4 dips negative while beat 6 spikes, cyclic DP holds 4-beat bar spacing.
        downbeatLogits[beatFrames[4].toInt()] = -0.5f
        downbeatLogits[beatFrames[6].toInt()] = 2.0f
        val (downbeatsWithDip, meterWithDip) = BeatTracker.trackDownbeatsDp(beatFrames, downbeatLogits)
        assertEquals(4, meterWithDip)
        assertEquals(listOf(0, 4, 8, 12), downbeatsWithDip)
    }

    @Test
    fun threeFourTrackSetsBeatsPerBarTo3() {
        // 18 beats spaced 25 frames apart = 6 bars of 3/4 waltz.
        val beatFrames = List(18) { i -> (i * 25).toDouble() }
        val downbeatLogits = FloatArray(470) { -4.0f }
        val expected = listOf(0, 3, 6, 9, 12, 15)
        for (b in expected) {
            downbeatLogits[beatFrames[b].toInt()] = 4.0f
        }

        val (downbeats, beatsPerBar) = BeatTracker.trackDownbeatsDp(beatFrames, downbeatLogits)
        assertEquals(3, beatsPerBar)
        assertEquals(expected, downbeats)
    }

    @Test
    fun mapperPropagatesMeterAndLongTrackVocalCoverage() {
        val durationSec = 600.0
        val headWin = CurveWindow(0.0, 50.0, FloatArray(3_000) { 0.8f })
        val tailWin = CurveWindow(540.0, 50.0, FloatArray(3_000) { 0.1f })
        val analysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = "long-waltz",
            duration = durationSec,
            bpm = 120.0,
            beatInterval = 0.5,
            beatConfidence = 0.9,
            downbeats = listOf(0.0, 1.5, 3.0),
            vocalWindows = listOf(headWin, tailWin),
            quality = TrackAnalysis.QUALITY_FULL,
            beatsPerBar = 3,
        )

        val v3 = TrackAnalysisV3Mapper.toV3("long-waltz", analysis, null)
        assertEquals(3, v3.beatsPerBar)
        assertEquals(listOf(TimeRangeMs(0L, 60_000L), TimeRangeMs(540_000L, 600_000L)), v3.vocalCoverageMs)
        assertEquals(30_000, v3.vocalPresence50fps.size)
        assertEquals(0.8f, v3.vocalPresence50fps[500])
        assertEquals(0.0f, v3.vocalPresence50fps[15_000])
        assertEquals(0.1f, v3.vocalPresence50fps[28_000])
        assertTrue(v3.vocalPresence50fps.all { it.isFinite() })

        val restored = TrackAnalysisV3Mapper.fromV3(v3)
        assertEquals(3, restored.beatsPerBar)
        assertEquals(2, restored.vocalWindows.size)

        val songMap = TrackAnalysisV3Mapper.toPhraseMap(v3)
        assertEquals(3, songMap?.beatsPerBar)
    }
}
