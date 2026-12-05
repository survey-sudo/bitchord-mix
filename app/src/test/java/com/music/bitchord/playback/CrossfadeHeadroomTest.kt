package com.music.bitchord.playback

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.sqrt

class CrossfadeHeadroomTest {

    @Test
    fun `a single audible side needs no trim`() {
        assertEquals(1f, crossfadeHeadroom(1f, 0f), 0.0001f)
        assertEquals(1f, crossfadeHeadroom(0f, 1f), 0.0001f)
        assertEquals(1f, crossfadeHeadroom(0f, 0f), 0.0001f)
    }

    @Test
    fun `two full faders normalize to unit power`() {
        val trim = crossfadeHeadroom(1f, 1f)
        assertEquals(1f / sqrt(2f), trim, 0.0001f)
        assertEquals(1f, 2f * trim * trim, 0.0001f)
    }

    @Test
    fun `the helper caps power without trimming equal-power or quieter pairs`() {
        for (incoming in 0..10) {
            for (outgoing in 0..10) {
                val gainIn = incoming / 10f
                val gainOut = outgoing / 10f
                val power = gainIn * gainIn + gainOut * gainOut
                val trim = crossfadeHeadroom(gainIn, gainOut)
                assertEquals("pair $gainIn/$gainOut", minOf(power, 1f), power * trim * trim, 0.0001f)
            }
        }
        val midpoint = sqrt(0.5f)
        assertEquals(1f, crossfadeHeadroom(midpoint, midpoint), 0.0001f)
    }
}
