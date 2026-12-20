package com.music.bitchord.playback.smart

import kotlin.math.abs
import kotlin.math.round
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SteadyTempoTest {
    /** Beats as the model reports them: on 20 ms frames. */
    private fun framed(bpm: Double, count: Int, from: Double = .31) = List(count) { round((from + it * 60 / bpm) * 50) / 50 }
    private fun median(beats: List<Double>) = beats.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] }
    private fun fit(beats: List<Double>) = 60 / SteadyTempo.interval(beats, median(beats))

    @Test fun frameStepsDoNotRoundTheTempo() {
        for (bpm in listOf(75.0, 104.0, 105.0, 114.0, 123.0, 124.0, 126.5, 128.0, 130.0, 174.0)) {
            val beats = framed(bpm, 300)
            assertTrue(abs(fit(beats) - bpm) < .02, "$bpm read as ${fit(beats)}")
        }
        // What the median alone makes of 130 BPM is off by about 100 ms in a 16-bar blend.
        assertTrue(abs(60 / median(framed(130.0, 300)) - 130) > .4)
    }

    @Test fun aBreakdownWithMissingOrWrongBeatsDoesNotMoveIt() {
        val random = Random(4)
        val all = framed(130.0, 500)
        val holes = all.filterIndexed { i, _ -> i !in 120..190 && random.nextInt(25) != 0 } + List(30) { 400.0 + it * .33 }
        assertTrue(abs(fit(holes.sorted()) - 130) < .03, "${fit(holes.sorted())}")
        // The beat comes back on another phase after the break.
        val shifted = all.take(200) + all.drop(260).map { it + .19 }
        assertTrue(abs(fit(shifted) - 130) < .03, "${fit(shifted)}")
    }

    @Test fun withoutASteadyRunItKeepsWhatItWasGiven() {
        assertEquals(.5, SteadyTempo.interval(listOf(0.0, .5, 1.0, 1.5), .5))
        assertEquals(.5, SteadyTempo.interval(emptyList(), .5))
        assertEquals(.5, SteadyTempo.interval(List(40) { it * .5 * (1 + (it % 2) * .4) }, .5))
        assertEquals(0.0, SteadyTempo.refine(0.0, framed(120.0, 100)))
        // A list that plainly has another tempo is not this song's tempo being refined.
        assertEquals(.5, SteadyTempo.interval(List(100) { it * .53 }, .5))
    }

    private fun jittered(bpm: Double, count: Int, random: Random) = List(count) {
        // Frame steps, a few ms of onset snapping, and now and then a beat on an off-beat hit.
        val exact = 310 + it * 60_000 / bpm
        (round(exact / 20) * 20 + random.nextInt(-8, 9) + if (random.nextInt(30) == 0) 25 else 0).toLong()
    }

    @Test fun everyBeatLandsOnThePulseAroundIt() {
        val raw = jittered(124.0, 400, Random(2))
        val steady = SteadyTempo.steady(raw, 124.0)
        fun error(beats: List<Long>) = beats.mapIndexed { i, at -> abs(at - (310 + i * 60_000 / 124.0)) }.sorted()
        assertEquals(raw.size, steady.size)
        assertTrue(error(raw)[380] > 12)
        assertTrue(error(steady)[380] < 7, "${error(steady)[380]}")
        assertTrue(error(steady)[200] < 3, "${error(steady)[200]}")
    }

    @Test fun aDrummerWhoSpeedsUpIsFollowed() {
        var at = 0.0
        val raw = List(300) { i -> at.toLong().also { at += 60_000 / (100 + i * .005) } }
        assertTrue(SteadyTempo.steady(raw, 100.7).zip(raw).all { (a, b) -> abs(a - b) <= 4 })
    }

    @Test fun aSongNeverStartsBeforeItsFirstSample() {
        val late = List(40) { if (it == 0) 0L else it * 500L - 12 }
        assertEquals(0L, SteadyTempo.steady(late, 120.0).first())
    }

    @Test fun looseBeatsAndDownbeatsAreKept() {
        val loose = listOf(0L, 400, 1300, 1500, 2600, 3000, 4100, 4300, 5600, 6000)
        assertEquals(loose, SteadyTempo.steady(loose, 120.0))
        val raw = jittered(128.0, 64, Random(3))
        val steady = SteadyTempo.steady(raw, 128.0)
        assertEquals(steady.filterIndexed { i, _ -> i % 4 == 0 },
            SteadyTempo.follow(raw.filterIndexed { i, _ -> i % 4 == 0 }, raw, steady))
        assertEquals(listOf(7L), SteadyTempo.follow(listOf(7L), raw, steady))
    }

    @Test fun anExactGridStaysExact() = assertEquals(120.0, SteadyTempo.refine(120.0, List(200) { it * .5 }), 1e-9)
}
