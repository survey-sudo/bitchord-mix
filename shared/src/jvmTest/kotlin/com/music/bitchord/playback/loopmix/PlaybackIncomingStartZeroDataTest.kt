package com.music.bitchord.playback.loopmix

import com.music.bitchord.playback.smart.LoopMix
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackIncomingStartZeroDataTest {
    private fun pick(start: Double, end: Double, bars: Int): LoopMix.Pick {
        val beatSec = (end - start) / (bars * 4)
        return LoopMix.Pick(start, end, bars, beatSec, 60.0 / beatSec, 0.0, LoopMix.Check.MASK)
    }

    @Test
    fun longMixCapsSilentStandbyRunBelowVendorZeroDataThreshold() {
        // 59 s held mix (m6-smoke shape) and 70 s unheld mix: neither may run the standby
        // AudioTrack silently long enough to trip Xiaomi's 60 s isLongTimeZeroData pause.
        val longUnheld = LoopMix.Plan(
            out = pick(120.0, 128.0, 4),
            inn = pick(40.0, 48.0, 4),
            fold = 1.0,
            enterBars = 8,
            rampBars = 20,
            exitBars = 8,
            totalBars = 36,
            outLoops = true,
            inLoops = true,
            incomingHoldSec = 0.0,
        )
        val clock = LoopMix.Clock(longUnheld)
        assertTrue(clock.elementAt > 60.0, "fixture must exceed 60 s, got ${clock.elementAt}")

        val handover = clock.elementTrackTime
        val (inStartAt, inStartTrack) = PlaybackIncomingStart.incomingStartFor(clock, handover)
        val silentRunSec = clock.elementAt - inStartAt

        assertTrue(
            silentRunSec <= PlaybackIncomingStart.MAX_SILENT_RUN_SECONDS + 1e-9,
            "silent standby run $silentRunSec s must stay <= ${PlaybackIncomingStart.MAX_SILENT_RUN_SECONDS} s",
        )
        assertTrue(
            silentRunSec + PlaybackIncomingStart.INCOMING_PREPARE_LEAD_SECONDS < 60.0,
            "prepare lead + silent run must stay strictly below the 60 s vendor zero-data timeout",
        )
        assertEquals(handover, inStartTrack + silentRunSec, 1e-9, "rate-1 join coordinate preserved")
    }

    @Test
    fun deferredStandbyPrepareAvoidsIdleAudioTrackBeforeStartLead() {
        // m6-smoke armed 29.4 s before inStartAt; standby prepare() must stay deferred until lead window.
        assertFalse(PlaybackIncomingStart.shouldPrepareIncoming(29.4))
        assertFalse(PlaybackIncomingStart.shouldPrepareIncoming(PlaybackIncomingStart.INCOMING_PREPARE_LEAD_SECONDS + 0.1))
        assertTrue(PlaybackIncomingStart.shouldPrepareIncoming(PlaybackIncomingStart.INCOMING_PREPARE_LEAD_SECONDS))
        assertTrue(PlaybackIncomingStart.shouldPrepareIncoming(0.5))
        assertTrue(PlaybackIncomingStart.shouldPrepareIncoming(-2.0))
        assertTrue(PlaybackIncomingStart.shouldPrepareIncoming(Double.NaN))
    }

    @Test
    fun normalShortMixKeepsOriginalStartupLead() {
        val normal = LoopMix.Plan(
            out = pick(120.0, 128.0, 4),
            inn = pick(10.0, 18.0, 4),
            fold = 1.0,
            enterBars = 2,
            rampBars = 4,
            exitBars = 2,
            totalBars = 8,
            outLoops = false,
            inLoops = false,
            incomingHoldSec = 0.0,
        )
        val clock = LoopMix.Clock(normal)
        val (inStartAt, inStartTrack) = PlaybackIncomingStart.incomingStartFor(clock)
        assertEquals(PlaybackIncomingStart.STARTUP_LEAD, inStartAt, 1e-9)
        assertEquals(clock.elementTrackTime - (clock.elementAt - inStartAt), inStartTrack, 1e-9)
    }
}
