package com.music.bitchord.playback.djmix

import com.music.bitchord.playback.djmix.MixLanding.Step
import org.junit.Assert.assertEquals
import org.junit.Test

class MixLandingTest {
    private val landing = MixLanding("a", "b", startedMs = 10_000L)

    @Test fun holdsWhileTheScreenStillShowsTheOutgoingTrack() {
        assertEquals(Step.HOLD, landing.next("b", "a", shownSinceMs = 0L, nowMs = 10_000L))
        assertEquals(Step.HOLD, landing.next("b", "a", shownSinceMs = 0L, nowMs = 10_400L))
    }

    @Test fun letsGoShortlyAfterTheScreenChanges() {
        assertEquals(Step.HOLD, landing.next("b", "b", shownSinceMs = 10_200L, nowMs = 10_220L))
        assertEquals(Step.COMPLETE, landing.next("b", "b", shownSinceMs = 10_200L, nowMs = 10_300L))
    }

    @Test fun givesUpWhenNoScreenReports() {
        assertEquals(Step.COMPLETE, landing.next("b", "a", shownSinceMs = 0L, nowMs = 11_500L))
    }

    @Test fun onlyAReturnToTheOutgoingTrackCancels() {
        // Landed a poll before the player names B: not a return.
        assertEquals(Step.HOLD, landing.next("a", "a", shownSinceMs = 0L, nowMs = 10_000L))
        assertEquals(Step.HOLD, landing.next("b", "a", shownSinceMs = 0L, nowMs = 10_030L))
        assertEquals(Step.CANCEL, landing.next("a", "a", shownSinceMs = 0L, nowMs = 10_060L))
    }

    @Test fun theSameSongTwiceIsNeverAReturn() {
        val again = MixLanding("a", "a", startedMs = 0L)
        assertEquals(Step.HOLD, again.next("a", "a", shownSinceMs = 0L, nowMs = 0L))
        assertEquals(Step.COMPLETE, again.next("a", "a", shownSinceMs = 0L, nowMs = 1_500L))
    }

    @Test fun absenceOrAnUnrelatedScreenCannotAcknowledgeB() {
        assertEquals(Step.HOLD, landing.next("b", null, 0L, 10_100L))
        assertEquals(Step.HOLD, landing.next("b", "c", 0L, 10_200L))
        assertEquals(Step.HOLD, landing.next("c", "b", 0L, 10_300L))
        assertEquals(Step.COMPLETE, landing.next("c", "c", 10_350L, 10_450L))
    }
}
