package com.music.bitchord.playback.smart

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StemRuntimePlanTest {
    @Test
    fun legacyTwoThreadRequestUsesTheDeviceCeilingUpToFour() {
        assertEquals(4, OrtStemEngine.stemWorkerThreads(requested = 2, processors = 8))
        assertEquals(2, OrtStemEngine.stemWorkerThreads(requested = 2, processors = 2))
        assertEquals(3, OrtStemEngine.stemWorkerThreads(requested = 3, processors = 8))
        assertEquals(4, OrtStemEngine.stemWorkerThreads(requested = 8, processors = 8))
    }

    @Test
    fun syvenuKeepsTheReceptiveFieldAndGrowsTheDynamicChunk() {
        assertEquals(250, VocalPresence.BORDER_FRAMES)
        assertEquals(6_000, VocalPresence.CHUNK_FRAMES)
        val stride = VocalPresence.CHUNK_FRAMES - 2 * VocalPresence.BORDER_FRAMES
        assertTrue(stride > 5_000)
        assertTrue(stride.toDouble() / VocalPresence.CHUNK_FRAMES > 0.9)
    }

    @Test
    fun warmStemSessionsAreTheDefault() {
        assertEquals(false, AutomixV2Stems.releaseSessionsAfterUse)
        assertEquals(90_000L, AutomixV2Stems.sessionIdleMillis)
    }

    @Test
    fun aChunkInFlightIsTerminatedWhenAStopArrivesInsteadOfWaitingItOut() {
        val stop = AtomicBoolean(false)
        val terminations = AtomicInteger(0)
        val unblock = CountDownLatch(1)
        val running = CountDownLatch(1)
        var returned = false
        val worker = Thread {
            OrtStemEngine.preemptibleRun(
                isCancelled = { stop.get() },
                terminate = { terminations.incrementAndGet(); unblock.countDown() },
                pollMs = 5L,
            ) {
                running.countDown()
                // Stands in for a 15 s native chunk that only a terminate can end.
                unblock.await(10, TimeUnit.SECONDS)
            }
            returned = true
        }
        worker.start()
        assertTrue(running.await(2, TimeUnit.SECONDS))
        Thread.sleep(40L)
        assertEquals("no stop, no preemption", 0, terminations.get())
        val raised = System.nanoTime()
        stop.set(true)
        worker.join(2_000L)
        val latencyMs = (System.nanoTime() - raised) / 1_000_000L
        assertTrue("the chunk was ended by the stop, not by its own 10 s", returned && latencyMs < 1_000L)
        Thread.sleep(40L)
        assertEquals("one stop terminates once", 1, terminations.get())
    }

    @Test
    fun aFinishedChunkIsNeverTerminatedAfterItsOptionsAreGone() {
        val stop = AtomicBoolean(false)
        val terminations = AtomicInteger(0)
        val value = OrtStemEngine.preemptibleRun(isCancelled = { stop.get() }, terminate = { terminations.incrementAndGet() }, pollMs = 5L) { 42 }
        assertEquals(42, value)
        stop.set(true)
        Thread.sleep(60L)
        assertFalse("the run is over; terminate would touch closed RunOptions", terminations.get() > 0)
    }
}
