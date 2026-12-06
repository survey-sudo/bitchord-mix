package com.music.bitchord.playback.smart

import com.music.bitchord.playback.djmix.DjmixHeavyJobLock
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AnalysisWorkRegistryTest {
    @Test fun supersededSlowPassReleasesTheSerializedLaneForTwoLaterTracks() {
        val registry = AnalysisWorkRegistry()
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(2)
        val published = CopyOnWriteArrayList<String>()
        val old = requireNotNull(registry.claim("old", 0L))
        executor.execute {
            try {
                if (registry.start(old, 0L)) DjmixHeavyJobLock.withHeavyJobLock({ old.cancelled }) {
                    entered.countDown()
                    while (!old.cancelled) Thread.sleep(1L)
                }
                if (registry.isCurrent(old)) published += "old"
            } finally { registry.finish(old) }
        }
        try {
            assertTrue(entered.await(2L, TimeUnit.SECONDS))
            registry.retain(setOf("B", "C"))
            for (id in listOf("B", "C")) {
                val work = requireNotNull(registry.claim(id, 5L))
                executor.execute {
                    try {
                        if (registry.start(work, 10L)) DjmixHeavyJobLock.withHeavyJobLock({ work.cancelled }) {
                            if (registry.isCurrent(work)) published += id
                        }
                    } finally { registry.finish(work); finished.countDown() }
                }
            }
            assertTrue(finished.await(2L, TimeUnit.SECONDS))
            assertEquals(listOf("B", "C"), published)
            assertTrue(registry.isEmpty())
        } finally {
            registry.cancel("old")
            executor.shutdownNow()
        }
    }

    @Test fun lateCancelledCleanupCannotRemoveANewPassForTheSameId() {
        val registry = AnalysisWorkRegistry()
        val first = requireNotNull(registry.claim("A", 0L))
        assertTrue(registry.start(first, 1L))
        registry.cancel("A")
        // The native owner still counts as busy even though the waiter was cancelled.
        assertTrue(registry.isNotEmpty())
        val second = requireNotNull(registry.claim("A", 2L))
        registry.finish(first)
        assertFalse(registry.isCurrent(first))
        assertFalse(registry.publishIfCurrent(first) { fail("late stale pass published") })
        assertTrue(registry.isCurrent(second))
        assertTrue("A" in registry)
        assertTrue(registry.start(second, 3L))
        registry.finish(second)
        assertTrue(registry.isEmpty())
    }

    @Test fun queuedTimeCannotConsumeTheExecutionDeadline() {
        val registry = AnalysisWorkRegistry()
        val work = requireNotNull(registry.claim("B", 0L))
        assertFalse(work.expired(900_000L, 35_000L))
        assertTrue(registry.start(work, 900_000L))
        assertFalse(work.expired(934_999L, 35_000L))
        assertTrue(work.expired(935_000L, 35_000L))
        registry.finish(work)
    }

    @Test fun cancelledQueuedWorkNeverStartsAndRepeatedIdsReadmit() {
        val registry = AnalysisWorkRegistry()
        val stale = requireNotNull(registry.claim("A", 0L))
        registry.retain(setOf("B", "C"))
        assertFalse(registry.start(stale, 1L))
        val repeated = requireNotNull(registry.claim("A", 2L))
        registry.finish(stale)
        assertTrue(registry.isCurrent(repeated))
        assertNull(registry.claim("A", 3L))
        registry.finish(repeated)
    }

    @Test fun transientRetryHasCooldownCapAndOccurrenceReset() {
        val gate = AnalysisRetryGate()
        assertTrue(gate.allow("A", "rendition", 0L))
        gate.failed("A", "rendition", 0L)
        repeat(8_000) { assertFalse(gate.allow("A", "rendition", it.toLong())) }
        assertTrue(gate.allow("A", "rendition", 8_000L))
        gate.failed("A", "rendition", 8_000L)
        assertFalse(gate.allow("A", "rendition", 100_000L))
        assertTrue(gate.allow("B", "rendition", 8_000L))
        assertTrue(gate.allow("A", "new-rendition", 8_000L))
        gate.reset("A")
        assertTrue(gate.allow("A", "rendition", 100_000L))
    }

    @Test fun codecEosWithoutOutputHasABoundedNoProgressDeadline() {
        val progress = DecodeProgressDeadline(0L, budgetNs = 100L)
        progress.progressed(50L) // EOS accepted by input; output never returns.
        assertFalse(progress.expired(149L))
        assertTrue(progress.expired(150L))
    }
}
