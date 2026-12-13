package com.music.bitchord.playback.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TapePcmWriterTest {
    @Test fun irregularStereoPacketsReachThePrebufferBeforeEndOfInput() {
        val source = FloatArray(48001 * 2) { (it % 257 - 128) / 128f }
        val result = FloatArray(source.size)
        var written = 0
        val writer = TapePcmWriter {
            it.copyInto(result, written)
            written += it.size
        }
        fun packet(from: Int, until: Int) {
            writer.append(FloatArray(until - from) { source[2 * (it + from)] },
                FloatArray(until - from) { source[2 * (it + from) + 1] }, 48000)
        }
        packet(0, 1023)
        packet(1023, 24000)
        assertEquals(24000 * 2, written)
        packet(24000, 48001)
        writer.finish()
        assertEquals(source.size, written)
        assertArrayEquals(source, result, 0f)
    }
}
