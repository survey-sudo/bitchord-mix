package com.music.bitchord.playback.djmix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Acceptance invariant for the stem lane (deterministic: latches + the real
 * single-thread stem executor and shared permit, no sleeps except bounded
 * latch-timeout hang guards):
 *
 * A is running native separation → skip (cancel A) → B is admitted → A's late
 * abort/completion arrives. B must be unaffected (not cancelled/closed), A's
 * memory permit is released only when A's native block has actually returned
 * (never at the cancel request), exactly once, and B never starts native work
 * on A's reservation. A stale owner's late cancel cannot free or charge B's
 * lease. Afterwards the lane is free for the next song.
 *
 * The fake native blocks poll the token between "chunks" exactly as
 * OrtStemEngine separation does via the lane token/`shouldAbort`.
 */
class StemLanePermitInvariantTest {

    private fun newEvents(): MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Bounded poll loop: exits (returns true) when [release] fires or token cancels. */
    private fun pollUntil(token: DjmixHeavyJobLock.StemCancellationToken, release: CountDownLatch): Boolean {
        while (true) {
            if (!token.beforeChunk()) return false
            if (release.await(5L, TimeUnit.MILLISECONDS)) return true
        }
    }

    @Test
    fun lateAbortRetiresPermitBeforeBStartsNativeWork() {
        val events = newEvents()
        val aEntered = CountDownLatch(1)
        val aRelease = CountDownLatch(1)
        val aExited = CountDownLatch(1)
        val bEntered = CountDownLatch(1)
        val bRelease = CountDownLatch(1)
        val aSkipped = AtomicBoolean(false)
        val bSkipped = AtomicBoolean(false)
        val bToken = AtomicReference<DjmixHeavyJobLock.StemCancellationToken?>(null)

        val futureA = DjmixHeavyJobLock.submitStems(onSkipped = { aSkipped.set(true) }, generation = 11L) { token ->
            events.add("A-start")
            aEntered.countDown()
            pollUntil(token, aRelease)
            events.add("A-exit")
            aExited.countDown()
        }
        assertTrue(aEntered.await(5L, TimeUnit.SECONDS))

        val futureB = DjmixHeavyJobLock.submitStems(onSkipped = { bSkipped.set(true) }, generation = 12L) { token ->
            bToken.set(token)
            events.add("B-start")
            bEntered.countDown()
            pollUntil(token, bRelease)
            events.add("B-exit")
        }
        // B is queued behind A on the single stem thread: it cannot have started.
        assertEquals(listOf("A-start"), events.toList())

        // Skip A. The cancel request alone must not free the permit or start B:
        // A is still inside its native block (latched), so B-start is impossible
        // until A's block actually returns.
        DjmixHeavyJobLock.cancelActiveStems(11L)
        assertTrue("A must retire after its chunk poll sees the cancel", aExited.await(5L, TimeUnit.SECONDS))
        assertTrue("B starts only after A exited native work", bEntered.await(5L, TimeUnit.SECONDS))
        assertTrue(events.indexOf("A-exit") < events.indexOf("B-start"))
        assertFalse("A ran (then aborted), so onSkipped must not fire for A", aSkipped.get())
        assertFalse("B's token must not be cancelled by A's skip", bToken.get()!!.isCancelled)
        assertFalse(bSkipped.get())
        assertTrue("B now holds the permit", DjmixHeavyJobLock.held)

        bRelease.countDown()
        futureA.get(5L, TimeUnit.SECONDS)
        futureB.get(5L, TimeUnit.SECONDS)
        assertFalse("permit released exactly once, after B returned", DjmixHeavyJobLock.held)
        assertEquals(listOf("A-start", "A-exit", "B-start", "B-exit"), events.toList())
    }

    @Test
    fun lateCompletionAndLateCancelNeverTouchB() {
        val events = newEvents()
        val aEntered = CountDownLatch(1)
        val aRelease = CountDownLatch(1)
        val bEntered = CountDownLatch(1)
        val bRelease = CountDownLatch(1)
        val bToken = AtomicReference<DjmixHeavyJobLock.StemCancellationToken?>(null)

        val futureA = DjmixHeavyJobLock.submitStems(onSkipped = {}, generation = 21L) { _ ->
            events.add("A-start")
            aEntered.countDown()
            // Native chunk that does not poll: completes late, after the skip.
            assertTrue(aRelease.await(5L, TimeUnit.SECONDS))
            events.add("A-complete")
        }
        assertTrue(aEntered.await(5L, TimeUnit.SECONDS))

        val futureB = DjmixHeavyJobLock.submitStems(onSkipped = {}, generation = 22L) { token ->
            bToken.set(token)
            events.add("B-start")
            bEntered.countDown()
            pollUntil(token, bRelease)
            events.add("B-exit")
        }
        assertEquals(listOf("A-start"), events.toList())

        // Skip A while its native chunk is still running: permit retained, B queued.
        DjmixHeavyJobLock.cancelActiveStems(21L)
        assertTrue("permit stays with the still-running native owner", DjmixHeavyJobLock.held)
        assertEquals(listOf("A-start"), events.toList())

        // A's chunk finishes late (completion outcome, not abort).
        aRelease.countDown()
        assertTrue(bEntered.await(5L, TimeUnit.SECONDS))
        assertTrue(events.indexOf("A-complete") < events.indexOf("B-start"))

        // A's late duplicate cancel arrives now that B owns the lane: no-op for B.
        DjmixHeavyJobLock.cancelActiveStems(21L)
        assertFalse("stale cancel must not land on B's token", bToken.get()!!.isCancelled)

        bRelease.countDown()
        futureA.get(5L, TimeUnit.SECONDS)
        futureB.get(5L, TimeUnit.SECONDS)
        assertFalse(DjmixHeavyJobLock.held)
        assertEquals(listOf("A-start", "A-complete", "B-start", "B-exit"), events.toList())
    }

    @Test
    fun cancelWhileQueuedBeforeTokenOpensStillSkipsNativeWork() {
        val events = newEvents()
        val blockerEntered = CountDownLatch(1)
        val blockerRelease = CountDownLatch(1)
        val aRan = AtomicBoolean(false)
        val aSkipped = CountDownLatch(1)
        val bRan = CountDownLatch(1)

        // Occupy the single stem thread so A's task cannot start (and cannot
        // open its token) until we choose.
        val blocker = DjmixHeavyJobLock.submitStems(onSkipped = {}, generation = 90L) { token ->
            events.add("blocker-start")
            blockerEntered.countDown()
            pollUntil(token, blockerRelease)
            events.add("blocker-exit")
        }
        assertTrue(blockerEntered.await(5L, TimeUnit.SECONDS))

        val futureA = DjmixHeavyJobLock.submitStems(onSkipped = { aSkipped.countDown() }, generation = 91L) { _ ->
            aRan.set(true)
        }
        // Late-cancel-before-start: A is queued, its token does not exist yet.
        DjmixHeavyJobLock.cancelActiveStems(91L)
        assertEquals(listOf("blocker-start"), events.toList())

        blockerRelease.countDown()
        assertTrue("queued A must skip via its pre-cancelled token", aSkipped.await(5L, TimeUnit.SECONDS))
        assertFalse("A never ran native work", aRan.get())
        blocker.get(5L, TimeUnit.SECONDS)
        futureA.get(5L, TimeUnit.SECONDS)

        // The next song is unaffected and runs normally.
        val futureB = DjmixHeavyJobLock.submitStems(onSkipped = {}, generation = 92L) { token ->
            assertTrue(token.beforeChunk())
            bRan.countDown()
        }
        assertTrue(bRan.await(5L, TimeUnit.SECONDS))
        futureB.get(5L, TimeUnit.SECONDS)
        assertFalse(DjmixHeavyJobLock.held)
    }

    @Test
    fun cancelWhileWaitingForPermitSkipsNativeWorkAndFreesNothingTwice() {
        val aRan = AtomicBoolean(false)
        val aSkipped = CountDownLatch(1)
        // Main thread holds the shared permit (e.g. analysis); A waits inside
        // withHeavyJobLock polling its token, B not yet submitted.
        DjmixHeavyJobLock.withHeavyJobLock {
            assertTrue(DjmixHeavyJobLock.held)
            val futureA = DjmixHeavyJobLock.submitStems(onSkipped = { aSkipped.countDown() }, generation = 31L) { _ ->
                aRan.set(true)
            }
            // Skip lands while A is still waiting for the permit.
            DjmixHeavyJobLock.cancelActiveStems(31L)
            assertTrue("A must skip out of the permit wait", aSkipped.await(5L, TimeUnit.SECONDS))
            assertFalse("A never started native work", aRan.get())
            assertTrue("permit still held by the outer owner, exactly once", DjmixHeavyJobLock.held)
            futureA.get(5L, TimeUnit.SECONDS)
        }
        assertFalse(DjmixHeavyJobLock.held)

        // Next song after the sequence: lane and permit fully available.
        val bRan = CountDownLatch(1)
        val futureB = DjmixHeavyJobLock.submitStems(onSkipped = {}, generation = 32L) { token ->
            assertTrue(token.beforeChunk())
            bRan.countDown()
        }
        assertTrue(bRan.await(5L, TimeUnit.SECONDS))
        futureB.get(5L, TimeUnit.SECONDS)
        assertFalse(DjmixHeavyJobLock.held)
        assertEquals("ok", DjmixHeavyJobLock.withHeavyJobLock({ false }) { "ok" })
    }
}
