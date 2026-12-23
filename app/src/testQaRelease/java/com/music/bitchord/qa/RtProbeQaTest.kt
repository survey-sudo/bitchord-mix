package com.music.bitchord.qa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure gate/parsing logic of [RtProbeQa]; runs via :app:testQaReleaseUnitTest. */
class RtProbeQaTest {

    @Test fun legDefaultsToMatched() {
        assertEquals(2, RtProbeQa.parseLeg(null))
        assertEquals(2, RtProbeQa.parseLeg(""))
        assertEquals(2, RtProbeQa.parseLeg("2"))
        assertEquals(2, RtProbeQa.parseLeg(" Matched "))
    }

    @Test fun legAliases() {
        assertEquals(1, RtProbeQa.parseLeg("1"))
        assertEquals(1, RtProbeQa.parseLeg("aaudio"))
        assertEquals(1, RtProbeQa.parseLeg("AAUDIO-ONLY"))
        assertEquals(3, RtProbeQa.parseLeg("3"))
        assertEquals(3, RtProbeQa.parseLeg("pinned"))
        assertEquals(4, RtProbeQa.parseLeg("4"))
        assertEquals(4, RtProbeQa.parseLeg("fifo"))
    }

    @Test fun unknownLegIsRefused() {
        assertNull(RtProbeQa.parseLeg("0"))
        assertNull(RtProbeQa.parseLeg("5"))
        assertNull(RtProbeQa.parseLeg("exclusive"))
        assertNull(RtProbeQa.parseLeg("2; rm -rf"))
    }

    @Test fun durationClampsToHardCap() {
        assertEquals(60, RtProbeQa.clampDurationSec(0))
        assertEquals(60, RtProbeQa.clampDurationSec(-5))
        assertEquals(1, RtProbeQa.clampDurationSec(1))
        assertEquals(45, RtProbeQa.clampDurationSec(45))
        assertEquals(300, RtProbeQa.clampDurationSec(300))
        assertEquals(300, RtProbeQa.clampDurationSec(301))
        assertEquals(300, RtProbeQa.clampDurationSec(Int.MAX_VALUE))
    }

    @Test fun onlyConfirmedSpeakerRouteIsAllowed() {
        assertTrue(RtProbeQa.routeAllowed("speaker", true))
        assertFalse(RtProbeQa.routeAllowed("speaker", false))
        assertFalse(RtProbeQa.routeAllowed("wired", true))
        assertFalse(RtProbeQa.routeAllowed("bt_ldac", true))
        assertFalse(RtProbeQa.routeAllowed("bt_aac", true))
        assertFalse(RtProbeQa.routeAllowed("other", true))
    }
}
