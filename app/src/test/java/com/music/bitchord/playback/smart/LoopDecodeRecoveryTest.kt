package com.music.bitchord.playback.smart

import org.junit.Assert.*
import org.junit.Test

class LoopDecodeRecoveryTest {
    private val b = LoopDecodeRecovery.Key("B", 48_000, 12.56, 45.92)

    @Test fun aFailedByteSnapshotUsesRealUpstreamAndIsNotRetriedUntilBytesChange() {
        val recovery = LoopDecodeRecovery()
        var cachedReads = 0
        var upstreamReads = 0
        fun read(version: String) = recovery.decode(b, version, { false }, {
            cachedReads++
            null
        }, { upstreamReads++; "pcm" })
        assertEquals("pcm", read("prefix=65536"))
        repeat(4) { assertEquals("pcm", read("prefix=65536")) }
        assertEquals(1, cachedReads)
        assertEquals(5, upstreamReads)
        assertEquals("pcm", read("prefix=1048576"))
        assertEquals("growth must admit a new cached read", 2, cachedReads)
    }

    @Test fun aCancelledReadCannotPoisonTheNextQueueOccurrence() {
        val recovery = LoopDecodeRecovery()
        var cancelled = false
        assertNull(recovery.decode(b, "v1", { cancelled }, {
            cancelled = true
            null
        }, { error("cancelled decode must not open upstream") }))
        cancelled = false
        assertEquals("cached-pcm", recovery.decode(b, "v1", { cancelled }, { "cached-pcm" }, {
            error("a cancelled attempt must not blacklist a cached copy")
        }))
    }

    @Test fun failureIsWindowScopedAndReleaseClearsIt() {
        val recovery = LoopDecodeRecovery()
        assertNull(recovery.decode<String>(b, "v1", { false }, { null }, { null }))
        assertEquals("A", recovery.decode(b.copy(trackId = "A"), "v1", { false }, { "A" }, { null }))
        assertEquals("tail", recovery.decode(b.copy(fromSec = 42.6, toSec = 72.2), "v1", { false }, { "tail" }, { null }))
        recovery.clear()
        assertEquals("B", recovery.decode(b, "v1", { false }, { "B" }, { null }))
    }

    @Test fun aLocalFileWithoutAnUpstreamNeverAcquiresAStickyFailure() {
        val recovery = LoopDecodeRecovery()
        assertNull(recovery.decode<String>(b, "local", { false }, { null }, streaming = null))
        assertEquals("local-pcm", recovery.decode(b, "local", { false }, { "local-pcm" }, streaming = null))
    }

    @Test fun historyIsBoundedAndNeverRetainsAudio() {
        val recovery = LoopDecodeRecovery(maxEntries = 1)
        for (key in listOf(b, b.copy(trackId = "A"))) {
            assertNull(recovery.decode<String>(key, "v1", { false }, { null }, { null }))
        }
        assertEquals("B", recovery.decode(b, "v1", { false }, { "B" }, { null }))
    }

    @Test fun upstreamNullIsNeverStickyButTheSameFailedCachedSnapshotIsSkipped() {
        val recovery = LoopDecodeRecovery()
        var cachedReads = 0
        var upstreamReads = 0
        fun read(version: String) = recovery.decode<String>(b, version, { false },
            cached = { cachedReads++; null },
            streaming = { upstreamReads++; null },
        )
        repeat(5) { assertNull(read("B:100/100:1")) }
        assertEquals(1, cachedReads)
        assertEquals("fresh resolving readers are retryable after transport/codec pressure", 5, upstreamReads)
        assertNull(read("B:100/100:3"))
        assertEquals("same-size replacement is new cache evidence", 2, cachedReads)
        assertEquals(6, upstreamReads)
        assertEquals("recovered", recovery.decode(b, "B:100/100:3", { false },
            cached = { error("do not repeat the unchanged failed cache reader") }, streaming = { "recovered" }))
    }

    @Test fun cancelledUpstreamReadDoesNotRefuseTheNextAttempt() {
        val recovery = LoopDecodeRecovery()
        var cancelled = false
        assertNull(recovery.decode<String>(b, "v1", { cancelled }, cached = { null },
            streaming = { cancelled = true; null }))
        cancelled = false
        assertEquals("pcm", recovery.decode(b, "v1", { cancelled }, cached = { null }, streaming = { "pcm" }))
    }


    @Test fun aNonNullPartialPcmDecodeMustTryTheOtherReaderInsteadOfRepeatingThePartial() {
        val recovery = LoopDecodeRecovery()
        val full = recovery.decode(b, "v1", { false }, cached = {
            1_000.takeIf { loopPcmCovers(b.fromSec, b.toSec, b.fromSec, it, 48_000.0) }
        }, streaming = { 1_602_000 })
        assertEquals(1_602_000, full)
        assertFalse(loopPcmCovers(12.56, 45.92, 12.56, 1_000, 48_000.0))
        assertFalse(loopPcmCovers(12.56, 45.92, 12.8, 2_000_000, 48_000.0))
        assertTrue(loopPcmCovers(12.56, 45.92, 12.56, 1_601_280, 48_000.0))
        assertFalse(loopPcmCovers(0.0, 1.0, 0.0, 48_000, Double.NaN))
    }

    @Test fun completeSourceAcceptsRealCodecEofSlightlyBeforeContainerDuration() {
        // B6S8BoAK52M case: container duration 188.421 s, complete cached decode ends ~25 ms earlier.
        val frames = ((188.396 - 170.0) * 48_000.0).toInt()
        assertTrue(
            loopPcmCovers(
                requestedFrom = 170.111,
                requestedTo = 188.421,
                decodedFrom = 170.0,
                frames = frames,
                sampleRate = 48_000.0,
                durationSeconds = 188.421,
                sourceComplete = true,
            ),
        )
        // Incomplete cached prefix must still fail so upstream recovery runs.
        assertFalse(
            loopPcmCovers(
                requestedFrom = 170.111,
                requestedTo = 188.421,
                decodedFrom = 170.0,
                frames = frames,
                sampleRate = 48_000.0,
                durationSeconds = 188.421,
                sourceComplete = false,
            ),
        )
        // Mid-track truncation on a complete source must still fail.
        assertFalse(
            loopPcmCovers(
                requestedFrom = 50.0,
                requestedTo = 70.0,
                decodedFrom = 50.0,
                frames = (19.9 * 48_000.0).toInt(),
                sampleRate = 48_000.0,
                durationSeconds = 188.421,
                sourceComplete = true,
            ),
        )
        // Track-start codec priming delay (padded to 0.0 by TrackAnalyzer) is accepted.
        assertTrue(
            loopPcmCovers(
                requestedFrom = 0.0,
                requestedTo = 10.0,
                decodedFrom = 0.020,
                frames = (9.98 * 48_000.0).toInt(),
                sampleRate = 48_000.0,
                durationSeconds = 188.421,
                sourceComplete = true,
            ),
        )
    }

}
