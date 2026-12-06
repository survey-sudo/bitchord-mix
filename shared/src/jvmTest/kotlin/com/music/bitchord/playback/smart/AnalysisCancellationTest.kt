package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertNull

class AnalysisCancellationTest {
    @Test fun cancelledBeatPassDoesNotOpenPrimaryOrFallbackModel() {
        val tracker = BeatTracker(
            modelPath = { error("cancelled pass opened its model") },
            fallbackModelPath = { error("cancelled pass tried fallback inference") },
        )
        val spec = MelSpectrogram.Spectrogram(FloatArray(128), frames = 1, mels = 128)
        assertNull(tracker.track(spec, shouldAbort = { true }))
        assertNull(tracker.track(FloatArray(22_050), shouldAbort = { true }))
    }

    @Test fun cancelledVocalPassDoesNotOpenAHeavySession() {
        val presence = VocalPresence(modelPath = { error("cancelled pass opened its model") })
        val spec = MelSpectrogram.Spectrogram(FloatArray(128), frames = 1, mels = 128)
        assertNull(presence.track(spec, shouldAbort = { true }))
    }
}
