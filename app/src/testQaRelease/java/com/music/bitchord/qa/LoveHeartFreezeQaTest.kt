package com.music.bitchord.qa

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** [LoveHeartFreezeQa] holds the first frozen beat; restore is the identity again.
 *  Pure logic (the provider carries no Android types), so this runs as a host
 *  unit test via :app:testQaReleaseUnitTest. */
class LoveHeartFreezeQaTest {

    @After fun reset() = LoveHeartFreezeQa.restore()

    @Test fun unfrozenBeatPassesThrough() {
        assertEquals(1.07f, LoveHeartFreezeQa.beat(1.07f), 0f)
        assertEquals(1.0f, LoveHeartFreezeQa.beat(1.0f), 0f)
        assertFalse(LoveHeartFreezeQa.isRequested())
        assertNull(LoveHeartFreezeQa.capturedBeat())
    }

    @Test fun freezeCapturesFirstBeatAndHoldsIt() {
        LoveHeartFreezeQa.freeze()
        assertTrue(LoveHeartFreezeQa.isRequested())
        assertEquals(1.049f, LoveHeartFreezeQa.beat(1.049f), 0f)
        assertEquals(1.049f, LoveHeartFreezeQa.beat(1.07f), 0f)
        assertEquals(1.049f, LoveHeartFreezeQa.beat(1.0f), 0f)
        assertEquals(1.049f, LoveHeartFreezeQa.capturedBeat()!!.toFloat(), 0f)
    }

    @Test fun refreezeWhileFrozenKeepsCapture() {
        LoveHeartFreezeQa.freeze()
        LoveHeartFreezeQa.beat(1.07f)
        LoveHeartFreezeQa.freeze()
        assertEquals(1.07f, LoveHeartFreezeQa.beat(1.0f), 0f)
    }

    @Test fun restoreReleasesAndRefreezeCapturesAnew() {
        LoveHeartFreezeQa.freeze()
        LoveHeartFreezeQa.beat(1.07f)
        LoveHeartFreezeQa.restore()
        assertFalse(LoveHeartFreezeQa.isRequested())
        assertEquals(1.0f, LoveHeartFreezeQa.beat(1.0f), 0f)
        assertNull(LoveHeartFreezeQa.capturedBeat())
        LoveHeartFreezeQa.freeze()
        assertEquals(1.0f, LoveHeartFreezeQa.beat(1.0f), 0f)
        assertEquals(1.0f, LoveHeartFreezeQa.beat(1.07f), 0f)
    }

    @Test fun concurrentBeatFreezeRestoreNeverLeavesStaleCapture() {
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        repeat(4) { t ->
            pool.execute {
                start.await()
                try {
                    repeat(2_000) { i ->
                        when ((i + t) % 3) {
                            0 -> LoveHeartFreezeQa.freeze()
                            1 -> LoveHeartFreezeQa.beat(1.0f + (i % 7) * 0.01f)
                            else -> LoveHeartFreezeQa.restore()
                        }
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        thread(start = true) { start.countDown() }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        pool.shutdown()
        // After a final restore the state must be exactly the identity state:
        // a capture surviving restore (the old volatile race) fails here.
        LoveHeartFreezeQa.restore()
        assertFalse(LoveHeartFreezeQa.isRequested())
        assertNull(LoveHeartFreezeQa.capturedBeat())
        assertEquals(1.05f, LoveHeartFreezeQa.beat(1.05f), 0f)
        assertNull(LoveHeartFreezeQa.capturedBeat())
    }
}
