package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SongGridTest {
    private fun song(beats: List<Long>, bpm: Double) = TrackAnalysisV3(trackId = "a", durationMs = beats.last() + 400,
        bpm = bpm, beatsMs = beats, downbeatsMs = beats.filterIndexed { i, _ -> i % 4 == 0 }, beatsWholeTrack = true)

    @Test
    fun aMissedBeatDoesNotMoveTheBarLinesAfterIt() {
        val real = List(300) { 200L + it * 500L }
        // Counted over the beats that were found, every bar line after beat 201 is one beat late.
        val heard = song(real.filterIndexed { i, _ -> i != 201 }, 119.6)
        val fixed = SongGrid.outgoing(heard, 0).track
        assertEquals(real, fixed.beatsMs)
        assertEquals(real.filterIndexed { i, _ -> i % 4 == 0 }, fixed.downbeatsMs)
        assertEquals(120.0, fixed.bpm, .01)
    }

    @Test
    fun aSlowdownEndsTheStretchABlendMayUse() {
        val fast = List(200) { 200L + it * 444L }
        val slow = List(40) { fast.last() + 600L * (it + 1) }
        val fixed = SongGrid.outgoing(song(fast + slow, 130.0), 60_000)
        assertTrue(fixed.steadyMs.endMs in fast.last() - 500..fast.last() + 500, "${fixed.steadyMs}")
        assertEquals(60_000 / 444.0, fixed.track.bpm, .1)
    }
}
