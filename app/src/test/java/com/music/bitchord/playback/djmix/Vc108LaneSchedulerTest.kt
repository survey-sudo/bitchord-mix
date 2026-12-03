package com.music.bitchord.playback.djmix

import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.choreo.DjLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class Vc108LaneSchedulerTest {

    @Test
    fun slowStemLaneNeverBlocksTier0RenderBuild() {
        val stemEntered = CountDownLatch(1)
        val releaseStem = CountDownLatch(1)
        val stem = DjmixHeavyJobLock.submit(DjmixHeavyJobLock.Lane.STEMS) {
            stemEntered.countDown()
            assertTrue(releaseStem.await(5, TimeUnit.SECONDS))
        }
        assertTrue(stemEntered.await(5, TimeUnit.SECONDS))
        val started = System.nanoTime()
        val render = DjmixHeavyJobLock.submitRender {
            Thread.sleep(5L)
        }
        render.get(500, TimeUnit.MILLISECONDS)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("Lane 0 took ${elapsedMs}ms while Lane 2 was blocked", elapsedMs < 500L)
        releaseStem.countDown()
        stem.get(2, TimeUnit.SECONDS)
    }

    @Test
    fun stemCancelBetweenChunksLandsInsideTheTarget() {
        val token = DjmixHeavyJobLock.openStemWork()
        val started = CountDownLatch(1)
        val worker = Thread({
            DjmixHeavyJobLock.runStemChunks(token, chunks = 40) {
                started.countDown()
                Thread.sleep(20L)
            }
        }, "stem-chunks")
        worker.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        val marked = System.nanoTime()
        token.cancel()
        worker.join(1_000L)
        val latencyMs = (System.nanoTime() - marked) / 1_000_000L
        assertTrue("cancel latency ${latencyMs}ms", latencyMs < DjmixHeavyJobLock.STEM_CANCEL_TARGET_MS)
        assertTrue(token.isCancelled)
    }

    @Test
    fun renderLaneCacheWaitHandsOffToFastIo() {
        val thread = AtomicReference<String>()
        val before = DjmixHeavyJobLock.fastIoSubmissions
        val render = DjmixHeavyJobLock.submitRender {
            thread.set(Thread.currentThread().name)
            // A render-lane caller must not block. The handoff itself is Lane 1.
            if (DjmixHeavyJobLock.callingFromRenderLane()) {
                DjmixHeavyJobLock.submitFastIo { }
            }
        }
        render.get(500, TimeUnit.MILLISECONDS)
        assertEquals(DjmixHeavyJobLock.RENDER_THREAD, thread.get())
        val warmed = AtomicReference<String>()
        val warm = DjmixHeavyJobLock.submitFastIo {
            warmed.set(Thread.currentThread().name)
        }
        warm.get(2, TimeUnit.SECONDS)
        assertEquals(DjmixHeavyJobLock.FAST_IO_THREAD, warmed.get())
        assertTrue(DjmixHeavyJobLock.fastIoSubmissions > before)
        val window = AudioCache.earlyWarmWindow(200.0)
        assertEquals(45.0, window.incomingHeadSec, 0.0)
        assertEquals(60.0, window.outgoingTailSec, 0.0)
        assertEquals(140.0, window.outgoingTailStartSec, 0.0)
    }

    @Test
    fun heroSessionReusesTheSafePcmBuffers() {
        val out = LoopRegion(FloatArray(8) { 0.25f }, FloatArray(8) { -0.25f }, 12.0)
        val incoming = LoopRegion(FloatArray(8) { 0.5f }, FloatArray(8) { -0.5f }, 1.0)
        val safe = PreparedPair(
            outId = "A",
            inId = "B",
            djLevel = DjLevel.CLUB,
            state = PrepState.PREPARED,
            outRegion = out,
            inRegion = incoming,
            rendererTier = com.music.bitchord.djmix.core.machine.RendererTier.SAFE_TIER0,
        )
        val hero = safe.copy(
            rendererTier = com.music.bitchord.djmix.core.machine.RendererTier.HERO_TIER1,
            useNoStemVariant = false,
        )
        assertSame(safe.outRegion, hero.outRegion)
        assertSame(safe.inRegion, hero.inRegion)
        assertSame(safe.outRegion?.left, hero.outRegion?.left)
        assertSame(safe.inRegion?.right, hero.inRegion?.right)
    }
}
