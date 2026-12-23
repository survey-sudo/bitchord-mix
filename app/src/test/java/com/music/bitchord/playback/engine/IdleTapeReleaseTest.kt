package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IdleTapeReleaseTest {
    private val steps = mutableListOf<Boolean>()
    private val gate = IdleTapeRelease(delayMs = 1_000L)
    private fun poll(paused: Boolean, now: Long, result: Long = 10L) =
        gate.poll(paused, now) { restart -> steps += restart; result }

    @Test
    fun releasesOncePerPauseOnlyAfterItLasted() {
        assertNull(poll(true, 5_000))
        assertNull(poll(true, 5_999))
        assertEquals(emptyList<Boolean>(), steps)
        assertNull(poll(true, 6_000))
        assertNull(poll(true, 6_020, result = 0))
        assertEquals(10L, poll(true, 6_040, result = -1))
        assertNull(poll(true, 60_000))
        assertEquals(listOf(true, false, false), steps)
    }

    @Test
    fun aPlayStopsThePassAndTheNextPauseBeginsANewOne() {
        poll(true, 0)
        poll(true, 1_000)
        poll(false, 1_020)
        assertNull(poll(true, 1_040))
        assertEquals(listOf(true), steps)
        poll(true, 2_040)
        assertEquals(listOf(true, true), steps)
    }

    @Test
    fun aSeekWhilePausedStartsTheWaitAgain() {
        poll(true, 0)
        assertEquals(0L, poll(true, 1_000, result = -1))
        gate.reset()
        poll(true, 1_500)
        poll(true, 2_400)
        assertEquals(listOf(true), steps)
        poll(true, 2_500)
        assertEquals(listOf(true, true), steps)
    }
}
