package com.music.bitchord.djmix.analysis

import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.playback.smart.NativeTrackDsp
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The separate native craft-frame FFT runs only for eligible whole-track perception
 * (contiguous grid, 4/4, long enough, enough bars). Windowed, non-4/4 and short
 * inputs return the same perception signals with no frames; the extractor then
 * either returns null or computes its identical Kotlin pass.
 */
class CraftFramesGateTest {
    private val rate = 22_050

    private fun audio(seconds: Int): FloatArray {
        val pcm = FloatArray(rate * seconds)
        for (i in pcm.indices) pcm[i] = (0.2 * sin(2 * PI * 220 * i / rate)).toFloat()
        return pcm
    }

    /** 40 s at 120 BPM: beats every 500 ms, downbeats every 2 s (16+ bars). */
    private fun grid(seconds: Int): Pair<List<Long>, List<Long>> {
        val beats = (0 until seconds * 2).map { it * 500L }
        val downs = (0 until seconds / 2).map { it * 2_000L }
        return beats to downs
    }

    @Test
    fun nativePercussiveShareMatchesSortedWindowsAcrossVectorTails() {
        val size = CraftFeatureExtractor.frameSizeForRate(rate)
        for (count in (1..17).toList() + 100) {
            // Uneven attacks plus repeated silent frames exercise ties and both padded edges.
            val pcm = FloatArray(count * size) { i ->
                val amplitude = (i / size * 7 % 11 - 2).coerceAtLeast(0)
                (amplitude * 0.08 * sin(2 * PI * 220 * i / rate)).toFloat()
            }
            val frames = assertNotNull(NativeTrackDsp.craftFrames(pcm, rate), "frames=$count")
            assertEquals(count, frames.count)
            val bands = frames.ms.size / count
            var hit = 0.0
            var all = 0.0
            for (band in 0 until bands) {
                fun energy(f: Int) = frames.ms[f.coerceIn(0, count - 1) * bands + band]
                for (f in 0 until count) {
                    val median = (f - 4..f + 4).map { energy(it) }.sorted()[4]
                    hit += maxOf(0f, energy(f) - median)
                    all += energy(f)
                }
            }
            val expected = if (all > 0.0) (hit / all).toFloat() else 0f
            assertEquals(expected, assertNotNull(frames.nativePercussiveShare), "frames=$count")
        }
    }

    @Test
    fun eligibleWholeTrackComputesFramesWindowedAndNon44Skip() {
        assertTrue(TrackFeatures.available, "Host tests must load the real native analyzer")
        val pcm = audio(40)
        val (beats, downs) = grid(40)

        val eligible = assertNotNull(NativeTrackDsp.perception(pcm, rate, beats, downs, 4, true))
        val frames = assertNotNull(eligible.craftFrames, "eligible whole-track 4/4 perception must compute frames")
        assertTrue(frames.matches(pcm.size, rate), "frames must shape-match the PCM they were computed from")

        val windowed = assertNotNull(NativeTrackDsp.perception(pcm, rate, beats, downs, 4, false))
        assertNull(windowed.craftFrames, "windowed (non-contiguous) perception must skip the frame FFT")
        assertEquals(eligible.beatsMs.size, windowed.beatsMs.size)

        val non44 = assertNotNull(NativeTrackDsp.perception(pcm, rate, beats, downs, 3, true))
        assertNull(non44.craftFrames, "non-4/4 perception must skip the frame FFT")
    }

    @Test
    fun tooShortPerceptionSkipsFrames() {
        assertTrue(TrackFeatures.available, "Host tests must load the real native analyzer")
        val pcm = audio(4)
        val (beats, downs) = grid(4)
        val short = assertNotNull(NativeTrackDsp.perception(pcm, rate, beats, downs, 4, true))
        assertNull(short.craftFrames, "under-8s perception must skip the frame FFT")
    }
}
