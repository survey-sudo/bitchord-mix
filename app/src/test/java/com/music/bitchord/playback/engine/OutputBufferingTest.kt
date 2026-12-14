package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputBufferingTest {
    @Test fun deviceBufferHoldsTheWholeRenderRing() {
        // Float stereo is 8 bytes a frame; the device must be able to take everything the renderer has ahead.
        assertTrue(OutputBuffering.deviceBufferBytes(24_000, 16_416) >= 24_000 * 8)
        // A platform minimum larger than the ring still wins.
        assertEquals(1_000_000, OutputBuffering.deviceBufferBytes(24_000, 1_000_000))
    }

    @Test fun deviceBufferStaysOnTheDeepBufferOutput() {
        // Under 100 ms the framework no longer places a plain track on the deep-buffer output.
        assertEquals(38_400, OutputBuffering.deviceBufferBytes(1_000, 0))
    }

    @Test fun restartFitsEveryPausedHeadWithoutLosingMoreThanOneBlockOfBuffer() {
        val ring = 24_000
        val block = 480
        val limit = OutputBuffering.maxStartFrames(ring)
        // The FOCUS pause left 23,616 frames available. Cover every other alignment as well.
        val paused = 114_085_824
        for (head in paused until paused + block) {
            val ready = (head + ring) / block * block
            assertTrue("head=$head limit=$limit ready=$ready", limit in (ring - block)..(ready - head))
        }
    }

    @Test fun retainedWindowCoversEverythingQueuedButNotHeard() {
        assertEquals(24_000 * 2, OutputBuffering.retainedFloats(24_000))
    }

    @Test fun aRestartedWriterDoesNotRecountTheTracksHistory() {
        val ledger = UnderrunLedger()
        assertEquals(14, ledger.observe(14))
        // A seek starts a new writer thread on the same AudioTrack, whose cumulative count is still 14.
        // (The soak read 14 then 28 here: the new writer counted the whole history again.)
        assertEquals(0, ledger.observe(14))
        assertEquals(14, ledger.total)
        assertEquals(1, ledger.observe(15))
        assertEquals(15, ledger.total)
        // A rebuilt AudioTrack counts from zero.
        ledger.newDevice()
        assertEquals(2, ledger.observe(2))
        assertEquals(17, ledger.total)
    }
}
