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
    fun syvenuKeepsTheReceptiveFieldWithABatch8aBoundedChunk() {
        // Border is the measured receptive-field radius and must not be tightened:
        // every kept frame keeps its full 250-frame context at any chunk size.
        assertEquals(250, VocalPresence.BORDER_FRAMES)
        // Batch 8A: one forward's native activation workspace scales with the chunk,
        // so the dynamic chunk is bounded at 1500 frames (30 s, as BeatTracker),
        // not the former 6000-frame (120 s) pass that peaked ~48 MiB solo on M6 Pro.
        assertEquals(1_500, VocalPresence.CHUNK_FRAMES)
        assertEquals(BeatTracker.CHUNK_FRAMES, VocalPresence.CHUNK_FRAMES)
        val stride = VocalPresence.CHUNK_FRAMES - 2 * VocalPresence.BORDER_FRAMES
        assertEquals(1_000, stride)
        assertTrue(stride > 0, "chunk must advance past its two borders")
        // Bounded native input tensor: 1500 frames x 128 mels x float32.
        val inputBytes = VocalPresence.CHUNK_FRAMES * 128 * 4
        assertTrue(inputBytes <= 1_048_576, "one syvenu input tensor stays <= 1 MiB, was $inputBytes")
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
        assertEquals(0, terminations.get(), "no stop, no preemption")
        val raised = System.nanoTime()
        stop.set(true)
        worker.join(2_000L)
        val latencyMs = (System.nanoTime() - raised) / 1_000_000L
        assertTrue(returned && latencyMs < 1_000L, "the chunk was ended by the stop, not by its own 10 s")
        Thread.sleep(40L)
        assertEquals(1, terminations.get(), "one stop terminates once")
    }

    @Test
    fun aFinishedChunkIsNeverTerminatedAfterItsOptionsAreGone() {
        val stop = AtomicBoolean(false)
        val terminations = AtomicInteger(0)
        val value = OrtStemEngine.preemptibleRun(isCancelled = { stop.get() }, terminate = { terminations.incrementAndGet() }, pollMs = 5L) { 42 }
        assertEquals(42, value)
        stop.set(true)
        Thread.sleep(60L)
        assertFalse(terminations.get() > 0, "the run is over; terminate would touch closed RunOptions")
    }
}
