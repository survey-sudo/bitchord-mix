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

    @Test fun anItemExoPlayerIsAudiblyPlayingIsNotTakenOver() {
        // Entry stops ExoPlayer and then waits for the tape: over audible playback it cuts the music and
        // leaves silence. Final for this boundary (retrying only finds the item further in), and it
        // reports where the music was so the log shows what entry would have cut.
        val verdict = engineEntryVerdict(ready().copy(itemAudibleMs = 4200))
        assertEquals("exo_audible(positionMs=4200)", verdict.reason)
        assertEquals(false, verdict.transient)
        // An item nobody is hearing yet (paused, buffering) is still taken over.
        assertNull(engineEntryVerdict(ready().copy(itemAudibleMs = null)).reason)
    }

    @Test fun theEntryVerdictAndTheMidTrackYieldReadTheSameSettings() {
        val automix = engineSettingsRefusal(automixOn = false, bitPerfectOff = true, speedUnity = true, skipSilenceOff = true)
        val speed = engineSettingsRefusal(automixOn = true, bitPerfectOff = true, speedUnity = false, skipSilenceOff = true)
        val silence = engineSettingsRefusal(automixOn = true, bitPerfectOff = true, speedUnity = true, skipSilenceOff = false)
        assertEquals(listOf("automix_off", "playback_speed", "skip_silence"), listOf(automix, speed, silence))
        assertEquals(automix, engineEntryVerdict(ready().copy(automixOn = false)).reason)
        assertEquals(speed, engineEntryVerdict(ready().copy(speedUnity = false)).reason)
        assertEquals(silence, engineEntryVerdict(ready().copy(skipSilenceOff = false)).reason)
        assertNull(engineSettingsRefusal(automixOn = true, bitPerfectOff = true, speedUnity = true, skipSilenceOff = true))
    }

    @Test fun aSettingChangeWithdrawsAnArmedMixAtOnceButNeverCutsOneThatIsPlaying() {
        assertEquals(SettingsYield.STAY, engineSettingsYield(refusal = null, transitionCommitted = false))
        assertEquals(SettingsYield.STAY, engineSettingsYield(refusal = null, transitionCommitted = true))
        assertEquals(SettingsYield.NOW, engineSettingsYield("automix_off", transitionCommitted = false))
        assertEquals(SettingsYield.AT_BOUNDARY, engineSettingsYield("playback_speed", transitionCommitted = true))
    }

    @Test fun theKillSwitchBeatsEveryOtherReasonThatWouldAlsoApply() {
        // A killed engine must read as killed in telemetry even while a legacy phase is winding down.
        val verdict = engineEntryVerdict(ready().copy(killSwitch = true, legacyPhase = "FADING", controllerReady = false))
        assertEquals("kill_switch", verdict.reason)
    }
}
