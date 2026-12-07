package com.music.bitchord.playback.djmix

import com.music.bitchord.playback.smart.SongMaps
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.TrackAnalysis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoMixEnergyEvidenceTest {
    @Test fun syntheticSongMapDoesNotBecomeMeasuredEnergyBassOrLoudness() {
        val analysis = TrackAnalysis(trackId = "A", duration = 180.0, bpm = 120.0)
        val evidence = autoEnergyEvidence(analysis, SongMaps.fromAnalysis("A", analysis), 60.0, null)
        assertNull(evidence.localEnergy)
        assertNull(evidence.wholeTrackEnergy)
        assertNull(evidence.loudnessLufs)
        assertNull(evidence.bass)
        assertNull(evidence.percussion)
        assertNull(evidence.structureConfidence)
        assertNull(evidence.genre)
    }

    @Test fun localLoudnessFollowsCueRatherThanLoudestSectionOrWholeTrack() {
        val analysis = TrackAnalysis(duration = 100.0,
            energyCurve = List(100) { EnergySample(it.toDouble(), 0.8) },
            shortTermLufsCurve = List(100) { if (it < 30) -26f else -8f }, loudSectionP90Lufs = -7f)
        val quiet = autoEnergyEvidence(analysis, null, 5.0, "Rock")
        val loud = autoEnergyEvidence(analysis, null, 60.0, "Rock")
        assertEquals(-26.0, requireNotNull(quiet.loudnessLufs), 0.001)
        assertEquals(-8.0, requireNotNull(loud.loudnessLufs), 0.001)
        assertTrue(requireNotNull(quiet.localEnergy) < requireNotNull(loud.localEnergy))
        assertEquals(quiet.wholeTrackEnergy, loud.wholeTrackEnergy)
        assertEquals("Rock", quiet.genre)
    }

    @Test fun perBeatSubBassUsesRealBeatTimesAroundTheCue() {
        val analysis = TrackAnalysis(wholeTrackBeats = List(10) { it * 10.0 },
            perBeatSubBassRmsDb = List(10) { if (it < 3) -45f else -15f })
        val low = autoEnergyEvidence(analysis, null, 10.0, null)
        val high = autoEnergyEvidence(analysis, null, 60.0, null)
        assertTrue(requireNotNull(low.bass) < requireNotNull(high.bass))
        assertNull(autoEnergyEvidence(analysis.copy(wholeTrackBeats = emptyList()), null, 60.0, null).bass)
    }
}
