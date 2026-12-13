package com.music.bitchord.playback

import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

class AudioCacheLifecycleTest {
    private class Source(
        retainProbe: Boolean = false,
        strictIo: Boolean = false,
        knownLength: Long? = null,
    ) {
        var opened = false
        var opens = 0
        var closes = 0
        var available = 100L
        var failOpen = false
        var failRead = false
        var readException: IOException? = null
        var eof = false
        val reader = CachedReadSession(
            retainProbe = retainProbe,
            strictIo = strictIo,
            knownLength = knownLength,
            openAt = {
                check(!opened) { "a source was opened twice without closing" }
                opened = true
                opens++
                if (failOpen) throw IOException("partial open")
                available
            },
            read = { _, _, size ->
                check(opened)
                readException?.let { throw it }
                if (failRead) throw IOException("read failed")
                if (eof) -1 else size
            },
            closeSource = { check(opened); opened = false; closes++ },
        )
    }

    @Test fun tapeSizeProbesDoNotReopenOrRewindTheStream() {
        val source = Source(retainProbe = true)
        val bytes = ByteArray(8)
        repeat(3) { assertEquals(100L, source.reader.size()) }
        assertEquals(8, source.reader.readAt(0L, bytes, 0, 8))
        assertEquals(100L, source.reader.size())
        assertEquals(8, source.reader.readAt(8L, bytes, 0, 8))
        assertEquals(1, source.opens)
        source.reader.close()
        assertEquals(1, source.closes)
    }

    @Test fun failedTapeProbeReleasesTheSourceAndCanRetry() {
        val source = Source(retainProbe = true)
        source.failOpen = true
        assertEquals(-1L, source.reader.size())
        assertFalse(source.opened)
        source.failOpen = false
        assertEquals(100L, source.reader.size())
        source.reader.close()
        assertEquals(source.opens, source.closes)
    }

    @Test fun sizeBeforeReadAndRepeatedSizeProbesAlwaysCloseTheirSource() {
        val source = Source()
        repeat(3) {
            assertEquals(100L, source.reader.size())
            assertFalse(source.opened)
        }
        val bytes = ByteArray(8)
        assertEquals(8, source.reader.readAt(0L, bytes, 0, 8))
        assertEquals(8, source.reader.readAt(8L, bytes, 0, 8))
        assertEquals("sequential reads share a single open", 4, source.opens)
        source.reader.close()
        assertEquals(source.opens, source.closes)
    }

    @Test fun probingSizeAfterAReadAndSeekingDoNotLeakHandles() {
        val source = Source()
        val bytes = ByteArray(4)
        assertEquals(4, source.reader.readAt(0L, bytes, 0, 4))
        assertEquals(100L, source.reader.size())
        assertFalse(source.opened)
        assertEquals(4, source.reader.readAt(42L, bytes, 0, 4))
        assertEquals(4, source.reader.readAt(2L, bytes, 0, 4))
        source.reader.close()
        source.reader.close()
        assertEquals(source.opens, source.closes)
    }

    @Test fun failedAndEmptyOpensReleaseTheirPartialHandleAndRemainRetryable() {
        val source = Source()
        val bytes = ByteArray(4)
        source.failOpen = true
        assertEquals(-1L, source.reader.size())
        assertEquals(-1, source.reader.readAt(0L, bytes, 0, 4))
        assertFalse(source.opened)
        source.failOpen = false
        source.available = 0L
        assertEquals(-1, source.reader.readAt(0L, bytes, 0, 4))
        assertFalse(source.opened)
        source.available = 100L
        assertEquals(4, source.reader.readAt(0L, bytes, 0, 4))
        source.reader.close()
        assertEquals(source.opens, source.closes)
    }

    @Test fun readFailureAndEofCloseBeforeTheNextRead() {
        val source = Source()
        val bytes = ByteArray(4)
        source.failRead = true
        assertEquals(-1, source.reader.readAt(0L, bytes, 0, 4))
        assertFalse(source.opened)
        source.failRead = false
        source.eof = true
        assertEquals(-1, source.reader.readAt(0L, bytes, 0, 4))
        assertFalse(source.opened)
        source.eof = false
        assertEquals(4, source.reader.readAt(0L, bytes, 0, 4))
        source.reader.close()
        assertEquals(source.opens, source.closes)
    }

    @Test fun zeroLengthReadDoesNotOpenAnything() {
        val source = Source()
        assertEquals(0, source.reader.readAt(0L, ByteArray(0), 0, 0))
        source.reader.close()
        assertEquals(0, source.opens)
        assertEquals(0, source.closes)
    }

    @Test fun fetchOwnershipSurvivesCacheResetAndStaleCompletionCannotRemoveNewWork() {
        val registry = AnalysisFetchRegistry()
        val old = requireNotNull(registry.claim("B", false, 0L))
        registry.reset("B")
        assertNull(registry.claim("B", false, 0L))
        assertTrue(registry.isRunning("B"))
        registry.finish(old, true, 0L)
        val replacement = requireNotNull(registry.claim("B", false, 1L))
        registry.finish(old, false, 2L)
        assertTrue(registry.isRunning("B"))
        registry.finish(replacement, true, 3L)
        assertFalse(registry.isRunning("B"))
    }

    @Test fun completedFetchIsNotAReadinessClaimAfterEviction() {
        val registry = AnalysisFetchRegistry()
        val work = requireNotNull(registry.claim("B", false, 0L))
        registry.finish(work, true, 1L)
        assertNull(registry.claim("B", true, 2L))
        assertNotNull("eviction must allow bytes to be fetched again", registry.claim("B", false, 3L))
    }

    @Test fun repeatedShortFetchesBackOffButNeverRequireProcessRestart() {
        val registry = AnalysisFetchRegistry()
        var now = 0L
        repeat(12) {
            val work = requireNotNull(registry.claim("B", false, now))
            registry.finish(work, false, now)
            assertFalse(registry.isRunning("B"))
            assertNull(registry.claim("B", false, now + 14_999L))
            now += 120_000L
        }
        val work = requireNotNull(registry.claim("B", false, now))
        registry.finish(work, false, now)
        assertNull(registry.claim("B", true, now + 1L))
        assertNotNull("actual readiness clears failure backoff", registry.claim("B", false, now + 2L))
    }

    @Test fun cancellationBeforeDispatchAlwaysReleasesTheFetchClaim() {
        val registry = AnalysisFetchRegistry()
        val work = requireNotNull(registry.claim("B", false, 0L))
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        scope.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) { fail("cancelled producer cannot start") }
        job.invokeOnCompletion { registry.finish(work, false, 0L) }
        job.start()
        assertFalse(registry.isRunning("B"))
        assertNotNull(registry.claim("B", false, 120_000L))
    }

    @Test fun lruTouchesNeverPermitAnIdenticalRefusedDecodeButReplacementDoes() {
        val version = CachedByteRevision()
        repeat(10) { version.touched() }
        assertEquals(0L, version.revision.get())
        version.added()
        assertEquals(1L, version.revision.get())
        assertEquals("growth keeps the head retry byte threshold", 0L, version.epoch.get())
        version.removed()
        version.added()
        assertEquals("same-size replacement must invalidate a refusal", 3L, version.revision.get())
        assertEquals(1L, version.epoch.get())
    }

    @Test fun strictTapeProbeFailureCannotBeErasedByAnotherOpen() {
        val source = Source(retainProbe = true, strictIo = true)
        source.failOpen = true
        assertEquals(-1L, source.reader.size())
        val failure = source.reader.failure()
        assertTrue(failure is IOException)
        source.failOpen = false
        assertEquals(-1L, source.reader.size())
        val retry = runCatching { source.reader.readAt(0L, ByteArray(1), 0, 1) }
        assertSame(failure, retry.exceptionOrNull())
        assertSame(failure, source.reader.failure())
        assertEquals(1, source.opens)
        assertEquals(1, source.closes)
    }

    @Test fun strictTapeReadLatchesIoAndInterruptedFailuresWithoutReopening() {
        val source = Source(retainProbe = true, strictIo = true)
        val bytes = ByteArray(8)
        assertEquals(100L, source.reader.size())
        assertEquals(8, source.reader.readAt(0L, bytes, 0, 8))
        assertNull(source.reader.failure())

        source.readException = InterruptedIOException("Tape window closed")
        val thrown = runCatching { source.reader.readAt(8L, bytes, 0, 8) }.exceptionOrNull()
        assertTrue(thrown is InterruptedIOException)
        assertSame(thrown, source.reader.failure())
        assertFalse(source.opened)

        // Even if the caller tries to read again after an IO failure, the error stays latched
        // and never reopens upstream.
        val opensBeforeRetry = source.opens
        source.readException = null
        assertTrue(runCatching { source.reader.readAt(0L, bytes, 0, 8) }.exceptionOrNull() is InterruptedIOException)
        assertEquals(opensBeforeRetry, source.opens)
        assertSame(thrown, source.reader.failure())
        assertEquals(source.opens, source.closes)
    }

    @Test fun strictTapeReadFlagsPrematureEofBeforeKnownLength() {
        val source = Source(retainProbe = true, strictIo = true)
        val bytes = ByteArray(8)
        assertEquals(100L, source.reader.size())
        assertEquals(8, source.reader.readAt(0L, bytes, 0, 8))
        source.eof = true
        val thrown = runCatching { source.reader.readAt(8L, bytes, 0, 8) }.exceptionOrNull()
        assertTrue(thrown is IOException)
        assertSame(thrown, source.reader.failure())
        assertFalse(source.opened)
        assertEquals(source.opens, source.closes)
    }

    @Test fun strictTapeReadTreatsAtOrPastKnownLengthAsCleanEof() {
        val source = Source(strictIo = true, knownLength = 16L)
        val bytes = ByteArray(8)
        assertEquals(16L, source.reader.size())
        assertEquals(0, source.opens)
        assertEquals(8, source.reader.readAt(0L, bytes, 0, 8))
        assertEquals(8, source.reader.readAt(8L, bytes, 0, 8))
        assertEquals(-1, source.reader.readAt(16L, bytes, 0, 8))
        assertEquals(-1, source.reader.readAt(32L, bytes, 0, 8))
        assertNull(source.reader.failure())
        assertEquals(1, source.opens)
        source.reader.close()
        assertEquals(1, source.closes)
    }

    @Test fun strictTapeChunkedStreamAllowsCleanEofWhenLengthIsUnknown() {
        val source = Source(retainProbe = true, strictIo = true)
        source.available = -1L
        val bytes = ByteArray(8)
        assertEquals(-1L, source.reader.size())
        assertEquals(8, source.reader.readAt(0L, bytes, 0, 8))
        source.eof = true
        assertEquals(-1, source.reader.readAt(8L, bytes, 0, 8))
        assertNull(source.reader.failure())
        assertEquals(source.opens, source.closes)
    }

}
