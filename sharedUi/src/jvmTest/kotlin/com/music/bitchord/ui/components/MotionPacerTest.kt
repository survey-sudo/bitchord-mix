package com.music.bitchord.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.MonotonicFrameClock
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Loops started at any moment end up drawing on the same frames, at the old pace. */
class MotionPacerTest {
    private val ms = 1_000_000L
    private val rates = listOf(60, 90, 120, 144)

    /**
     * Frame times (ns) of each loop over four seconds, waiting between frames
     * as [awaitNextMotionFrame] does. Timers fire up to [lateMs] late, and each
     * frame keeps the thread for about [busyMs].
     */
    private fun run(
        hz: Int,
        startsMs: List<Long>,
        shared: Boolean = true,
        lateMs: Double = 0.0,
        busyMs: Double = 0.0,
        seed: Int = 0,
    ): List<List<Long>> {
        val random = Random(seed)
        var now = 0L
        var threadFree = 0L
        val vsync = 1_000_000_000L / hz
        val one = MotionPacer { now }
        val pacers = startsMs.map { if (shared) one else MotionPacer { now } }
        val wake = startsMs.map { it * ms }.toMutableList()
        val drawing = MutableList(startsMs.size) { false }
        val frames = startsMs.map { mutableListOf<Long>() }
        while (true) {
            val i = wake.indices.minBy { wake[it] }
            if (wake[i] >= 4_000_000_000L) return frames
            now = wake[i]
            if (drawing[i]) {
                frames[i] += now
                threadFree = maxOf(threadFree, now + (busyMs * (0.6 + 0.8 * random.nextDouble()) * ms).toLong())
                now += (i + 1) * 100_000L // the loops of one frame run one after another
                drawing[i] = false
                wake[i] = now + pacers[i].gapMs() * ms + (random.nextDouble() * lateMs * ms).toLong()
            } else if (now < threadFree) {
                wake[i] = threadFree
            } else {
                drawing[i] = true
                wake[i] = (now / vsync + 1) * vsync
            }
        }
    }

    private fun List<Long>.settled() = filter { it >= 1_000_000_000L }
    private fun List<List<Long>>.pageFrames() = flatten().settled().toSet().size
    private fun List<List<Long>>.longestGapMs() = maxOf { loop -> loop.zipWithNext { a, b -> b - a }.max() } / 1e6

    @Test
    fun loopsOutOfStepComeToShareTheirFrames() {
        for (hz in rates) for (b in 0L..40L step 3) for (c in 0L..40L step 7) {
            val late = run(hz, listOf(0, b, c)).map { it.settled() }
            assertEquals(late[0], late[1], "$hz Hz, started at $b and $c ms")
            assertEquals(late[0], late[2], "$hz Hz, started at $b and $c ms")
        }
    }

    @Test
    fun togetherTheyDrawNoMoreThanOneAlone() {
        for (hz in rates) {
            val alone = run(hz, listOf(0)).pageFrames()
            val together = run(hz, listOf(0, 11, 19)).pageFrames()
            val apart = run(hz, listOf(0, 11, 19), shared = false).pageFrames()
            assertTrue(alone in 85..109, "$hz Hz drew $alone frames in 3 s")
            assertTrue(together in alone - 2..alone + 2, "$hz Hz: $together together, $alone alone")
            assertTrue(apart > together * 3 / 2, "$hz Hz: $apart apart, $together together")
        }
    }

    /** Waiting out whoever drew last could hold one card for a third of a second here. */
    @Test
    fun lateTimersNeverHoldALoopBack() {
        for (hz in rates) for (loops in 1..4) for (seed in 0..20) {
            val frames = run(hz, List(loops) { it * 9L }, lateMs = 4.0, busyMs = 6.0, seed = seed)
            assertTrue(frames.longestGapMs() < 50.0, "$hz Hz, $loops loops, seed $seed: ${frames.longestGapMs()} ms")
        }
    }

    /** The sign-in card's drift and colour fades ran on every vsync, and kept all of Home redrawing with them. */
    @Test
    fun animationsOnMotionFramesDrawTogetherAndStillFinish() = runBlocking {
        val start = System.nanoTime()
        val vsync = 1_000_000_000L / 120
        val drawn = mutableSetOf<Long>()
        val display = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                val frame = (System.nanoTime() - start) / vsync + 1
                delay((start + frame * vsync - System.nanoTime()) / ms + 1)
                drawn += frame
                return onFrame(start + frame * vsync)
            }
        }
        val clock = MotionFrameClock(display, MotionPacer(System::nanoTime))
        val values = List(6) { Animatable(0f) }
        withContext(clock) {
            values.forEachIndexed { i, value ->
                launch {
                    delay(i * 7L)
                    value.animateTo(1f, tween(900, easing = LinearEasing))
                }
            }
        }
        assertTrue(values.all { it.value == 1f })
        // 120 frames in this time at the display's rate, about 30 at the shared one.
        assertTrue(drawn.size in 5..50, "${drawn.size} frames")
    }
}
