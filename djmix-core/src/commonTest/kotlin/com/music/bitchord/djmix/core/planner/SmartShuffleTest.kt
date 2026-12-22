package com.music.bitchord.djmix.core.planner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmartShuffleTest {

    private fun track(
        id: String,
        bpm: Double = 120.0,
        key: String? = "8A",
        artist: String = "artist-$id",
        openingLufs: Double = 0.0,
        closingLufs: Double = 0.0,
        openingVocal: Double = 0.0,
        closingVocal: Double = 0.0,
    ) = SmartShuffleTrack(
        id = id,
        artist = artist,
        bpm = bpm,
        gridConfidence = 0.9f,
        camelot = CamelotKey.parse(key),
        openingLufs = openingLufs,
        closingLufs = closingLufs,
        openingVocal = openingVocal,
        closingVocal = closingVocal,
    )

    @Test
    fun orderIsPermutationKeepingAnchorOutsideThePoolAndIsDeterministic() {
        val anchor = track("anchor", bpm = 124.0, key = "8A")
        val pool = listOf(
            track("a", bpm = 100.0, key = "3B"),
            track("b", bpm = 124.0, key = "8A"),
            track("c", bpm = 93.0, key = "11A"),
            track("d", bpm = 128.0, key = "9A"),
            track("e", bpm = 175.0, key = "8B"),
        )

        val first = SmartShuffle.order(anchor, pool)
        val second = SmartShuffle.order(anchor, pool)

        assertEquals(pool.map { it.id }.toSet(), first.map { it.id }.toSet())
        assertEquals(first.map { it.id }, second.map { it.id })
        assertTrue(first.none { it.id == anchor.id })
    }

    @Test
    fun unanalysedSlotsKeepTheirExactSlotsAndShortPoolsDoNothing() {
        val anchor = track("anchor", bpm = 124.0, key = "8A")
        val slots = listOf(
            track("a", bpm = 100.0, key = "3B"),
            null,
            track("b", bpm = 124.0, key = "8A"),
            null,
            track("c", bpm = 93.0, key = "11A"),
            track("d", bpm = 128.0, key = "9A"),
        )

        val ordered = SmartShuffle.orderSlots(anchor, slots)

        assertNull(ordered[1])
        assertNull(ordered[3])
        assertEquals(slots.filterNotNull().map { it.id }.toSet(), ordered.filterNotNull().map { it.id }.toSet())

        val tooSmall = listOf(track("x"), null, track("y"), null)
        assertEquals(tooSmall, SmartShuffle.orderSlots(anchor, tooSmall))
    }

    @Test
    fun picksTheBetterNeighbourAheadOfAClashingOne() {
        val anchor = track("anchor", bpm = 120.0, key = "8A", closingLufs = 0.0)
        val good = track("good", bpm = 120.0, key = "8A", openingLufs = 0.0)
        val bad1 = track("bad1", bpm = 100.0, key = "3B", artist = "anchor", openingLufs = -10.0)
        val bad2 = track("bad2", bpm = 100.0, key = "4B", openingLufs = -10.0)
        val bad3 = track("bad3", bpm = 150.0, key = "10B", openingLufs = -8.0)

        val ordered = SmartShuffle.order(anchor, listOf(bad1, bad2, bad3, good))

        assertEquals("good", ordered.first().id)
    }

    @Test
    fun twoHopObjectiveRejectsAnImmediatelyCheapDeadEnd() {
        val anchor = track("anchor", bpm = 100.0, key = "8A", artist = "anchor")
        val trap = track("trap", bpm = 102.0, key = "8A", artist = "anchor")
        val bridge = track("bridge", bpm = 108.0, key = "8A")
        val follower = track("follower", bpm = 108.0, key = "8A")

        assertTrue(SmartShuffle.cost(anchor, trap) < SmartShuffle.cost(anchor, bridge))
        assertTrue(SmartShuffle.twoHopCost(anchor, bridge, follower) < SmartShuffle.twoHopCost(anchor, trap, follower))
        assertEquals("bridge", SmartShuffle.order(anchor, listOf(trap, bridge, follower)).first().id)
    }

    @Test
    fun keepsTheOriginalOrderWhenTheShuffleOrderIsAlreadyBest() {
        val anchor = track("anchor", bpm = 120.0, key = "8A", closingLufs = 0.0)
        val pool = listOf(
            track("a", bpm = 120.0, key = "8A", openingLufs = 0.0, closingLufs = 0.0),
            track("b", bpm = 120.0, key = "8A", openingLufs = 0.0, closingLufs = 0.0),
            track("c", bpm = 120.0, key = "8A", openingLufs = 0.0, closingLufs = 0.0),
        )

        val ordered = SmartShuffle.order(anchor, pool)

        assertEquals(listOf("a", "b", "c"), ordered.map { it.id })
        assertNotNull(ordered.firstOrNull())
    }
}
