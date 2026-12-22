package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression test for the M6 Wave-2 native-decode outage: the checked-in
 * `libffmpegJNI.so` predated the vc168 `nativeDecodeWholeTrackPcm16` export, and the
 * single process-wide `missingSymbols` latch turned that one stale symbol into a
 * total loss of every native AVIO decode (mono window, stereo region, dual-rate).
 * Availability must latch per entry point so siblings keep working.
 */
class NativeDecodeAvailabilityTest {

    @Test
    fun freshTrackerReportsEveryMethodAvailable() {
        val availability = NativeDecodeAvailability()
        assertFalse(availability.isMissing(NativeDecodeAvailability.MONO_WINDOW))
        assertFalse(availability.isMissing(NativeDecodeAvailability.STEREO_REGION))
        assertFalse(availability.isMissing(NativeDecodeAvailability.WHOLE_TRACK_DUAL_RATE))
        assertFalse(availability.isMissing(NativeDecodeAvailability.WHOLE_TRACK_PCM16))
        assertEquals(emptySet(), availability.missingKeys())
    }

    @Test
    fun markingOneMethodMissingLeavesSiblingsAvailable() {
        val availability = NativeDecodeAvailability()
        availability.markMissing(NativeDecodeAvailability.WHOLE_TRACK_PCM16)
        assertTrue(availability.isMissing(NativeDecodeAvailability.WHOLE_TRACK_PCM16))
        assertFalse(availability.isMissing(NativeDecodeAvailability.MONO_WINDOW))
        assertFalse(availability.isMissing(NativeDecodeAvailability.STEREO_REGION))
        assertFalse(availability.isMissing(NativeDecodeAvailability.WHOLE_TRACK_DUAL_RATE))
    }

    @Test
    fun markingIsIdempotentAndScoped() {
        val availability = NativeDecodeAvailability()
        availability.markMissing(NativeDecodeAvailability.STEREO_REGION)
        availability.markMissing(NativeDecodeAvailability.STEREO_REGION)
        assertEquals(setOf(NativeDecodeAvailability.STEREO_REGION), availability.missingKeys())
        val other = NativeDecodeAvailability()
        assertFalse(other.isMissing(NativeDecodeAvailability.STEREO_REGION))
    }
}
