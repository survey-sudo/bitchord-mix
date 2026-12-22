package com.music.bitchord.djmix.core.learning

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §4.2 burst rule: ≥3 skips within 10 s discounts the negative reward to 0.0. */
class RapidBrowseFilterTest {

    @Test fun firstTwoSkipsTeachThirdIsSuppressed() {
        val filter = RapidBrowseFilter()
        assertFalse(filter.recordSkip(0L))
        assertFalse(filter.recordSkip(3_000L))
        assertTrue(filter.recordSkip(6_000L))
    }

    @Test fun windowSlidesPastTenSeconds() {
        val filter = RapidBrowseFilter()
        assertFalse(filter.recordSkip(0L))
        assertFalse(filter.recordSkip(3_000L))
        assertTrue(filter.recordSkip(6_000L))
        // 16_001 − 6_000 > 10_000: every recorded skip has left the window.
        assertFalse(filter.recordSkip(16_001L))
    }

    @Test fun skipExactlyAtWindowEdgeStillCounts() {
        val filter = RapidBrowseFilter()
        assertFalse(filter.recordSkip(0L))
        assertFalse(filter.recordSkip(10_000L)) // diff == window: still inside
        assertTrue(filter.recordSkip(10_000L))
    }

    @Test fun seekPeekIsSuppressedDuringBurstWithoutRecording() {
        val filter = RapidBrowseFilter()
        assertFalse(filter.recordSkip(0L))
        assertFalse(filter.recordSkip(1_000L))
        assertFalse(filter.isSuppressed(1_500L)) // only two skips: seeks still teach
        assertTrue(filter.recordSkip(2_000L))
        assertTrue(filter.isSuppressed(2_500L))
        assertTrue(filter.isSuppressed(2_600L)) // peeks did not add timestamps
        assertFalse(filter.isSuppressed(12_001L)) // window slid past the burst
    }

    @Test fun resetClearsBurstMemory() {
        val filter = RapidBrowseFilter()
        assertFalse(filter.recordSkip(0L))
        assertFalse(filter.recordSkip(1_000L))
        assertTrue(filter.recordSkip(2_000L))
        filter.reset()
        assertFalse(filter.isSuppressed(2_000L))
        assertFalse(filter.recordSkip(2_000L))
    }

    @Test fun pureBurstCheckMatchesRecordedSemantics() {
        val times = listOf(0L, 1_000L, 2_000L)
        assertTrue(RapidBrowseFilter.isBurstAt(times, atMs = 2_000L))
        assertFalse(RapidBrowseFilter.isBurstAt(times, atMs = 12_001L))
        assertFalse(RapidBrowseFilter.isBurstAt(listOf(5_000L, 6_000L, 7_000L), atMs = 2_000L))
        assertEquals(10_000L, RapidBrowseFilter.WINDOW_MS)
        assertEquals(3, RapidBrowseFilter.SKIP_COUNT)
    }
}
