package com.music.bitchord.playback

import android.media.AudioDeviceInfo
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.djmix.EngineMixReceipt
import com.music.bitchord.playback.djmix.lastMixHeardFrom
import com.music.bitchord.playback.smart.AutomixStatus
import com.music.bitchord.playback.smart.LastMixFeed
import com.music.bitchord.playback.smart.LastMixHeard
import com.music.bitchord.playback.smart.automixStatusLine
import com.music.bitchord.playback.smart.lastMixHeardAccessible
import com.music.bitchord.playback.smart.lastMixHeardLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MixRouteAndLastMixTest {
    @Test
    fun bluetoothCeilingSplitsByCodecAndOtherRoutesStayAtMinusOne() {
        val bluetooth = listOf("A2DP", "LE Audio")
        for (profile in bluetooth) {
            val codec = if (profile == "LE Audio") "LC3" else "LDAC"
            assertEquals(
                profile,
                -1.5f,
                AudioOutputStatus.mixLimiterCeilingDb(
                    AudioOutputStatus.Snapshot(
                        routeKind = AudioRouting.Kind.BLUETOOTH,
                        bluetoothProfile = profile,
                        bluetoothTelemetry = com.music.bitchord.playback.audio.bluetooth.BluetoothTelemetry(
                            codecName = codec,
                            isAuthoritative = true,
                        ),
                    ),
                ),
                0f,
            )
        }
        for (type in listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
        )) {
            val codec = if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) "LDAC" else "LC3"
            assertEquals(
                "type $type",
                -1.5f,
                AudioOutputStatus.mixLimiterCeilingDb(
                    AudioOutputStatus.Snapshot(
                        routeKind = AudioRouting.Kind.BLUETOOTH,
                        bluetoothProfile = "LE Audio",
                        bluetoothDeviceType = type,
                        bluetoothTelemetry = com.music.bitchord.playback.audio.bluetooth.BluetoothTelemetry(
                            codecName = codec,
                            isAuthoritative = true,
                        ),
                    ),
                ),
                0f,
            )
        }
        for (codec in listOf("AAC", "SBC", "Unknown")) {
            assertEquals(
                codec,
                -2.0f,
                AudioOutputStatus.mixLimiterCeilingDb(
                    AudioOutputStatus.Snapshot(
                        routeKind = AudioRouting.Kind.BLUETOOTH,
                        bluetoothProfile = "A2DP",
                        bluetoothDeviceType = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                        bluetoothTelemetry = com.music.bitchord.playback.audio.bluetooth.BluetoothTelemetry(
                            codecName = codec,
                            isAuthoritative = true,
                        ),
                    ),
                ),
                0f,
            )
        }
        val defaultCeiling = listOf(
            AudioOutputStatus.Snapshot(),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.BLUETOOTH),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.BLUETOOTH, bluetoothProfile = "Hearing Aid"),
            AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.BLUETOOTH,
                bluetoothProfile = "LE Audio",
                bluetoothDeviceType = AudioDeviceInfo.TYPE_BLE_BROADCAST,
            ),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.PHONE, bluetoothProfile = "A2DP"),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.WIRED),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.USB),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.HDMI),
        )
        for (snapshot in defaultCeiling) {
            assertEquals(-1.0f, AudioOutputStatus.mixLimiterCeilingDb(snapshot), 0f)
        }
        AudioOutputStatus.reset()
        assertEquals(-1.0f, AudioOutputStatus.mixLimiterCeilingDb(), 0f)
    }

    @Test
    fun lastMixUsesHeardReceiptMoveDurationAndOnlyKnownMismatchReason() {
        val plan = plan()
        val done = EngineMixReceipt(
            planId = plan.planId,
            generation = plan.generation,
            outcome = "DONE",
            safetyNet = false,
            originFrame = 4_800_000L,
            firstInFrame = 4_800_480L,
            takeoverFrame = 5_184_000L,
            handoverFrame = 5_568_480L,
            plannedOverlapMs = 16_000L,
        )
        val heard = lastMixHeardFrom(plan, done)
        assertEquals("Bass Swap · LR4 EQ", heard.moveHeard)
        assertEquals(16_000L, heard.durationMs)
        assertNull(heard.mismatchReason)
        assertEquals("Bass Swap · LR4 EQ · 16.0 s", lastMixHeardLine(heard))

        val fallback = EngineMixReceipt(
            planId = plan.planId,
            generation = plan.generation,
            outcome = "FALLBACK",
            safetyNet = true,
            originFrame = 9_600_000L,
            firstInFrame = 9_600_000L,
            takeoverFrame = 9_792_000L,
            handoverFrame = 9_936_000L,
            plannedOverlapMs = 8_000L,
        )
        val fellBack = lastMixHeardFrom(plan.copy(overlapDurationMs = 8_000L), fallback)
        assertEquals("Safety-net crossfade", fellBack.moveHeard)
        assertEquals(7_000L, fellBack.durationMs)
        assertEquals("Planned mix fell back to a crossfade", fellBack.mismatchReason)
        assertEquals(
            "Safety-net crossfade · 7.0 s · Planned mix fell back to a crossfade",
            lastMixHeardLine(fellBack),
        )

        val unmeasured = lastMixHeardFrom(plan, done.copy(firstInFrame = -1L, handoverFrame = -1L))
        assertNull(unmeasured.durationMs)
        assertEquals("Bass Swap · LR4 EQ · duration not measured", lastMixHeardLine(unmeasured))

        val shorterWithoutReason = lastMixHeardFrom(
            plan,
            done.copy(handoverFrame = 5_520_480L, actualHeardOverlapMs = 15_000L),
        )
        assertEquals(15_000L, shorterWithoutReason.durationMs)
        assertNull(shorterWithoutReason.mismatchReason)
    }

    @Test
    fun lastMixCopyAndFeedKeepMoveDurationAndPlainReasonTogether() {
        val heard = LastMixHeard("plan-1", 3L, "Drop Swap", 16_000L, 16_000L)
        assertEquals("Drop Swap · 16.0 s", lastMixHeardLine(heard))
        assertEquals("Last mix: Drop Swap, heard for 16.0 s.", lastMixHeardAccessible(heard))
        val mismatch = heard.copy(
            durationMs = 7_000L,
            plannedDurationMs = 16_000L,
            mismatchReason = "Planned mix fell back to a crossfade",
        )
        assertEquals("Drop Swap · 7.0 s · Planned mix fell back to a crossfade", lastMixHeardLine(mismatch))
        assertEquals(
            "Last mix: Drop Swap, heard for 7.0 s. Planned mix fell back to a crossfade.",
            lastMixHeardAccessible(mismatch),
        )
        LastMixFeed.publish(heard)
        assertEquals(heard, LastMixFeed.state.value)
        LastMixFeed.reset()
        assertNull(LastMixFeed.state.value)
    }

    @Test
    fun statusLineKeepsPlainReasonWhenNoMoveExists() {
        val noMix = AutomixStatus(
            headline = "No mix · phone is hot",
            detail = "This song: 120 BPM, model grid 0.90. Next: 124 BPM, model grid 0.90.",
            style = "wait",
            progress = -1f,
            reason = "Phone is too hot",
        )
        assertEquals("Phone is too hot", automixStatusLine(noMix))
        val plain = AutomixStatus(
            headline = "Plain playback",
            detail = "Continuous AutoMix inactive on this track",
            style = "plain",
            progress = 0f,
            state = "idle",
        )
        assertEquals("", automixStatusLine(plain))
        val planned = AutomixStatus(
            headline = "Mix in 0:18 · 8 bars · Drop Swap",
            detail = "",
            style = "mix",
            progress = 0.2f,
            rung = "Drop Swap",
            overlapBars = 8,
            actualDeckOverlapMs = 16_000L,
            audibleOverlapSec = 16.0,
            audibleOverlapBars = 8.0,
        )
        assertEquals("Drop Swap, both songs together for about 8 bars", automixStatusLine(planned))
        // Without audible evidence no planned length is borrowed for the heard claim.
        assertEquals("Drop Swap", automixStatusLine(planned.copy(audibleOverlapSec = null, audibleOverlapBars = null)))
    }

    private fun plan() = TransitionPlanV1(
        planId = "plan-1",
        generation = 3L,
        outTrackId = "a",
        inTrackId = "b",
        djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 120_000L,
        frozenEntryMs = 0L,
        swapDownbeatMs = 128_000L,
        overlapDurationMs = 16_000L,
        barDurationMs = 2_000L,
        recipeId = "S2",
        recipeName = "Bass Swap",
    )
}
