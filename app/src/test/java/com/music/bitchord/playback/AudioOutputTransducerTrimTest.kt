package com.music.bitchord.playback

import com.music.bitchord.playback.audio.bluetooth.BluetoothTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioOutputTransducerTrimTest {
    private fun phoneTrim() = AudioOutputStatus.mixTransducerTrim(
        AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.PHONE, routeConfirmed = true),
    )

    private fun btTrim(codecName: String?) = AudioOutputStatus.mixTransducerTrim(
        AudioOutputStatus.Snapshot(
            routeKind = AudioRouting.Kind.BLUETOOTH,
            routeConfirmed = true,
            bluetoothProfile = "A2DP",
            bluetoothDeviceType = android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            bluetoothTelemetry = codecName?.let { BluetoothTelemetry(codecName = it, isAuthoritative = true) },
        ),
    )

    @Test
    fun confirmedPhoneGets240HzBassSwapAnd160HzHighPass() {
        val trim = phoneTrim()
        assertEquals(AudioOutputStatus.PHONE_BASS_SWAP_HZ, trim.bassSwapHz, 0f)
        assertEquals(AudioOutputStatus.PHONE_HIGH_PASS_HZ, trim.highPassHz, 0f)
        // Batch 10C speaker trims.
        assertTrue(trim.monoBass)
        assertEquals(1.5f, trim.vocalPresenceDb, 0f)
        assertEquals(AudioOutputStatus.PHONE_VOCAL_PRESENCE_DB, trim.vocalPresenceDb, 0f)
        assertEquals(-1.5f, trim.midOverlapDipDb, 0f)
        assertEquals(AudioOutputStatus.PHONE_MID_OVERLAP_DIP_DB, trim.midOverlapDipDb, 0f)
        assertEquals(0f, trim.highShelfDb, 0f)
        assertEquals(AudioOutputStatus.FLANGER_FEEDBACK_CAP_DEFAULT, trim.flangerFeedbackCap, 0f)
    }

    @Test
    fun legacyBluetoothGetsShelfAndFlangerCap() {
        for (codec in listOf("AAC", "SBC", "aac", "sbc", null)) {
            val trim = btTrim(codec)
            assertEquals("codec $codec", AudioOutputStatus.DEFAULT_BASS_SWAP_HZ, trim.bassSwapHz, 0f)
            assertEquals("codec $codec", 0f, trim.highPassHz, 0f)
            assertFalse("codec $codec", trim.monoBass)
            assertEquals("codec $codec", 0f, trim.vocalPresenceDb, 0f)
            assertEquals("codec $codec", 0f, trim.midOverlapDipDb, 0f)
            assertEquals("codec $codec", -1.5f, trim.highShelfDb, 0f)
            assertEquals(
                "codec $codec",
                AudioOutputStatus.BLUETOOTH_LEGACY_HIGH_SHELF_DB,
                trim.highShelfDb,
                0f,
            )
            assertEquals(
                "codec $codec",
                AudioOutputStatus.FLANGER_FEEDBACK_CAP_LEGACY_BLUETOOTH,
                trim.flangerFeedbackCap,
                0f,
            )
            assertEquals(0.65f, trim.flangerFeedbackCap, 0f)
        }
    }

    @Test
    fun highBitrateBluetoothKeepsFullFlangerAndNoShelf() {
        for (codec in listOf("LDAC", "LC3", "aptX HD", "aptX Lossless")) {
            val trim = btTrim(codec)
            assertEquals("codec $codec", 0f, trim.highShelfDb, 0f)
            assertEquals("codec $codec", 0.72f, trim.flangerFeedbackCap, 0f)
            assertEquals("codec $codec", AudioOutputStatus.TransducerTrim(), trim)
        }
    }

    @Test
    fun nonPhoneRoutesKeepLegacyBassSwapAndNoHighPass() {
        for (kind in listOf(
            AudioRouting.Kind.WIRED,
            AudioRouting.Kind.USB,
            AudioRouting.Kind.HDMI,
            AudioRouting.Kind.OTHER,
        )) {
            val trim = AudioOutputStatus.mixTransducerTrim(
                AudioOutputStatus.Snapshot(routeKind = kind, routeConfirmed = true),
            )
            assertEquals(AudioOutputStatus.DEFAULT_BASS_SWAP_HZ, trim.bassSwapHz, 0f)
            assertEquals(0f, trim.highPassHz, 0f)
            assertEquals(AudioOutputStatus.TransducerTrim(), trim)
        }
    }

    @Test
    fun unconfirmedOrDefaultSnapshotStaysBitExactBypass() {
        assertEquals(150f, AudioOutputStatus.DEFAULT_BASS_SWAP_HZ, 0f)
        assertEquals(240f, AudioOutputStatus.PHONE_BASS_SWAP_HZ, 0f)
        assertEquals(160f, AudioOutputStatus.PHONE_HIGH_PASS_HZ, 0f)
        val defaults = AudioOutputStatus.TransducerTrim()
        assertEquals(150f, defaults.bassSwapHz, 0f)
        assertEquals(0f, defaults.highPassHz, 0f)
        assertFalse(defaults.monoBass)
        assertEquals(0f, defaults.vocalPresenceDb, 0f)
        assertEquals(0f, defaults.midOverlapDipDb, 0f)
        assertEquals(0f, defaults.highShelfDb, 0f)
        assertEquals(0.72f, defaults.flangerFeedbackCap, 0f)
        // Before AudioManager publishes a real route, unknown/offline snapshots stay untrimmed.
        val defaultTrim = AudioOutputStatus.mixTransducerTrim(AudioOutputStatus.Snapshot())
        assertEquals(AudioOutputStatus.TransducerTrim(), defaultTrim)

        // An OutputNegotiationResult with PHONE but isBuiltInSpeaker=false (unknown/null device) stays untrimmed.
        val original = AudioOutputStatus.current.value
        try {
            val unknownPhone = com.music.bitchord.playback.audio.OutputNegotiator.negotiate(
                source = com.music.bitchord.playback.audio.SourceDescriptor("PCM_16", 48_000, 2, 16),
                decoderName = null,
                sampleRateHz = 48_000,
                channelCount = 2,
                routeKind = AudioRouting.Kind.PHONE,
                deviceName = "System default",
                advertisedEncodings = emptyList(),
                advertisedSampleRates = emptyList(),
                requestedMode = com.music.bitchord.data.settings.OutputPcmMode.PCM_16,
                isBuiltInSpeaker = false,
            )
            AudioOutputStatus.publishNegotiation(unknownPhone)
            assertEquals(AudioOutputStatus.TransducerTrim(), AudioOutputStatus.mixTransducerTrim())

            val confirmedSpeaker = com.music.bitchord.playback.audio.OutputNegotiator.negotiate(
                source = com.music.bitchord.playback.audio.SourceDescriptor("PCM_16", 48_000, 2, 16),
                decoderName = null,
                sampleRateHz = 48_000,
                channelCount = 2,
                routeKind = AudioRouting.Kind.PHONE,
                deviceName = "Built-in Speaker",
                advertisedEncodings = emptyList(),
                advertisedSampleRates = emptyList(),
                requestedMode = com.music.bitchord.data.settings.OutputPcmMode.PCM_16,
                isBuiltInSpeaker = true,
            )
            AudioOutputStatus.publishNegotiation(confirmedSpeaker)
            assertEquals(phoneTrim(), AudioOutputStatus.mixTransducerTrim())
            assertTrue(AudioOutputStatus.mixTransducerTrim().monoBass)
        } finally {
            AudioOutputStatus.current.value = original
        }
    }

    @Test
    fun defaultArgumentReadsCurrentSnapshot() {
        val original = AudioOutputStatus.current.value
        try {
            AudioOutputStatus.current.value = AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.WIRED,
                routeConfirmed = true,
            )
            assertEquals(150f, AudioOutputStatus.mixTransducerTrim().bassSwapHz, 0f)
            assertEquals(0f, AudioOutputStatus.mixTransducerTrim().highPassHz, 0f)
            AudioOutputStatus.current.value = AudioOutputStatus.Snapshot(
                routeKind = AudioRouting.Kind.PHONE,
                routeConfirmed = true,
            )
            assertEquals(240f, AudioOutputStatus.mixTransducerTrim().bassSwapHz, 0f)
            assertEquals(160f, AudioOutputStatus.mixTransducerTrim().highPassHz, 0f)
            assertTrue(AudioOutputStatus.mixTransducerTrim().monoBass)
        } finally {
            AudioOutputStatus.current.value = original
        }
    }
}
