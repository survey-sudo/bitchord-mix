package com.music.bitchord.playback.smart

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SyvenuVocalCalibrationTest {
    private val rate = MelSpectrogram.sampleRate.toInt()

    @Test fun silenceFloorBiasIsZeroBeforePublishedCurvesCanBeCached() {
        val raw = FloatArray(50) { if (it % 2 == 0) 0.27f else 0.29f }
        val calibrated = SyvenuVocalCalibration.beforePublication(raw, FloatArray(rate))
        val published = TrackAnalysis(
            trackId = "silent",
            duration = 1.0,
            vocalPresence50fps = calibrated.toList(),
            vocalWindows = listOf(VocalPresence.toCurveWindow(calibrated, startTime = 0.0)),
        )
        assertArrayEquals(FloatArray(50), published.vocalPresence50fps.toFloatArray(), 0f)
        assertArrayEquals(FloatArray(50), published.vocalWindows.single().values, 0f)
        assertEquals(0.27f, raw.first(), 0f)
    }

    @Test fun activeMusicBaselineIsRemovedWithoutErasingStrongVocalEvidence() {
        val samples = FloatArray(rate * 2) { (0.3 * sin(2.0 * PI * 1_000.0 * it / rate)).toFloat() }
        val raw = FloatArray(100) { if (it < 50) 0.28f else 0.85f }
        val calibrated = SyvenuVocalCalibration.beforePublication(raw, samples)
        assertEquals(100, calibrated.size)
        assertTrue(calibrated.take(40).all { it == 0f })
        assertTrue("strong vocals survive active-music baseline removal", calibrated[75] > 0.7f)
        assertTrue("calibration stays on the planner probability scale", calibrated.all { it in 0f..1f })
    }

    @Test fun silentTailCannotInheritTheModelsPositiveBias() {
        val samples = FloatArray(rate * 2) { if (it < rate) (0.3 * sin(2.0 * PI * 1_000.0 * it / rate)).toFloat() else 0f }
        val calibrated = SyvenuVocalCalibration.beforePublication(FloatArray(100) { 0.29f }, samples)
        assertTrue(calibrated.drop(60).all { it == 0f })
    }
}
