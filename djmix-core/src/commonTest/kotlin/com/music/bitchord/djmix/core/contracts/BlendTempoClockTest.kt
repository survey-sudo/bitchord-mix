package com.music.bitchord.djmix.core.contracts

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BlendTempoClockTest {
    @Test fun bothDecksFollowOneContinuousTempoAndIncomingFinishesNative() {
        for ((a, b) in listOf(124.0 to 128.0, 120.0 to 126.0, 128.0 to 124.0, 100.0 to 88.0)) {
            val clock = BlendTempoClock(3.0, 23.0, b / a, a / b)
            assertEquals(1.0, clock.rate(DeckTarget.OUT, 0.0))
            assertEquals(1.0, clock.rate(DeckTarget.IN, 23.0))
            assertEquals(1.0, clock.rate(DeckTarget.IN, 30.0))
            assertEquals(3.0, clock.advance(DeckTarget.OUT, 3.0))
            assertEquals(0.0, clock.advance(DeckTarget.IN, 3.0))
            for (deck in DeckTarget.entries) {
                for (edge in listOf(3.0, 23.0)) {
                    assertEquals(clock.rate(deck, edge - 1e-6), clock.rate(deck, edge + 1e-6), 1e-10)
                }
                for (time in listOf(0.0, 3.0, 8.0, 13.0, 23.0, 30.0)) {
                    val rate = clock.rate(deck, time)
                    assertTrue(rate in .75..1.35)
                    if (time >= 3.0) assertEquals(time,
                        clock.mixTimeAtAdvance(deck, clock.advance(deck, time)), 1e-9)
                }
            }
            for (time in 0..30) assertEquals(a * clock.rate(DeckTarget.OUT, time.toDouble()),
                b * clock.rate(DeckTarget.IN, time.toDouble()), 1e-9)
            assertEquals(7.0, clock.advance(DeckTarget.IN, 30.0) - clock.advance(DeckTarget.IN, 23.0), 1e-9)
        }
    }

    @Test fun sourceAdvanceMatchesNumericallyIntegratedRatesWithinOneSample() {
        val clock = BlendTempoClock(2.0, 21.0, 126.0 / 120.0, 120.0 / 126.0)
        for (deck in DeckTarget.entries) {
            val start = if (deck == DeckTarget.OUT) 0.0 else clock.holdSeconds
            for (end in listOf(2.0, 5.0, 11.5, 21.0, 26.0)) {
                val steps = 20_000
                val dt = (end - start) / steps
                val integrated = (0 until steps).sumOf { clock.rate(deck, start + (it + .5) * dt) * dt }
                assertTrue(abs(integrated - clock.advance(deck, end)) < 1.0 / 48_000)
            }
        }
    }
}
