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
}
