package com.music.bitchord.playback

import android.media.AudioDeviceInfo
import com.music.bitchord.playback.audio.bluetooth.BluetoothTelemetry
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioOutputStatusTest {
    private fun bt(
        codecName: String?,
        profile: String = "A2DP",
        deviceType: Int? = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    ) = AudioOutputStatus.Snapshot(
        routeKind = AudioRouting.Kind.BLUETOOTH,
        bluetoothProfile = profile,
        bluetoothDeviceType = deviceType,
        bluetoothTelemetry = codecName?.let { BluetoothTelemetry(codecName = it, isAuthoritative = true) },
    )

    @Test
    fun legacyBluetoothCodecsUseMinusTwoDbtp() {
        for (codec in listOf("SBC", "AAC", "sbc", "aac")) {
            assertEquals(
                "codec $codec",
                -2.0f,
                AudioOutputStatus.mixLimiterCeilingDb(bt(codec)),
                0f,
            )
        }
    }

    @Test
    fun highBitrateBluetoothCodecsUseMinusOnePointFiveDbtp() {
        for (codec in listOf("LDAC", "LC3", "aptX HD", "aptX Lossless", "ldac", "aptx_hd")) {
            assertEquals(
                "codec $codec",
                -1.5f,
                AudioOutputStatus.mixLimiterCeilingDb(bt(codec)),
                0f,
            )
        }
    }

    @Test
    fun unknownBluetoothCodecFallsBackToMinusTwoDbtp() {
        val unknownSnapshots = listOf(
            bt("Unknown"),
            bt("System Managed"),
            bt(""),
            bt(null),
            AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.BLUETOOTH,
                bluetoothProfile = "A2DP",
                bluetoothDeviceType = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            ),
            bt("Vendor Codec (9)"),
            bt("aptX"),
        )
        for (snapshot in unknownSnapshots) {
            assertEquals(-2.0f, AudioOutputStatus.mixLimiterCeilingDb(snapshot), 0f)
        }
    }

    @Test
    fun leAudioWithoutTelemetryUsesLc3Ceiling() {
        val snapshots = listOf(
            AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.BLUETOOTH,
                bluetoothProfile = "LE Audio",
            ),
            AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.BLUETOOTH,
                bluetoothDeviceType = AudioDeviceInfo.TYPE_BLE_HEADSET,
            ),
            AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.BLUETOOTH,
                bluetoothDeviceType = AudioDeviceInfo.TYPE_BLE_SPEAKER,
            ),
        )
        for (snapshot in snapshots) {
            assertEquals(-1.5f, AudioOutputStatus.mixLimiterCeilingDb(snapshot), 0f)
        }
    }

    @Test
    fun wiredSpeakerUsbAndOtherRoutesStayAtMinusOneDbtp() {
        val defaultSnapshots = listOf(
            AudioOutputStatus.Snapshot(),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.PHONE),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.WIRED),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.USB),
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.HDMI),
            AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.BLUETOOTH,
                bluetoothProfile = "Hearing Aid",
            ),
            AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.BLUETOOTH,
                bluetoothProfile = "LE Audio",
                bluetoothDeviceType = AudioDeviceInfo.TYPE_BLE_BROADCAST,
            ),
            AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.PHONE,
                bluetoothProfile = "A2DP",
                bluetoothTelemetry = BluetoothTelemetry(codecName = "AAC"),
            ),
            AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.WIRED,
                bluetoothTelemetry = BluetoothTelemetry(codecName = "SBC"),
            ),
        )
        for (snapshot in defaultSnapshots) {
            assertEquals(-1.0f, AudioOutputStatus.mixLimiterCeilingDb(snapshot), 0f)
        }
        AudioOutputStatus.reset()
        assertEquals(-1.0f, AudioOutputStatus.mixLimiterCeilingDb(), 0f)
    }
}
