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
        remainingMs: Long = 120_000L,
    ) = shouldRetryFailedPair(samePair, failed, native, attempts, sinceMs, remainingMs)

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

    @Test fun noRetryWhenAFreshPreparationCannotFinishBeforeTheSongEnds() {
        assertTrue(due(remainingMs = 60_000L))
        assertFalse("vc116 retried at 18 s and the song hard-cut", due(remainingMs = 59_999L))
        assertFalse(due(remainingMs = 18_000L))
    }

    @Test fun aPlanlessPreparationYieldsToTheClassicCrossfadeBeforeTheEnd() {
        assertFalse("still time to plan", shouldYieldPlanlessPrep(planless = true, remainingMs = 25_001L))
        assertTrue(shouldYieldPlanlessPrep(planless = true, remainingMs = 25_000L))
        assertFalse("a planned prep keeps its own commit handling", shouldYieldPlanlessPrep(planless = false, remainingMs = 5_000L))
    }
}
