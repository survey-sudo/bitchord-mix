package com.music.bitchord.playback.djmix

import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.TrackAnalysis
import org.junit.Assert.*
import org.junit.Test

class PlannerEvidenceFallbackTest {
    @Test fun bpmOnlyPreparationDoesNotInventHighConfidenceBarPhase() {
        val analysis = TrackAnalysis(trackId = "A", status = TrackAnalysis.STATUS_READY,
            quality = TrackAnalysis.QUALITY_HEAD, duration = 180.0, bpm = 120.0, beatConfidence = .99)
        val projected = toV3ForPlanner("A", analysis, null, null, 180.0)
        assertTrue("conservative tempo clock remains usable", projected.beatsMs.isNotEmpty())
        assertTrue("an estimated clock is not a measured high-confidence grid", projected.gridConfidence <= .3f)
        assertTrue("BPM alone cannot establish beat one", projected.downbeatsMs.isEmpty())
    }

    @Test fun measuredGridAndBarPhaseKeepTheirConfidence() {
        val beats = (0..120).map { it * .5 }
        val downbeats = (0..30).map { it * 2.0 }
        val analysis = TrackAnalysis(trackId = "A", status = TrackAnalysis.STATUS_READY,
            quality = TrackAnalysis.QUALITY_HEAD, duration = 180.0, bpm = 120.0, beatConfidence = .99,
            headBeats = BeatSide(beats, downbeats, 120.0, .99), downbeats = downbeats)
        val projected = toV3ForPlanner("A", analysis, null, null, 180.0)
        assertTrue(projected.gridConfidence > .9f)
        assertEquals(downbeats.map { (it * 1_000.0).toLong() }, projected.downbeatsMs)
    }
}
