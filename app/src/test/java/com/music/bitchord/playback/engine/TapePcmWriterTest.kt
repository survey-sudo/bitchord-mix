package com.music.bitchord.playback.engine

import com.music.bitchord.playback.smart.MelSpectrogram
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

    // Arena: put :djmix-analysis:buildHostAnalysis output on LD_LIBRARY_PATH.
    // Use the production sinc kernel, not a test interpolation or a 48 kHz bypass.
    @Test fun earlyStereoWindowsAreBitExactAcrossPhaseAndPacketBoundaries() {
        assumeTrue("Requires the host analysis JNI library", MelSpectrogram.available)
        val random = Random(44100)
        for (hz in listOf(44100, 96000)) {
            val frames = 5 * hz + 113
            val left = FloatArray(frames) { random.nextFloat() - 0.5f }
            val right = FloatArray(frames) { random.nextFloat() - 0.5f }
            val l = checkNotNull(MelSpectrogram.resample(left, hz.toDouble(), 48000.0))
            val r = checkNotNull(MelSpectrogram.resample(right, hz.toDouble(), 48000.0))
            val expected = IntArray(l.size * 2) { i ->
                (if (i % 2 == 0) l[i / 2] else r[i / 2]).toRawBits()
            }
            val actual = IntArray(expected.size)
            var count = 0
            val writer = TapePcmWriter { packet ->
                for (sample in packet) actual[count++] = sample.toRawBits()
            }
            var from = 0
            while (from < frames) {
                val to = minOf(frames, from + random.nextInt(1, 4097))
                writer.append(left.copyOfRange(from, to), right.copyOfRange(from, to), hz)
                from = to
                if (from >= hz) assertTrue("No early prefix at $hz Hz", count >= 48000)
            }
            writer.finish()
            assertEquals(expected.size, count)
            assertArrayEquals("Raw stereo bits at $hz Hz", expected, actual)
        }
    }
}
