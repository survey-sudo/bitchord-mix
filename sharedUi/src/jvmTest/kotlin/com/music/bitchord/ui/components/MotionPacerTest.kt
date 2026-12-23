package com.music.bitchord.ui.components

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Loops started at any moment end up drawing on the same frames, at the old pace. */
class MotionPacerTest {
    private val ms = 1_000_000L

    /** Frame times (ns) of each loop over [seconds], each as [awaitNextMotionFrame] runs it. */
    private fun run(hz: Int, startsMs: List<Long>, shared: Boolean, seconds: Int = 4): List<List<Long>> {
        var now = 0L
        val vsync = 1_000_000_000L / hz
        val one = MotionPacer { now }
        val pacers = startsMs.map { if (shared) one else MotionPacer { now } }
        // When each loop next wakes, and whether it wakes for a vsync or from a delay.
        val wake = startsMs.map { it * ms }.toMutableList()
        val drawing = MutableList(startsMs.size) { false }
        val frames = startsMs.map { mutableListOf<Long>() }
        while (true) {
            val i = wake.indices.minBy { wake[it] }
            if (wake[i] >= seconds * 1_000_000_000L) return frames
            now = wake[i]
            if (drawing[i]) {
                frames[i] += now
                now += i * 100_000L // the loops of one frame run one after another
                pacers[i].drew()
                drawing[i] = false
                wake[i] = now + MOTION_FRAME_GAP_MS * ms
            } else {
                val left = if (frames[i].isEmpty()) 0 else pacers[i].remainingMs()
                if (left > 0) {
                    wake[i] = now + left * ms
                } else {
                    drawing[i] = true
                    wake[i] = (now / vsync + 1) * vsync
                }
            }
        }
    }

    private fun List<List<Long>>.pageFrames(fromSecond: Int) =
        flatten().filter { it >= fromSecond * 1_000_000_000L }.toSet().size

    @Test
    fun loopsOutOfStepComeToShareTheirFrames() {
        for (hz in listOf(60, 90, 120, 144)) {
            for (b in 0L..40L step 3) for (c in 0L..40L step 7) {
                val frames = run(hz, listOf(0, b, c), shared = true)
                val late = frames.map { loop -> loop.filter { it >= 1_000_000_000L } }
                assertEquals(late[0], late[1], "$hz Hz, started at $b and $c ms")
                assertEquals(late[0], late[2], "$hz Hz, started at $b and $c ms")
            }
        }
    }

    @Test
    fun aLoneLoopKeepsItsPace() {
        for (hz in listOf(60, 90, 120, 144)) {
            val alone = run(hz, listOf(0), shared = true).pageFrames(1)
            val together = run(hz, listOf(0, 11, 19), shared = true).pageFrames(1)
            val apart = run(hz, listOf(0, 11, 19), shared = false).pageFrames(1)
            assertTrue(alone in 85..108, "$hz Hz drew $alone frames in 3 s")
            assertTrue(together in alone - 2..alone + 2, "$hz Hz: $together together, $alone alone")
            assertTrue(apart > together * 3 / 2, "$hz Hz: $apart apart, $together together")
        }
    }
}
