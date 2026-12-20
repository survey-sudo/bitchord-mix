package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Every listener setting the engine cannot honour, against every state the engine can be in when it changes:
 * the entry verdict names it at a boundary, and mid-track it yields at once unless a mix is sounding, which
 * is never cut (a planned mix past its commit horizon, or a running safety-net fade: the one
 * [EnginePlayer.transitionCommitted]).
 */
class EngineSettingsYieldTableTest {
    private fun ready() = EngineEntryState(
        flagOn = true, killSwitch = false, automixOn = true, speedUnity = true, skipSilenceOff = true,
        breakerOpen = false, bitPerfectOff = true, karaokeOff = true, engineActive = false,
        targetMediaId = "a", currentMediaId = "a", controllerReady = true, legacyPhase = null,
        versionSwapActive = false, speakersActive = false,
    )

    /** A setting turned on: the entry state it changes, the refusal it makes, its name. */
    private class Setting(val reason: String, val state: EngineEntryState, val refusal: String?)

    private val settings = listOf(
        Setting("automix_off", ready().copy(automixOn = false),
            engineSettingsRefusal(automixOn = false, bitPerfectOff = true, speedUnity = true, skipSilenceOff = true, karaokeOff = true)),
        Setting("bit_perfect", ready().copy(bitPerfectOff = false),
            engineSettingsRefusal(automixOn = true, bitPerfectOff = false, speedUnity = true, skipSilenceOff = true, karaokeOff = true)),
        Setting("playback_speed", ready().copy(speedUnity = false),
            engineSettingsRefusal(automixOn = true, bitPerfectOff = true, speedUnity = false, skipSilenceOff = true, karaokeOff = true)),
        Setting("skip_silence", ready().copy(skipSilenceOff = false),
            engineSettingsRefusal(automixOn = true, bitPerfectOff = true, speedUnity = true, skipSilenceOff = false, karaokeOff = true)),
        Setting("karaoke", ready().copy(karaokeOff = false),
            engineSettingsRefusal(automixOn = true, bitPerfectOff = true, speedUnity = true, skipSilenceOff = true, karaokeOff = false)),
    )

    /** What [EnginePlayer.transitionCommitted] says in each state of the engine. */
    private val states = listOf("idle" to false, "armed" to false, "committed" to true, "fading" to true)

    @Test fun everySettingHasTheSameNameAtTheBoundaryAndMidTrack() {
        for (setting in settings) {
            assertEquals(setting.reason, setting.refusal)
            assertEquals(setting.reason, engineEntryVerdict(setting.state).reason)
            assertEquals("a setting is never transient", false, engineEntryVerdict(setting.state).transient)
        }
    }

    @Test fun everySettingYieldsAtOnceUnlessAMixIsSounding() {
        for (setting in settings) for ((state, sounding) in states) {
            val expected = if (sounding) SettingsYield.AT_BOUNDARY else SettingsYield.NOW
            assertEquals("${setting.reason} while $state", expected, engineSettingsYield(setting.refusal, sounding))
        }
    }

    @Test fun nothingYieldsWhenNoSettingIsInTheWay() {
        val none = engineSettingsRefusal(automixOn = true, bitPerfectOff = true, speedUnity = true, skipSilenceOff = true, karaokeOff = true)
        assertEquals(null, none)
        for ((state, sounding) in states) assertEquals(state, SettingsYield.STAY, engineSettingsYield(none, sounding))
        assertEquals(null, engineEntryVerdict(ready()).reason)
    }

    @Test fun severalSettingsReportTheFirstInTheFixedOrder() {
        val all = engineSettingsRefusal(automixOn = false, bitPerfectOff = false, speedUnity = false, skipSilenceOff = false, karaokeOff = false)
        assertEquals("automix_off", all)
        val rest = engineSettingsRefusal(automixOn = true, bitPerfectOff = true, speedUnity = true, skipSilenceOff = false, karaokeOff = false)
        assertEquals("skip_silence", rest)
        val onlyKaraoke = ready().copy(karaokeOff = false, speedUnity = true)
        assertEquals("karaoke", engineEntryVerdict(onlyKaraoke).reason)
        // An older caller that never heard of karaoke still compiles and is not refused for it.
        assertEquals(null, engineSettingsRefusal(automixOn = true, bitPerfectOff = true, speedUnity = true, skipSilenceOff = true))
    }
}
