package com.music.bitchord.qa

import com.music.bitchord.data.model.TopPickMood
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

/** [LoveCardQa] forces LOVE until restored; restore is the identity again.
 *  Pure in-memory state (one snapshot value, no Android types, no disk), so
 *  this runs as a host unit test via :app:testQaReleaseUnitTest. */
class LoveCardQaTest {

    @After fun reset() = LoveCardQa.restore()

    @Test fun unrestoredByDefault() {
        assertNull(LoveCardQa.forcedMood())
        assertFalse(LoveCardQa.isForced())
    }

    @Test fun forceLoveForcesLove() {
        LoveCardQa.forceLove()
        assertEquals(TopPickMood.LOVE, LoveCardQa.forcedMood())
        assertTrue(LoveCardQa.isForced())
    }

    @Test fun forceIsIdempotentAndRestoreReleases() {
        LoveCardQa.forceLove()
        LoveCardQa.forceLove()
        assertEquals(TopPickMood.LOVE, LoveCardQa.forcedMood())
        LoveCardQa.restore()
        assertNull(LoveCardQa.forcedMood())
        assertFalse(LoveCardQa.isForced())
        LoveCardQa.forceLove()
        assertEquals(TopPickMood.LOVE, LoveCardQa.forcedMood())
    }

    @Test fun concurrentForceRestoreReadsNeverLeaveStaleForcedMood() {
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        repeat(4) { t ->
            pool.execute {
                start.await()
                try {
                    repeat(2_000) { i ->
                        when ((i + t) % 3) {
                            0 -> LoveCardQa.forceLove()
                            1 -> LoveCardQa.forcedMood()
                            else -> LoveCardQa.restore()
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
        // a forced mood surviving restore fails here.
        LoveCardQa.restore()
        assertNull(LoveCardQa.forcedMood())
        assertFalse(LoveCardQa.isForced())
    }
}
