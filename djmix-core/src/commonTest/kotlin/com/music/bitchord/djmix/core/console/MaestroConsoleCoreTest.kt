package com.music.bitchord.djmix.core.console

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MaestroConsoleCoreTest {
    @Test
    fun twoToneTransitionWithLocalTrimIsBitIdenticalAcrossPartitions() {
        val frames = 56_037
        val fadeStart = 1_173
        val fadeLength = 51_141
        val trimStart = 20_017
        val trimLength = 9_113
        val trimEnd = trimStart + trimLength
        val restoreLength = 4_219
        val events = listOf(
            ConsoleGainEvent(fadeStart.toLong(), ConsoleGainLane.CROSSFADE, 1f, fadeLength, ConsoleRampCurve.COSINE),
            ConsoleGainEvent(trimStart.toLong(), ConsoleGainLane.DECK_B_DB, -1.5f, trimLength),
            ConsoleGainEvent(trimEnd.toLong(), ConsoleGainLane.DECK_B_DB, 0f, restoreLength, ConsoleRampCurve.LINEAR),
        )
        val deckA = tones(frames, 440, 0.25)
        val deckB = tones(frames, 660, 0.25)
        val reference = render(deckA, deckB, frames, events)
        for (block in listOf(64, 1024)) {
            val partitioned = render(deckA, deckB, block, events)
            assertTrue(reference.indices.all { reference[it].toRawBits() == partitioned[it].toRawBits() })
        }
        assertEquals(frames * 2, reference.size)
        var previousGainDb = 0.0
        for (frame in 0 until frames) {
            val fade = (1.0 - cos(PI * fraction(frame, fadeStart, fadeLength))) * 0.5
            val risingTrim = fraction(frame, trimStart, trimLength)
            val trim = if (frame < trimEnd) -1.5 * risingTrim * risingTrim * (3.0 - 2.0 * risingTrim)
                else -1.5 * (1.0 - fraction(frame, trimEnd, restoreLength))
            val gainA = cos(fade * PI * 0.5)
            val gainB = sin(fade * PI * 0.5) * 10.0.pow(trim / 20.0)
            val gainDb = 10.0 * log10(gainA * gainA + gainB * gainB)
            if (frame > 0) assertTrue(abs(gainDb - previousGainDb) < 0.05, "gain step at frame $frame")
            previousGainDb = gainDb
            for (channel in 0..1) {
                val index = frame * 2 + channel
                val expected = gainA * deckA[index] + gainB * deckB[index]
                assertTrue(reference[index].isFinite() && abs(reference[index] - expected) < 3e-8,
                    "unexpected sample at $frame:$channel")
            }
        }
    }

    @Test
    fun correlatedFadeIsFlatAndIndependentTonesKeepPower() {
        val frames = 96_000
        val events = listOf(ConsoleGainEvent(3L, ConsoleGainLane.CROSSFADE, 1f, frames - 6))
        val deckA = tones(frames, 440, 0.25)
        val deckB = tones(frames, 660, 0.25)
        val correlated = render(deckA, deckA, 1024, events, correlation = 1f)
        assertTrue(correlated.indices.all { abs(correlated[it] - deckA[it]) < 1e-7 })
        val independent = render(deckA, deckB, 1024, events)
        for (start in 0 until frames step 2_400) {
            var energy = 0.0
            for (sample in start * 2 until (start + 2_400) * 2) {
                energy += independent[sample].toDouble() * independent[sample]
            }
            assertTrue(abs(10 * log10(energy / (2_400 * 0.25 * 0.25))) <= 0.2, "power at frame $start")
        }
    }

    @Test
    fun interruptedLinearGlideHasNoBlockOrBoundaryJump() {
        val frames = 15_000
        val level = FloatArray(frames * 2) { 0.25f }
        val events = listOf(
            ConsoleGainEvent(1_025, ConsoleGainLane.DECK_A_LINEAR, 1.5f, 8_000, ConsoleRampCurve.LINEAR),
            ConsoleGainEvent(4_097, ConsoleGainLane.DECK_A_LINEAR, 0.8f, 5_000),
            ConsoleGainEvent(7_989, ConsoleGainLane.DECK_A_DB, -0.1f, 5_000, ConsoleRampCurve.COSINE),
        )
        val output = render(level, level, 64, events)
        for (frame in 1 until frames) {
            val step = 20.0 * log10(output[frame * 2].toDouble() / output[(frame - 1) * 2])
            assertTrue(abs(step) < 0.05, "step at $frame: $step dB")
        }
        assertEquals(0.25 + (4_097 - 1_025) * 0.125 / 8_000, output[4_097 * 2].toDouble(), 2e-8)
    }

    @Test
    fun finalBusLimitsIntersamplePeakAndPreservesShortRenderDuration() {
        val frames = 4_800
        val hot = FloatArray(frames * 2) { index ->
            (0.99 * sin(PI * (index / 2 % 4) * 0.5 + PI * 0.25)).toFloat()
        }
        assertTrue(hot.all { abs(it) < MaestroConsoleCore.CEILING })
        val output = render(hot, hot, 64, emptyList())
        val steadySinePeak = sqrt(output[4_000].toDouble().pow(2) + output[4_002].toDouble().pow(2))
        assertTrue(steadySinePeak in 0.3..MaestroConsoleCore.CEILING.toDouble(), "peak: $steadySinePeak")
        val short = render(floatArrayOf(0.1f, -0.1f, Float.NaN, Float.POSITIVE_INFINITY), FloatArray(4), 1, emptyList())
        assertTrue(short.contentEquals(floatArrayOf(0.1f, -0.1f, 0f, 0f)))
    }

    @Test
    fun overloadedBusIsFiniteAndBitIdenticalAcrossPartitions() {
        val frames = 5_003
        val deckA = tones(frames, 440, 1.5).apply { this[265] = Float.NaN }
        val deckB = tones(frames, 660, 1.5).apply { this[401] = Float.NEGATIVE_INFINITY }
        val events = listOf(ConsoleGainEvent(65, ConsoleGainLane.CROSSFADE, 1f, 4_000))
        val reference = render(deckA, deckB, frames, events)
        assertTrue(reference.all { it.isFinite() && abs(it) <= 0.89125f })
        for (block in listOf(64, 1024)) {
            val partitioned = render(deckA, deckB, block, events)
            assertTrue(reference.indices.all { reference[it].toRawBits() == partitioned[it].toRawBits() })
        }
    }

    private fun render(
        deckA: FloatArray,
        deckB: FloatArray,
        blockFrames: Int,
        events: List<ConsoleGainEvent>,
        correlation: Float = 0f,
    ): FloatArray {
        val core = MaestroConsoleCore(crossfadeCorrelation = correlation)
        val automation = object : ConsoleAutomationSource {
            private var index = 0
            override fun peek(): ConsoleGainEvent? = events.getOrNull(index)
            override fun removeFirst() { index++ }
        }
        val output = FloatArray(deckA.size)
        var emitted = 0
        for (start in 0 until deckA.size / 2 step blockFrames) {
            val end = minOf(start + blockFrames, deckA.size / 2)
            emitted += core.render(deckA.copyOfRange(start * 2, end * 2), deckB.copyOfRange(start * 2, end * 2),
                end - start, output, emitted, automation)
        }
        while (emitted < deckA.size / 2) {
            val tail = FloatArray(minOf(17, deckA.size / 2 - emitted) * 2)
            val count = core.drain(tail)
            assertTrue(count > 0)
            tail.copyInto(output, emitted * 2)
            emitted += count
        }
        assertEquals(0, core.drain(output, emitted))
        assertEquals(deckA.size / 2, emitted)
        assertEquals(emitted.toLong(), core.emittedFrames)
        return output
    }

    private fun tones(frames: Int, hz: Int, amplitude: Double): FloatArray = FloatArray(frames * 2) { sample ->
        val angle = 2 * PI * hz * (sample / 2) / MaestroConsoleCore.SAMPLE_RATE
        (amplitude * if (sample % 2 == 0) sin(angle) else cos(angle)).toFloat()
    }

    private fun fraction(frame: Int, start: Int, length: Int): Double =
        ((frame - start).toDouble() / length).coerceIn(0.0, 1.0)
}
