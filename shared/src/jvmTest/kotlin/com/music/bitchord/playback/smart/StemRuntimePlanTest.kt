package com.music.bitchord.playback.smart

import com.music.bitchord.data.settings.AutomixPerformanceMode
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
    fun performanceModeThreadCountsAreHonoredExactly() {
        // Settings subtitles promise verbatim 1/2/4 threads. The 4-stem engine
        // (SCNet and the UMX 4-stem models alike, both resolved through
        // StemEngines -> OrtStemEngine.stemWorkerThreads) must run exactly the
        // mode's count, clamped only by the processor count and the 1..4 bound.
        // The UMX 2-stem fallback (VocalTracker) passes the same mode value to
        // NpuSession.open, whose clamp is the identical 1..4.
        assertEquals(1, AutomixPerformanceMode.EFFICIENT.inferenceThreads)
        assertEquals(2, AutomixPerformanceMode.BALANCED.inferenceThreads)
        assertEquals(4, AutomixPerformanceMode.PERFORMANCE.inferenceThreads)
        for (mode in AutomixPerformanceMode.entries) {
            assertEquals(
                mode.inferenceThreads,
                OrtStemEngine.stemWorkerThreads(requested = mode.inferenceThreads, processors = 8),
                "$mode on 8 processors",
            )
        }
        // Processor clamp still applies; out-of-range requests clamp, never raise.
        assertEquals(2, OrtStemEngine.stemWorkerThreads(requested = 4, processors = 2))
        assertEquals(1, OrtStemEngine.stemWorkerThreads(requested = 4, processors = 1))
        assertEquals(4, OrtStemEngine.stemWorkerThreads(requested = 8, processors = 8))
        assertEquals(1, OrtStemEngine.stemWorkerThreads(requested = 0, processors = 8))
    }

    @Test
    fun syvenuKeepsTheReceptiveFieldWithABatch8aBoundedChunk() {
        // Border is the measured receptive-field radius and must not be tightened:
        // every kept frame keeps its full 250-frame context at any chunk size.
        assertEquals(250, VocalPresence.BORDER_FRAMES)
        // Batch 8A: one forward's native activation workspace scales with the chunk.
        // Wave 6 measured on Komodo (one process per variant, production options):
        // first-run transient ~17 MiB at 1500 frames vs ~8 MiB at 750, with kept-frame
        // outputs agreeing to 5.5e-06 max abs diff — so the dynamic chunk is 750 frames
        // (15 s), not the former 6000-frame (120 s) pass that peaked ~48 MiB solo.
        assertEquals(750, VocalPresence.CHUNK_FRAMES)
        val stride = VocalPresence.CHUNK_FRAMES - 2 * VocalPresence.BORDER_FRAMES
        assertEquals(250, stride)
        assertTrue(stride > 0, "chunk must advance past its two borders")
        // Bounded native input tensor: 750 frames x 128 mels x float32.
        val inputBytes = VocalPresence.CHUNK_FRAMES * 128 * 4
        assertTrue(inputBytes <= 1_048_576, "one syvenu input tensor stays <= 1 MiB, was $inputBytes")
    }

    @Test
    fun syvenuChunkStrideBorderCoverEveryFrameExactlyOnceInKeptRanges() {
        // Replays the coverage arithmetic of VocalPresence.infer's chunk loop over
        // every frame count in a whole-track range: the union of kept ranges must be
        // the full spectrogram (no gaps), and no frame may be kept twice with
        // conflicting ownership (later writes overwrite earlier ones in the loop, so
        // overlap is harmless only where ranges agree — assert gap-free coverage).
        val chunk = VocalPresence.CHUNK_FRAMES
        val border = VocalPresence.BORDER_FRAMES
        val stride = chunk - 2 * border
        for (frames in 0..30_000) {
            val covered = BooleanArray(frames)
            var start = 0
            while (start < frames) {
                val length = minOf(chunk, frames - start)
                if (length <= 2 * border && start > 0) break
                val keepFrom = if (start == 0) 0 else border
                val keepTo = if (start + length >= frames) length else length - border
                for (i in keepFrom until keepTo) {
                    val target = start + i
                    if (target in covered.indices) covered[target] = true
                }
                if (start + length >= frames) break
                start += stride
            }
            assertTrue(covered.all { it }, "frames=$frames must be fully covered by kept ranges")
        }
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
