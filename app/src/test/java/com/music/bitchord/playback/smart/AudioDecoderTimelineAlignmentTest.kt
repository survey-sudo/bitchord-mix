package com.music.bitchord.playback.smart

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class AudioDecoderTimelineAlignmentTest {
    private fun assertMonoStereoAligned(requestedStart: Double, actualStart: Double, rate: Double): Pair<FloatArray, Double> {
        val left = FloatArray(480) { (it + 1).toFloat() }
        val right = FloatArray(480) { (it + 3).toFloat() }
        val mono = FloatArray(480) { (left[it] + right[it]) * 0.5f }
        val stereoOut = AudioDecoder.alignTimeline(listOf(left, right), requestedStart, actualStart, rate)!!
        val monoOut = AudioDecoder.alignTimeline(listOf(mono), requestedStart, actualStart, rate)!!
        assertEquals(stereoOut.second, monoOut.second, 0.0)
        val mixed = FloatArray(stereoOut.first[0].size) { (stereoOut.first[0][it] + stereoOut.first[1][it]) * 0.5f }
        assertArrayEquals(mixed, monoOut.first.single(), 0f)
        return monoOut.first.single() to monoOut.second
    }

    @Test fun initialCodecPrimingPadsMonoAndStereoToTheSameZero() {
        val (samples, start) = assertMonoStereoAligned(0.0, 0.0065, 48_000.0)
        assertEquals(0.0, start, 0.0)
        assertEquals(480 + 312, samples.size)
        assertArrayEquals(FloatArray(312), samples.copyOfRange(0, 312), 0f)
        assertEquals(2f, samples[312], 0f)
    }

    @Test fun negativePrerollTrimsMonoAndStereoIdentically() {
        val (samples, start) = assertMonoStereoAligned(0.0, -0.002, 48_000.0)
        assertEquals(0.0, start, 0.0)
        assertEquals(480 - 96, samples.size)
        assertEquals(98f, samples.first(), 0f)
    }

    @Test fun midTrackPrimingKeepsTheRequestedSourceClock() {
        val (samples, start) = assertMonoStereoAligned(1.0, 1.125, 1_000.0)
        assertEquals(1.0, start, 0.0)
        assertEquals(605, samples.size)
        assertEquals(2f, samples[125], 0f)
    }

    @Test fun genuinelyLateDecodeRetainsItsOffsetAndWholeTrackConsumersApplyIt() {
        val (samples, start) = assertMonoStereoAligned(0.0, 0.25, 1_000.0)
        assertEquals(0.25, start, 0.0)
        assertEquals(480, samples.size)
        val pcm = Pcm(samples, 1_000.0)
        val anchored = AudioDecoder.atTrackOrigin(pcm, start)!!
        assertEquals(730, anchored.samples.size)
        assertArrayEquals(FloatArray(250), anchored.samples.copyOfRange(0, 250), 0f)
        assertArrayEquals(samples, anchored.samples.copyOfRange(250, 730), 0f)
        assertSame(pcm, AudioDecoder.atTrackOrigin(pcm, 0.0))
    }

    @Test fun noRealAudioOrInvalidOriginCannotBecomeTrackTruth() {
        assertNull(AudioDecoder.alignTimeline(listOf(FloatArray(10)), 0.0, -1.0, 48_000.0))
        assertNull(AudioDecoder.atTrackOrigin(Pcm(FloatArray(10), 48_000.0), Double.NaN))
        assertNull(AudioDecoder.atTrackOrigin(Pcm(FloatArray(10), 48_000.0), Double.MAX_VALUE))
    }
}
