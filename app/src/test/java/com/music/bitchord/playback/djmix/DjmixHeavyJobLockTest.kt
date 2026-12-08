package com.music.bitchord.playback.djmix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * vc104 PR-4 objective 2: the process-wide [DjmixHeavyJobLock] must serialise whole-track
 * analysis, SCNet stem separation and native session preparation so their peak RSS never
 * overlaps (the POCO F6 LMK force-close failure mode).
 */
class DjmixHeavyJobLockTest {

    @Test
    fun cancelledWaiterLeavesWhileNativeOwnerKeepsItsPermit() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val waiterDone = CountDownLatch(1)
        val ran = AtomicBoolean(false)
        val holder = Thread {
            DjmixHeavyJobLock.withHeavyJobLock {
                entered.countDown()
                release.await(5L, TimeUnit.SECONDS)
            }
        }
        val waiter = Thread {
            DjmixHeavyJobLock.withHeavyJobLock({ cancelled.get() }) { ran.set(true) }
            waiterDone.countDown()
        }
        holder.start()
        try {
            assertTrue(entered.await(2L, TimeUnit.SECONDS))
            waiter.start()
            cancelled.set(true)
            assertTrue(waiterDone.await(1L, TimeUnit.SECONDS))
            assertTrue("native owner must retain its permit", DjmixHeavyJobLock.held)
            assertTrue(!ran.get())
        } finally {
            release.countDown()
            holder.join(2_000L)
            waiter.join(2_000L)
        }
        assertEquals("next", DjmixHeavyJobLock.withHeavyJobLock({ false }) { "next" })
    }

    @Test
    fun analysisStemAndPrepJobsNeverOverlap() {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val overlaps = AtomicInteger(0)
        // Simulated job kinds exactly as wired in production: analysis pass, SCNet separation,
        // and native renderer/session preparation.
        val kinds = listOf("analysis", "scnet", "prep")
        val iterations = 60
        val start = CountDownLatch(1)
        val threads = kinds.map { kind ->
            Thread({
                start.await()
                repeat(iterations) {
                    DjmixHeavyJobLock.withHeavyJobLock {
                        val now = active.incrementAndGet()
                        if (now > 1) overlaps.incrementAndGet()
                        maxActive.updateAndGet { previous -> maxOf(previous, now) }
                        // Hold long enough that a missing lock would overlap on any scheduler.
                        Thread.sleep(1L)
                        active.decrementAndGet()
                    }
                }
            }, "heavy-$kind")
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join(30_000L) }

        assertEquals("three heavy-job kinds overlapped", 0, overlaps.get())
        assertEquals("exactly one heavy job may run at a time", 1, maxActive.get())
        assertEquals(0, active.get())
    }

    @Test
    fun tryLockRefusesWhileAnotherHeavyJobRuns() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread({
            DjmixHeavyJobLock.withHeavyJobLock {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }, "heavy-holder")
        holder.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(DjmixHeavyJobLock.held)
            assertNull("a busy heavy slot must not be entered", DjmixHeavyJobLock.tryWithHeavyJobLock { "ran" })
        } finally {
            release.countDown()
            holder.join(5_000L)
        }
        assertEquals("ran", DjmixHeavyJobLock.tryWithHeavyJobLock { "ran" })
        assertTrue(!DjmixHeavyJobLock.held)
    }

    @Test
    fun lockIsReentrantOnTheOwningThread() {
        val result = DjmixHeavyJobLock.withHeavyJobLock {
            assertTrue(DjmixHeavyJobLock.heldByCurrentThread)
            DjmixHeavyJobLock.withHeavyJobLock { 42 }
        }
        assertEquals(42, result)
    }

    @Test
    fun renderBuildIsVisibleToStemScheduling() {
        // Not asserted false before/after: another test class may legitimately leave a build in flight.
        DjmixHeavyJobLock.withRenderLane {
            assertTrue("stem prefetch must hold off while a session builds", DjmixHeavyJobLock.renderBuildActive)
        }
    }

    @Test
    fun aStemJobThatYieldsOnAnalysisDemandReleasesThePermitToTheWaitingAnalysis() {
        // Production contract: the stem job polls an abort that turns true when analysis is pending, so
        // the analysis queued on the shared permit runs next instead of waiting out the whole window.
        val analysisPending = AtomicBoolean(false)
        val stemEntered = CountDownLatch(1)
        val analysisRan = CountDownLatch(1)
        val stemYielded = AtomicBoolean(false)
        val stem = DjmixHeavyJobLock.submitStems(onSkipped = {}) { token ->
            stemEntered.countDown()
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                if (token.isCancelled || analysisPending.get()) { stemYielded.set(analysisPending.get()); break }
                Thread.sleep(5L)
            }
        }
        try {
            assertTrue(stemEntered.await(2L, TimeUnit.SECONDS))
            val analysis = Thread({
                analysisPending.set(true)
                DjmixHeavyJobLock.withHeavyJobLock({ false }) { analysisRan.countDown() }
            }, "analysis-waiter")
            analysis.start()
            assertTrue("analysis must get the permit as soon as the stem window yields",
                analysisRan.await(2L, TimeUnit.SECONDS))
            assertTrue(stemYielded.get())
            analysis.join(2_000L)
        } finally {
            stem.cancel(false)
        }
    }
}
