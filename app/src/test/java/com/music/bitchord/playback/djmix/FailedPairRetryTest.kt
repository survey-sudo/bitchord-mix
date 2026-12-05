package com.music.bitchord.playback.djmix

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * vc111: a terminal mix failure used to leave the pair without any further attempt for
 * the rest of the song, so an analysis that was still landing (or a transient decode /
 * probe failure) permanently removed every mix on that pair. A failure must be retryable,
 * bounded, and only while the pair is still current.
 */
class FailedPairRetryTest {
    private fun due(
        attempts: Int = 1,
        sinceMs: Long = 8_000L,
        samePair: Boolean = true,
        failed: Boolean = true,
        native: Boolean = true,
    ) = shouldRetryFailedPair(samePair, failed, native, attempts, sinceMs)

    @Test fun aFailureIsRetriedOnceTheCooldownElapses() {
        assertFalse("must not retry immediately", due(sinceMs = 0L))
        assertFalse("must not retry inside the cooldown", due(sinceMs = 7_999L))
        assertTrue("must retry after the cooldown", due(sinceMs = 8_000L))
    }

    @Test fun retriesAreBoundedSoAnImpossiblePairCannotSpin() {
        assertTrue(due(attempts = 5))
        assertFalse("six attempts is the cap", due(attempts = 6))
    }

    @Test fun onlyACurrentFailedPairWithANativeRendererIsRetried() {
        assertFalse("another pair owns the failure", due(samePair = false))
        assertFalse("nothing failed", due(failed = false))
        assertFalse("classic path owns this case", due(native = false))
    }
}
