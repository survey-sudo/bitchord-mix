package com.music.bitchord.playback.djmix

import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.DjLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StemWindowExactTest {

    @Test
    fun overlapWindowIsOneAndAHalfSecondsPlusGracefulReleaseOnSongAOnly() {
        val overlapStart = 100.0
        val overlapEnd = 112.0
        val plain = StemWindowPlanner.exactStemWindow(
            regionStart = 80.0,
            regionEnd = 140.0,
            overlapStart = overlapStart,
            overlapEnd = overlapEnd,
        )
        assertEquals(overlapStart - StemWindowPlanner.STEM_OVERLAP_PAD_SEC, plain.first, 1e-6)
        assertEquals(overlapEnd + StemWindowPlanner.STEM_OVERLAP_PAD_SEC, plain.second, 1e-6)
        assertTrue(plain.second - plain.first in 16.0..24.0)

        val extended = StemWindowPlanner.exactStemWindow(
            regionStart = 80.0,
            regionEnd = 140.0,
            overlapStart = overlapStart,
            overlapEnd = overlapEnd,
            extraEndSec = StemWindowPlanner.songAGracefulExtensionSec(true),
        )
        assertEquals(overlapStart - StemWindowPlanner.STEM_OVERLAP_PAD_SEC, extended.first, 1e-6)
        assertEquals(overlapEnd + StemWindowPlanner.STEM_OVERLAP_PAD_SEC + 4.0, extended.second, 1e-6)
        assertEquals(0.0, StemWindowPlanner.songAGracefulExtensionSec(false), 0.0)

        val sampleRate = 8_000
        val frames = 40 * sampleRate
        val out = LoopRegion(FloatArray(frames), FloatArray(frames), 90.0)
        val inn = LoopRegion(FloatArray(frames), FloatArray(frames), 0.0)
        val analysis = TrackAnalysis(bpm = 120.0, duration = 240.0)
        val (outBounds, inBounds) = StemWindowPlanner.computeStemOverlapWindows(
            effectivePlan = null,
            outRegion = out,
            inRegion = inn,
            outA = analysis,
            inA = analysis,
            sampleRate = sampleRate,
            straightRateMode = null,
            level = DjLevel.CLUB,
            windowStartSec = overlapStart,
            windowEndSec = overlapEnd,
            entryCueSec = 8.0,
            outExtraSec = 4.0,
        )
        assertEquals(overlapStart - StemWindowPlanner.STEM_OVERLAP_PAD_SEC, outBounds!!.first, 1e-6)
        assertEquals(overlapEnd + StemWindowPlanner.STEM_OVERLAP_PAD_SEC + 4.0, outBounds.second, 1e-6)
        assertEquals(8.0 - StemWindowPlanner.STEM_OVERLAP_PAD_SEC, inBounds!!.first, 1e-6)
        val songBEnd = 8.0 + (overlapEnd - overlapStart) + StemWindowPlanner.STEM_OVERLAP_PAD_SEC
        assertEquals(songBEnd, inBounds.second, 1e-6)
        assertTrue(inBounds.second - inBounds.first < outBounds.second - outBounds.first)
    }

    @Test
    fun stemRegionStaysInsideTheOverlapInsteadOfTheDecodedTile() {
        val sampleRate = 44_100
        val tileSec = 48.0
        val frames = (tileSec * sampleRate).toInt()
        val region = LoopRegion(FloatArray(frames), FloatArray(frames), 100.0)
        val overlap = StemWindowPlanner.stemRegionForSeparation(region, sampleRate, 120.0, 136.0)
        val overlapSec = overlap!!.left.size.toDouble() / sampleRate
        assertEquals(16.0, overlapSec, 0.05)
        assertTrue(overlap.left.size < frames / 2)

        val wholeTile = StemWindowPlanner.stemRegionForSeparation(region, sampleRate, 100.0, 148.0)
        val cap = StemWindowPlanner.STEM_WINDOW_MAX_SEC + StemWindowPlanner.GRACEFUL_RELEASE_EXTRA_SEC
        val wholeSec = wholeTile!!.left.size.toDouble() / sampleRate
        assertTrue(wholeSec <= cap + 0.1)
        assertTrue(wholeSec < 40.0)

        val collapsed = StemWindowPlanner.exactStemWindow(0.0, tileSec, 100.0, 110.0)
        assertTrue(collapsed.second - collapsed.first <= StemWindowPlanner.STEM_WINDOW_MAX_SEC + 1e-6)
        assertTrue(collapsed.second - collapsed.first < tileSec)
    }

    @Test
    fun vocalFreeIntroSkipsSongBAndDryMovesSkipSeparation() {
        val vocalOnly = StemWindowPlanner.selectiveStemSides(
            separateOut = true,
            separateIn = true,
            outVocalOnly = true,
            incomingIntroVocalFree = true,
            dryMove = false,
        )
        assertTrue(vocalOnly.first)
        assertFalse(vocalOnly.second)

        val both = StemWindowPlanner.selectiveStemSides(
            separateOut = true,
            separateIn = true,
            outVocalOnly = true,
            incomingIntroVocalFree = false,
            dryMove = false,
        )
        assertTrue(both.first)
        assertTrue(both.second)

        for (name in listOf("dry EQ", "Dry EQ blend", "Dub Echo", "Clean Handover")) {
            assertTrue(StemWindowPlanner.isDryStemMove(name))
            val skipped = StemWindowPlanner.selectiveStemSides(
                separateOut = true,
                separateIn = true,
                outVocalOnly = false,
                incomingIntroVocalFree = false,
                dryMove = true,
            )
            assertFalse(name, skipped.first)
            assertFalse(name, skipped.second)
        }
    }
}
