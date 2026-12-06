package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.RefusalReason
import org.junit.Assert.assertEquals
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

    @Test fun aDeterministicPlannerRefusalIsNeverRetried() {
        // 63 of 63 retries after CHOREOGRAPHY_UNAVAILABLE failed again on the owner's phone.
        assertFalse(isRetryableRefusal(RefusalReason.CHOREOGRAPHY_UNAVAILABLE))
        assertFalse(isRetryableRefusal(RefusalReason.TRACK_TOO_SHORT))
        assertFalse(isRetryableRefusal(RefusalReason.NO_ELIGIBLE_BOUNDARY))
        assertTrue(isRetryableRefusal(RefusalReason.WAITING_ON_ANALYSIS))
        assertTrue(isRetryableRefusal(RefusalReason.RENDERER_UNAVAILABLE))
        assertFalse(shouldRetryFailedPair(true, true, true, 1, 8_000L, 120_000L, retryable = false))
    }

    @Test fun theWatchdogDeadlineIsPairScopedAndAlwaysEndsBeforeTheSong() {
        val duration = 200_000L
        val twoBars = 4_000L
        // No plan for this pair: only the end-of-song deadline (the guarantee) applies.
        assertEquals(duration - 4_500L, hardWatchdogTriggerPosMs(duration, twoBars, null))
        // A plan for this pair moves the deadline earlier by two bars.
        assertEquals(150_000L - twoBars, hardWatchdogTriggerPosMs(duration, twoBars, 150_000L))
        // A plan beyond the song end is not a plan.
        assertEquals(duration - 4_500L, hardWatchdogTriggerPosMs(duration, twoBars, 250_000L))
        // For any plan the trigger never falls after the end-of-song deadline.
        for (plan in listOf(null, 1L, 90_000L, 199_999L, 400_000L)) {
            assertTrue(hardWatchdogTriggerPosMs(duration, twoBars, plan) <= duration - 4_500L)
        }
    }
}
