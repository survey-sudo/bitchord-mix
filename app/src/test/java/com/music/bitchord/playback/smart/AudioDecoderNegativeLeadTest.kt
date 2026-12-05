package com.music.bitchord.playback.smart

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * vc111 device crash: some Opus/WebM streams report a negative first PTS, so the decoded
 * region started before timeline zero. `AudioRegionRef` requires a non-negative start and
 * the renderer build threw "Region startMs must be non-negative", killing the mix on every
 * retry. The pre-roll must be dropped instead.
 */
class AudioDecoderNegativeLeadTest {
    private val rate = 48_000.0

    @Test fun preRollIsDroppedAndTheRegionAnchorsAtZero() {
        val left = FloatArray(480) { it.toFloat() }
        val right = FloatArray(480) { -it.toFloat() }
        val out = AudioDecoder.dropNegativeLead(left, right, startSec = -0.002, sampleRate = rate)!!
        assertEquals(0.0, out.third, 0.0)
        assertEquals(96, 480 - out.first.size)
        assertArrayEquals(FloatArray(384) { (it + 96).toFloat() }, out.first, 0.0f)
        assertArrayEquals(FloatArray(384) { -(it + 96).toFloat() }, out.second, 0.0f)
    }

    @Test fun aNonNegativeStartIsUntouched() {
        val left = FloatArray(10) { 1f }
        val right = FloatArray(10) { 2f }
        val out = AudioDecoder.dropNegativeLead(left, right, startSec = 0.4, sampleRate = rate)!!
        assertEquals(0.4, out.third, 0.0)
        assertArrayEquals(left, out.first, 0.0f)
        assertArrayEquals(right, out.second, 0.0f)
    }

    @Test fun anEntirelyPreRollRegionIsRefused() {
        assertNull(AudioDecoder.dropNegativeLead(FloatArray(10), FloatArray(10), startSec = -1.0, sampleRate = rate))
        assertNull(AudioDecoder.dropNegativeLead(FloatArray(10), FloatArray(10), startSec = -0.001, sampleRate = 0.0))
    }
}
