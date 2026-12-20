package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The listener seeks the playing song back to 0:00 just as the native HANDOVER into the next one lands. The
 * handover describes the position the seek is leaving: acted on, the player crosses to B under the seek. These
 * pin the two decisions the poll makes, with no timing in them.
 */
class EngineSeekGuardTest {
    /** A native HANDOVER noted at engine frame 96_000 (event 5, [frame], generation). */
    private val handover = longArrayOf(5L, 96_000L, 7L)

    @Test fun aHandoverThatLandsDuringAnInPlaceSeekIsDropped() {
        for (name in listOf("HANDOVER", "GAPLESS_BOUNDARY", "QUEUE_ENDED", "SCRIPT_COMMITTED", "SCRIPT_STARTED", "FALLBACK_STARTED")) {
            assertTrue("$name while seeking", outdatedBySeek(name, inPlaceSeeking = true, seekStale = false))
            assertTrue("$name just after a seek", outdatedBySeek(name, inPlaceSeeking = false, seekStale = true))
            assertFalse("$name with no seek", outdatedBySeek(name, inPlaceSeeking = false, seekStale = false))
        }
    }

    @Test fun receiptsOfAnArmedMixSurviveASeek() {
        for (name in listOf("SCRIPT_ARMED", "SWAP_REFUSED", "FALLBACK_ARMED", "FALLBACK_REFUSED", "SCRIPT_TIMELINE")) {
            assertFalse(name, outdatedBySeek(name, inPlaceSeeking = true, seekStale = true))
        }
    }

    @Test fun theBoundaryIsNeverCrossedWhileASeekMovesTheEngine() {
        assertTrue(crossDue(handover, heard = 96_000L, inPlaceSeeking = false, seekStale = false))
        assertTrue(crossDue(handover, heard = 120_000L, inPlaceSeeking = false, seekStale = false))
        assertFalse("not yet heard", crossDue(handover, heard = 95_999L, inPlaceSeeking = false, seekStale = false))
        assertFalse("seek in flight", crossDue(handover, heard = 120_000L, inPlaceSeeking = true, seekStale = false))
        assertFalse("seek just landed", crossDue(handover, heard = 120_000L, inPlaceSeeking = false, seekStale = true))
        assertFalse("nothing noted", crossDue(null, heard = 120_000L, inPlaceSeeking = false, seekStale = false))
        assertEquals(5L, handover[0])
    }
}
