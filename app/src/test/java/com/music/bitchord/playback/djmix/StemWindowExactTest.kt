package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.StemKind as CoreStemKind
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.StemKind as RuntimeStemKind
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.DjLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    private fun analysis(id: String) = TrackAnalysis(trackId = id, status = TrackAnalysis.STATUS_READY,
        quality = TrackAnalysis.QUALITY_FULL, duration = 180.0, bpm = 120.0, beatInterval = 0.5,
        beatConfidence = 0.99, downbeats = (0..90).map { it * 2.0 }, contentEndTime = 179.0,
        headBeats = BeatSide((0..180).map { it * 0.5 }, (0..45).map { it * 2.0 }, 120.0, 0.99),
        tailBeats = BeatSide((180..360).map { it * 0.5 }, (45..90).map { it * 2.0 }, 120.0, 0.99))

    private fun stemPair(): PreparedPair {
        val a = analysis("a")
        val b = analysis("b")
        val input = PlanInput(PrepTrack("a", 180.0), PrepTrack("b", 180.0), a, b, null, null, null, null,
            DjLevel.CLUB, 48_000, 0.0, false, false, preferNoStemVariant = true, machineGeneration = 4)
        val selected = requireNotNull(DefaultTransitionPlanSelector().select(input))
        val rate = 48_000
        val outRegion = LoopRegion(FloatArray(30 * rate), FloatArray(30 * rate), 150.0)
        val inRegion = LoopRegion(FloatArray(30 * rate), FloatArray(30 * rate), 0.0)
        val required = setOf(
            DeckStemRequirement(DeckTarget.OUT, CoreStemKind.VOCALS),
            DeckStemRequirement(DeckTarget.IN, CoreStemKind.DRUMS),
        )
        return PreparedPair("a", "b", djLevel = DjLevel.CLUB, state = PrepState.PREPARED,
            plan = requireNotNull(selected.plan), v2Prep = selected.v2Prep,
            straightRateMode = selected.straightRateMode, outAnalysis = a, inAnalysis = b, generation = 4,
            transitionPlanV1 = requireNotNull(selected.transitionPlanV1).copy(requiredStems = required),
            frozenRecipe = selected.frozenRecipe, frozenOutAnalysisV3 = selected.plannerOutAnalysis,
            frozenInAnalysisV3 = selected.plannerInAnalysis, outRegion = outRegion, inRegion = inRegion)
    }

    @Test
    fun attachRefusalNamesDeckAndSubCheckAndAgreesWithAttach() {
        val pair = stemPair()
        fun stems(window: LoopRegion, rate: Int, kinds: Collection<RuntimeStemKind>,
            startSec: Double = window.start, keepKinds: Collection<RuntimeStemKind> = kinds): StemSet {
            val channels = keepKinds.associateWith { FloatArray(window.left.size) }
            return StemSet(rate, window.left.size, startSec, channels, channels, channels.size, 1f)
        }
        val missing = { _: String, _: LoopRegion, _: Int, _: Collection<RuntimeStemKind> -> null as StemSet? }
        assertEquals("out:lookup_null", StemWindowPlanner.attachFrozenCacheRefusal(pair, missing))
        assertNull(StemWindowPlanner.attachFrozenCache(pair, missing))

        val wrongKinds = { _: String, w: LoopRegion, r: Int, k: Collection<RuntimeStemKind> ->
            stems(w, r, k, keepKinds = k.drop(1))
        }
        assertTrue(StemWindowPlanner.attachFrozenCacheRefusal(pair, wrongKinds).orEmpty()
            .startsWith("out:kinds_missing:"))
        assertNull(StemWindowPlanner.attachFrozenCache(pair, wrongKinds))

        val misaligned = { _: String, w: LoopRegion, r: Int, k: Collection<RuntimeStemKind> ->
            stems(w, r, k, startSec = w.start + 1.0)
        }
        assertEquals("out:misaligned", StemWindowPlanner.attachFrozenCacheRefusal(pair, misaligned))
        assertNull(StemWindowPlanner.attachFrozenCache(pair, misaligned))

        val exact = { _: String, w: LoopRegion, r: Int, k: Collection<RuntimeStemKind> -> stems(w, r, k) }
        assertNull(StemWindowPlanner.attachFrozenCacheRefusal(pair, exact))
        val attached = requireNotNull(StemWindowPlanner.attachFrozenCache(pair, exact))
        assertNotNull(attached.outStems)
        assertNotNull(attached.inStems)

        assertEquals("out:no_region",
            StemWindowPlanner.attachFrozenCacheRefusal(pair.copy(outRegion = null), exact))
        assertNull(StemWindowPlanner.attachFrozenCache(pair.copy(outRegion = null), exact))
        assertEquals("no_frozen_plan",
            StemWindowPlanner.attachFrozenCacheRefusal(pair.copy(transitionPlanV1 = null), exact))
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
