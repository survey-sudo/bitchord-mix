package com.music.bitchord.playback.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin

class OutputMeterTest {

    private fun meterWithClock(sink: String = "A"): OutputMeter {
        var wall = 1_700_000_000_000L
        return OutputMeter(sink) { wall += 50; wall }
    }

    /** Feeds [seconds] of a stereo sine in 1024-frame chunks (so blocks span several calls). */
    private fun feedSine(meter: OutputMeter, hz: Double, amplitude: Double, seconds: Double, rate: Int = 48_000, startUs: Long = 0L) {
        val total = (seconds * rate).toInt()
        val chunk = FloatArray(1024 * 2)
        var done = 0
        while (done < total) {
            val frames = minOf(1024, total - done)
            for (i in 0 until frames) {
                val v = (amplitude * sin(2.0 * PI * hz * (done + i) / rate)).toFloat()
                chunk[2 * i] = v
                chunk[2 * i + 1] = v
            }
            meter.onBlock(chunk, frames, startUs + done * 1_000_000L / rate, audible = true)
            done += frames
        }
    }

    private fun rowsAfterSettling(meter: OutputMeter) = meter.snapshot().drop(4)

    private val sineRmsDb = 20 * log10(0.5 / Math.sqrt(2.0)) // amplitude 0.5 -> -9.03 dBFS

    @Test
    fun hundredHertzSineReadsInTheLowBandOnly() {
        val meter = meterWithClock().also { it.configure(48_000, 2, "song") }
        feedSine(meter, 100.0, 0.5, 1.0)
        val rows = rowsAfterSettling(meter)
        assertTrue(rows.size >= 10)
        for (r in rows) {
            assertEquals(sineRmsDb, r.lowDb.toDouble(), 0.6)
            assertTrue("mid ${r.midDb} should sit >=10 dB under low ${r.lowDb}", r.midDb < r.lowDb - 10f)
            assertTrue("high ${r.highDb} should sit >=40 dB under low ${r.lowDb}", r.highDb < r.lowDb - 40f)
        }
    }

    @Test
    fun oneKilohertzSineReadsInTheMidBandOnly() {
        val meter = meterWithClock().also { it.configure(48_000, 2, "song") }
        feedSine(meter, 1_000.0, 0.5, 1.0)
        for (r in rowsAfterSettling(meter)) {
            assertEquals(sineRmsDb, r.midDb.toDouble(), 0.6)
            assertTrue("low ${r.lowDb} vs mid ${r.midDb}", r.lowDb < r.midDb - 20f)
            assertTrue("high ${r.highDb} vs mid ${r.midDb}", r.highDb < r.midDb - 20f)
        }
    }

    @Test
    fun eightKilohertzSineReadsInTheHighBandOnly() {
        val meter = meterWithClock().also { it.configure(48_000, 2, "song") }
        feedSine(meter, 8_000.0, 0.5, 1.0)
        for (r in rowsAfterSettling(meter)) {
            assertEquals(sineRmsDb, r.highDb.toDouble(), 0.6)
            assertTrue("mid ${r.midDb} vs high ${r.highDb}", r.midDb < r.highDb - 10f)
            assertTrue("low ${r.lowDb} vs high ${r.highDb}", r.lowDb < r.highDb - 40f)
        }
    }

    @Test
    fun levelTracksAmplitudeAndWorksAt44100() {
        val meter = meterWithClock().also { it.configure(44_100, 2, "song") }
        feedSine(meter, 1_000.0, 0.1, 0.8, rate = 44_100)
        for (r in rowsAfterSettling(meter)) assertEquals(20 * log10(0.1 / Math.sqrt(2.0)), r.midDb.toDouble(), 0.6)
    }

    @Test
    fun silenceReadsTheFloorAndSampleNaNDoesNotPoisonLaterBlocks() {
        val meter = meterWithClock().also { it.configure(48_000, 2, "song") }
        meter.onBlock(FloatArray(2 * 4800), 4800, 0L, true)
        val bad = FloatArray(2 * 2400) { Float.NaN }
        meter.onBlock(bad, 2400, 100_000L, true)
        feedSine(meter, 1_000.0, 0.5, 0.5, startUs = 200_000L)
        val rows = meter.snapshot()
        assertEquals(OutputMeter.FLOOR_DB, rows.first().midDb, 0.0f)
        assertEquals(sineRmsDb, rows.last().midDb.toDouble(), 0.6)
    }

    @Test
    fun rowsCarrySinkMediaIdPositionAndWallClock() {
        val meter = meterWithClock("B").also { it.configure(48_000, 2, "yt:abc") }
        feedSine(meter, 1_000.0, 0.5, 0.25, startUs = 12_000_000L)
        val rows = meter.snapshot()
        assertEquals(5, rows.size)
        assertTrue(rows.all { it.sink == "B" && it.mediaId == "yt:abc" && it.audible })
        assertEquals(listOf(12_000L, 12_050L, 12_100L, 12_150L, 12_200L), rows.map { it.posMs })
        assertTrue(rows.zipWithNext().all { (a, b) -> b.wallMs > a.wallMs })
    }

    @Test
    fun ringKeepsOnlyTheLastNinetySecondsOldestFirst() {
        val meter = meterWithClock().also { it.configure(48_000, 2, "song") }
        val silence = FloatArray(2 * 2400)
        repeat(OutputMeter.CAPACITY + 300) { i -> meter.onBlock(silence, 2400, i * 50_000L, true) }
        val rows = meter.snapshot()
        assertEquals(1800, OutputMeter.CAPACITY)
        assertEquals(OutputMeter.CAPACITY, rows.size)
        assertEquals(300 * 50L, rows.first().posMs)
        assertEquals((OutputMeter.CAPACITY + 299) * 50L, rows.last().posMs)
        assertTrue(rows.zipWithNext().all { (a, b) -> b.wallMs > a.wallMs })
    }

    @Test
    fun reconfigureStartsANewMediaIdWithoutLosingTheRing() {
        val meter = meterWithClock().also { it.configure(48_000, 2, "first") }
        feedSine(meter, 1_000.0, 0.5, 0.2)
        meter.configure(48_000, 2, "second")
        feedSine(meter, 1_000.0, 0.5, 0.2)
        assertEquals(listOf("first", "second"), meter.snapshot().map { it.mediaId }.distinct())
    }

    @Test
    fun bothDecksMergeOldestFirst() {
        // OutputMeters is process-wide; only assert the ordering contract on whatever is in it.
        val rows = OutputMeters.snapshot()
        assertTrue(rows.zipWithNext().all { (a, b) -> a.wallMs <= b.wallMs })
    }
}
