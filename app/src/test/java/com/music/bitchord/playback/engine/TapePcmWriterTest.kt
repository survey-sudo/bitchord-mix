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
        val writer = TapePcmWriter { packet, frames ->
            packet.copyInto(result, written, 0, frames * 2)
            written += frames * 2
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
        // :app:testTapePcmWriter sets this: there a missing library must fail, not skip.
        if (System.getProperty("bitchord.requireAnalysisLib") == "true") {
            assertTrue("Requires the host analysis JNI library", MelSpectrogram.available)
        } else {
            assumeTrue("Requires the host analysis JNI library", MelSpectrogram.available)
        }
        val random = Random(44100)
        // The largest packets fill a whole window.
        for ((hz, largest) in listOf(44100 to 4097, 96000 to 4097, 44100 to 200_000, 32000 to 70_000)) {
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
            val writer = TapePcmWriter { packet, n ->
                for (i in 0 until n * 2) actual[count++] = packet[i].toRawBits()
            }
            var from = 0
            while (from < frames) {
                val to = minOf(frames, from + random.nextInt(1, largest))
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
