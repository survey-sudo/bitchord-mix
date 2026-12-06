package com.music.bitchord.djmix.core.analysis

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BeatGridSnapTest {

    private val sampleRate = 44_100

    /** A decaying 50 Hz kick impulse starting exactly at [startMs]. */
    private fun kickAt(startMs: Long, seconds: Double = 0.25, amplitude: Double = 0.8): FloatArray {
        val from = (startMs * sampleRate / 1000L).toInt()
        val length = (seconds * sampleRate).toInt()
        val samples = FloatArray(from + length)
        for (i in 0 until length) {
            val decay = exp(-18.0 * (i.toDouble() / length))
            samples[from + i] = (amplitude * decay * sin(2.0 * PI * 50.0 * i / sampleRate)).toFloat()
        }
        return samples
    }

    @Test
    fun offByTwelveMsBeatSnapsWithinTwoMsOfTheKickImpulse() {
        val kickTimes = (500L until 6_000L step 500L).toList()
        var pcm = FloatArray(sampleRate * 7)
        for (t in kickTimes) {
            val kick = kickAt(t)
            for (i in kick.indices) pcm[i] += kick[i]
        }
        // The tracked grid is uniformly 12 ms late.
        val tracked = kickTimes.map { it + 12L }

        val snapped = BeatGridSnap.snapBeatsToKickOnsets(tracked, pcm, sampleRate)
        assertEquals(tracked.size, snapped.size)
        for ((index, time) in snapped.withIndex()) {
            val error = kotlin.math.abs(time - kickTimes[index])
            assertTrue(error <= BeatGridSnap.SNAP_TOLERANCE_MS, "beat $index snapped to $time (error ${error}ms)")
        }
    }

    @Test
    fun beatWithoutObservableTransientKeepsItsTimestamp() {
        // A kick whose attack falls before the track starts: the first tracked
        // beat has no observable rise and must stay exactly where it was.
        val pcm = kickAt(0L)
        val tracked = listOf(12L, 500L, 1_000L)
        val snapped = BeatGridSnap.snapBeatsToKickOnsets(tracked, pcm, sampleRate)
        assertEquals(12L, snapped.first())
    }

    @Test
    fun noTransientLeavesTheGridUntouched() {
        // A steady 30 Hz bass note: energy present, but no attack to snap to.
        val pcm = FloatArray(sampleRate * 2) { i ->
            (0.4 * sin(2.0 * PI * 30.0 * i / sampleRate)).toFloat()
        }
        val beats = (500L until 2_000L step 500L).toList()
        val snapped = BeatGridSnap.snapBeatsToKickOnsets(beats, pcm, sampleRate)
        assertEquals(beats, snapped)
    }

    @Test
    fun snapIsBoundedAndNeverJumpsABeat() {
        val pcm = FloatArray(sampleRate * 2)
        val kicks = listOf(100L, 600L, 1_100L)
        for (t in kicks) {
            val kick = kickAt(t, seconds = 0.1)
            for (i in kick.indices) pcm[i] += kick[i]
        }
        val tracked = listOf(80L, 620L, 1_120L)
        val snapped = BeatGridSnap.snapBeatsToKickOnsets(tracked, pcm, sampleRate)
        assertEquals(3, snapped.size)
        for (i in snapped.indices) {
            assertTrue(
                kotlin.math.abs(snapped[i] - tracked[i]) <= BeatGridSnap.SEARCH_WINDOW_MS,
                "beat $i moved from ${tracked[i]} to ${snapped[i]}",
            )
        }
        // Order preserved, beats distinct.
        assertEquals(snapped.sorted(), snapped)
        assertEquals(snapped.distinct().size, snapped.size)
    }

    @Test
    fun verifierPolicyGatesOnConfidenceAndTempoAmbiguity() {
        assertTrue(BeatGridSnap.shouldConsultVerifier(0.70, 124.0))
        assertTrue(BeatGridSnap.shouldConsultVerifier(0.95, 220.0))   // double-time pulse conflict
        assertTrue(BeatGridSnap.shouldConsultVerifier(0.95, 60.0))    // half-time pulse conflict
        assertTrue(!BeatGridSnap.shouldConsultVerifier(0.95, 124.0))
        assertTrue(!BeatGridSnap.shouldConsultVerifier(0.90, 128.0))
        assertTrue(BeatGridSnap.hasTempoAmbiguity(90.0, beatsPerBar = 1))
        assertTrue(!BeatGridSnap.hasTempoAmbiguity(174.0, beatsPerBar = 4))
    }

    @Test
    fun combFitSnapsToOneMillisecondAndIndexesDownbeatsOnBeats() {
        val kickTimes = (1_000L until 9_000L step 500L).toList()
        val pcm = FloatArray(sampleRate * 10)
        kickTimes.forEachIndexed { index, time ->
            val kick = kickAt(time, seconds = 0.08, amplitude = if (index % 4 == 0) 1.0 else 0.35)
            for (i in kick.indices) if (i < pcm.size) pcm[i] += kick[i]
        }
        val tracked = kickTimes.map { it + 10L }
        val fit = BeatGridSnap.snapBeatsWithCombFit(tracked, pcm, sampleRate, beatsPerBar = 4)
        assertEquals(tracked.size, fit.beatsMs.size)
        for (index in fit.beatsMs.indices) {
            val error = kotlin.math.abs(fit.beatsMs[index] - kickTimes[index])
            assertTrue(error <= BeatGridSnap.SNAP_TOLERANCE_MS, "beat $index error ${error}ms")
        }
        assertEquals(
            fit.beatsMs.filterIndexed { index, _ -> index % 4 == fit.downbeatPhase },
            fit.downbeatsMs,
        )
        assertTrue(fit.downbeatsMs.all { down -> fit.beatsMs.any { it == down } })
        assertEquals(0, fit.downbeatPhase)
    }

    @Test
    fun combFitTracksADrummerWhoBreathesTwoPercentPerBar() {
        val intervals = listOf(506L, 494L, 510L, 490L)
        val trueBeats = ArrayList<Long>()
        var cursor = 1_000L
        for (interval in intervals) {
            repeat(4) {
                trueBeats += cursor
                cursor += interval
            }
        }
        val pcm = FloatArray(sampleRate * 12)
        for (time in trueBeats) {
            val kick = kickAt(time, seconds = 0.07, amplitude = 0.9)
            for (i in kick.indices) if (i < pcm.size) pcm[i] += kick[i]
        }
        // The neural tracker follows the drummer. Refinement tightens its
        // local error; it must not replace it with an unconstrained new clock.
        val tracked = trueBeats.map { it + 10L }
        val fit = BeatGridSnap.snapBeatsWithCombFit(tracked, pcm, sampleRate, beatsPerBar = 4)
        assertEquals(4, fit.barBeatIntervalsMs.size)
        fit.barBeatIntervalsMs.forEachIndexed { bar, interval ->
            assertTrue(
                kotlin.math.abs(interval - intervals[bar]) <= 3.0,
                "bar $bar interval $interval vs ${intervals[bar]}",
            )
        }
        for (index in fit.beatsMs.indices) {
            assertTrue(kotlin.math.abs(fit.beatsMs[index] - trueBeats[index]) <= 2L)
        }
        assertEquals(
            fit.downbeatsMs,
            fit.beatsMs.filterIndexed { index, _ -> index % 4 == fit.downbeatPhase },
        )
    }

    @Test
    fun refineBeatsOnDrumsBassIgnoresATonalBedAndKeepsDownbeatIndices() {
        val kickTimes = (800L until 4_800L step 500L).toList()
        val drums = FloatArray(sampleRate * 6)
        for (time in kickTimes) {
            val kick = kickAt(time, seconds = 0.08, amplitude = 0.85)
            for (i in kick.indices) if (i < drums.size) drums[i] += kick[i]
        }
        val bass = FloatArray(drums.size) { i ->
            (0.2 * sin(2.0 * PI * 55.0 * i / sampleRate)).toFloat()
        }
        val late = kickTimes.map { (it + 12L) / 1000.0 }
        val fit = BeatGridSnap.refineBeatsOnDrumsBass(
            beatsSec = late,
            downbeatsSec = listOf(0.2, 9.0),
            drumsMono = drums,
            bassMono = bass,
            sampleRate = sampleRate,
        )
        for (index in fit.beatsMs.indices) {
            assertTrue(kotlin.math.abs(fit.beatsMs[index] - kickTimes[index]) <= 2L)
        }
        assertEquals(
            fit.downbeatsMs,
            fit.beatsMs.filterIndexed { index, _ -> index % 4 == fit.downbeatPhase },
        )
    }

    @Test
    fun kicklessBarsKeepOriginalBeatsAndNeuralDownbeatPhase() {
        val beats = (0L until 24_000L step 500L).toList()
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 2 }
        val pcm = FloatArray(sampleRate * 25)
        for (time in beats.filter { it < 8_000L || it >= 16_000L }) {
            val kick = kickAt(time, seconds = .07)
            for (i in kick.indices) if (i < pcm.size) pcm[i] += kick[i]
        }
        val fit = BeatGridSnap.snapBeatsWithCombFit(beats, pcm, sampleRate, downbeatsMs = downbeats)
        assertEquals(2, fit.downbeatPhase, "kick accents cannot overwrite the neural bar phase")
        for (index in beats.indices) {
            assertTrue(kotlin.math.abs(fit.beatsMs[index] - beats[index]) <= BeatGridSnap.SEARCH_WINDOW_MS)
            if (beats[index] in 8_500L..15_500L) assertEquals(beats[index], fit.beatsMs[index])
        }
        assertTrue(kotlin.math.abs(16_000L - fit.beatsMs[32]) <= 2L)
        assertEquals(fit.beatsMs.filterIndexed { index, _ -> index % 4 == 2 }, fit.downbeatsMs)
    }

    @Test
    fun silentStemWindowPreservesPhaseAndConvertsLocalBeatIndexToGlobal() {
        val global = (0..40).map { it * .5 }
        for (first in 1..4) {
            val window = global.drop(first).take(16).map { it - global[first] }
            val downs = global.filterIndexed { index, _ -> index % 4 == 3 }
                .filter { it in global[first]..global[first + 15] }.map { it - global[first] }
            val fit = BeatGridSnap.refineBeatsOnDrumsBass(window, downs, FloatArray(sampleRate * 8),
                FloatArray(sampleRate * 8), sampleRate)
            assertEquals(window.map { (it * 1000).toLong() }, fit.beatsMs)
            assertEquals(3, BeatGridSnap.globalDownbeatPhase(fit.downbeatPhase, first))
        }
    }
}
