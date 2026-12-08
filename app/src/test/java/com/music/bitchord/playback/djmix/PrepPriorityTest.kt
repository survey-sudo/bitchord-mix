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
}
