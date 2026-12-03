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
}
