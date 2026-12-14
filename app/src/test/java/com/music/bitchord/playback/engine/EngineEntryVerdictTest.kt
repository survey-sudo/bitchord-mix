package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The engine is the default AutoMix player in every build type, so each way it can decline must leave
 * playback on ExoPlayer and say why. These pin the ones that fall back to the legacy path.
 */
class EngineEntryVerdictTest {
    private fun ready() = EngineEntryState(
        flagOn = true, killSwitch = false, automixOn = true, speedUnity = true, skipSilenceOff = true,
        breakerOpen = false, bitPerfectOff = true, engineActive = false, refusedEarlier = false,
        targetMediaId = "a", currentMediaId = "a", controllerReady = true, legacyPhase = null,
        versionSwapActive = false, speakersActive = false,
    )

    @Test fun anOrdinaryBoundaryIsAllowed() {
        assertNull(engineEntryVerdict(ready()).reason)
    }

    @Test fun everyDeclineNamesItsReasonAndOnlyTransientOnesRetry() {
        val declines = listOf(
            ready().copy(flagOn = false) to "flag_off",
            ready().copy(killSwitch = true) to "kill_switch",
            ready().copy(automixOn = false) to "automix_off",
            ready().copy(bitPerfectOff = false) to "bit_perfect",
            ready().copy(speedUnity = false) to "playback_speed",
            ready().copy(skipSilenceOff = false) to "skip_silence",
            ready().copy(breakerOpen = true) to "engine_faulted",
            ready().copy(engineActive = true) to "engine_active",
            ready().copy(refusedEarlier = true) to "tape_refused_earlier",
            ready().copy(speakersActive = true) to "speakers_active",
        )
        for ((state, reason) in declines) {
            val verdict = engineEntryVerdict(state)
            assertEquals(reason, verdict.reason)
            assertEquals("$reason must not retry", false, verdict.transient)
        }
        val transient = listOf(
            ready().copy(controllerReady = false) to "no_crossfade_controller",
            ready().copy(legacyPhase = "FADING") to "legacy_transition(FADING)",
            ready().copy(versionSwapActive = true) to "version_swap",
        )
        for ((state, reason) in transient) {
            val verdict = engineEntryVerdict(state)
            assertEquals(reason, verdict.reason)
            assertTrue("$reason may clear within moments", verdict.transient)
        }
    }

    @Test fun anItemThatMovedOnIsNeverEntered() {
        val verdict = engineEntryVerdict(ready().copy(currentMediaId = "b"))
        assertEquals("item_changed(now=b)", verdict.reason)
    }

    @Test fun theKillSwitchBeatsEveryOtherReasonThatWouldAlsoApply() {
        // A killed engine must read as killed in telemetry even while a legacy phase is winding down.
        val verdict = engineEntryVerdict(ready().copy(killSwitch = true, legacyPhase = "FADING", controllerReady = false))
        assertEquals("kill_switch", verdict.reason)
    }
}
