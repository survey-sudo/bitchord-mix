package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeTrackDspCraftGateTest {

    private val sampleRate = 22_050

    /** 40 s of audio with a downbeat every 2 s (20 bars): the eligible baseline. */
    private fun eligible(
        pcmSize: Int = sampleRate * 40,
        rate: Int = sampleRate,
        meter: Int = 4,
        contiguous: Boolean = true,
        downs: List<Long> = (0 until 20).map { it * 2_000L },
    ) = NativeTrackDsp.craftFramesEligible(pcmSize, rate, meter, contiguous, downs)

    @Test
    fun eligibleWholeTrack44Passes() {
        assertTrue(eligible())
    }

    @Test
    fun windowedGridSkips() {
        assertFalse(eligible(contiguous = false))
    }

    @Test
    fun nonFourFourSkips() {
        assertFalse(eligible(meter = 3))
        assertFalse(eligible(meter = 2))
        assertFalse(eligible(meter = 12))
    }

    @Test
    fun tooShortPcmOrLowRateSkips() {
        // Under the extractor's 8 s floor, under its 8 kHz floor.
        assertFalse(eligible(pcmSize = sampleRate * 8 - 1, downs = (0 until 20).map { it * 300L }))
        assertFalse(eligible(rate = 7_999))
    }

    @Test
    fun fewerThanSixteenBarsSkips() {
        assertFalse(eligible(downs = (0 until 15).map { it * 2_000L }))
        assertFalse(eligible(downs = emptyList()))
    }

    @Test
    fun barShorterThan600MsSkips() {
        // 20 downbeats 500 ms apart: median bar below the extractor's 600 ms floor.
        assertFalse(eligible(downs = (0 until 20).map { it * 500L }))
    }

    @Test
    fun trailingSliverBelowSixteenBarsSkips() {
        // 20 downbeats every 2 s, but the audio ends at 31 s: only 15 starts keep
        // 60% of their bar inside the PCM, mirroring the extractor's bar filter.
        assertFalse(eligible(pcmSize = sampleRate * 31))
    }

    @Test
    fun duplicateAndOutOfRangeDownbeatsDoNotCount() {
        // Duplicates, negatives and downs at/after the PCM end are ignored exactly as
        // the extractor ignores them; the 15 real bars still do not qualify.
        val downs = (0 until 15).flatMap { listOf(it * 2_000L, it * 2_000L) } + listOf(-2_000L, 40_000L, 99_000L)
        assertFalse(eligible(downs = downs))
        // The same noise around a qualifying grid still qualifies.
        assertTrue(eligible(downs = (0 until 20).map { it * 2_000L } + listOf(-5L, 0L, 0L, 40_000L)))
    }
}
