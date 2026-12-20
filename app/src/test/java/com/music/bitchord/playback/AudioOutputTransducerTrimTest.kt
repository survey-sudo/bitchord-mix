package com.music.bitchord.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioOutputTransducerTrimTest {
    @Test
    fun confirmedPhoneGets240HzBassSwapAnd160HzHighPass() {
        val trim = AudioOutputStatus.mixTransducerTrim(
            AudioOutputStatus.Snapshot(routeKind = AudioRouting.Kind.PHONE, routeConfirmed = true),
        )
        assertEquals(AudioOutputStatus.TransducerTrim(bassSwapHz = 240f, highPassHz = 160f), trim)
        assertEquals(AudioOutputStatus.PHONE_BASS_SWAP_HZ, trim.bassSwapHz, 0f)
        assertEquals(AudioOutputStatus.PHONE_HIGH_PASS_HZ, trim.highPassHz, 0f)
    }

    @Test
    fun nonPhoneRoutesKeepLegacyBassSwapAndNoHighPass() {
        for (kind in listOf(
            AudioRouting.Kind.WIRED,
            AudioRouting.Kind.USB,
            AudioRouting.Kind.BLUETOOTH,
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
        // Before AudioManager publishes a real route, unknown/offline snapshots stay untrimmed.
        val defaultTrim = AudioOutputStatus.mixTransducerTrim(AudioOutputStatus.Snapshot())
        assertEquals(AudioOutputStatus.TransducerTrim(150f, 0f), defaultTrim)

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
            assertEquals(AudioOutputStatus.TransducerTrim(150f, 0f), AudioOutputStatus.mixTransducerTrim())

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
            assertEquals(AudioOutputStatus.TransducerTrim(240f, 160f), AudioOutputStatus.mixTransducerTrim())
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
        } finally {
            AudioOutputStatus.current.value = original
        }
    }
}
