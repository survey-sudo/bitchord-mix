package com.music.bitchord.playback.djmix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The decode marker the stem scheduler yields to must be nested, exception-safe and never leak. */
class PrepPriorityTest {

    @Test
    fun decodeIsPendingExactlyWhileADecodeRuns() {
        val before = PrepPriority.decodes.get()
        val result = PrepPriority.decoding {
            assertTrue("a running pair decode is visible to stem scheduling", PrepPriority.decodePending)
            assertEquals(before + 1, PrepPriority.decodes.get())
            "region"
        }
        assertEquals("region", result)
        assertEquals(before, PrepPriority.decodes.get())
    }

    @Test
    fun nestedAndFailingDecodesAlwaysRelease() {
        val before = PrepPriority.decodes.get()
        runCatching {
            PrepPriority.decoding {
                PrepPriority.decoding { assertEquals(before + 2, PrepPriority.decodes.get()) }
                error("decode failed")
            }
        }
        assertEquals("a failed decode must not leave stems waiting forever", before, PrepPriority.decodes.get())
    }

    @Test
    fun aQuickDecodeDoesNotStallStemsButALingeringOneDoes() {
        PrepPriority.decoding {
            assertFalse("a decode that just started is not stalled", PrepPriority.decodeStalled(60_000L))
            Thread.sleep(40L)
            assertTrue("a decode in flight past the grace yields the stem window", PrepPriority.decodeStalled(10L))
        }
    }

    @Test
    fun aFloorReservationHoldsFromAdmissionUntilReleasedAndNeverOutlivesItsCeiling() {
        val owner = Any()
        PrepPriority.reserveFloor(owner, 7L)
        try {
            assertTrue(PrepPriority.floorReservedBy(owner))
            assertTrue("a pair whose floor is not PREPARED holds stems off", PrepPriority.floorPending())
            Thread.sleep(30L)
            assertFalse("a reservation past its ceiling is stale and stops holding stems", PrepPriority.floorPending(maxHoldMs = 10L))
            PrepPriority.releaseFloor(owner)
            assertFalse(PrepPriority.floorReservedBy(owner))
        } finally {
            PrepPriority.releaseFloor(owner)
        }
    }

    @Test
    fun reservingTheSameGenerationAgainDoesNotExtendTheHoldButANewGenerationStartsOne() {
        val owner = Any()
        try {
            PrepPriority.reserveFloor(owner, 1L)
            Thread.sleep(30L)
            PrepPriority.reserveFloor(owner, 1L)
            assertFalse("a repeat must not keep a stuck preparation alive", PrepPriority.floorPending(maxHoldMs = 10L))
            PrepPriority.reserveFloor(owner, 2L)
            assertTrue("the next generation reserves its own floor", PrepPriority.floorPending(maxHoldMs = 10L))
        } finally {
            PrepPriority.releaseFloor(owner)
        }
    }
}
