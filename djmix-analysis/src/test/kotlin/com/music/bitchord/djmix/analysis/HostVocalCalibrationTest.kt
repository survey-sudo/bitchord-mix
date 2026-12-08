package com.music.bitchord.djmix.analysis

import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class HostVocalCalibrationTest {
    @Test fun hostProducerUsesExactAndroidRmsGateAndCalibration() {
        val rate = 16_000
        val pcm = FloatArray(rate * 3) { sample ->
            if (sample < rate) 0f else (.15 * sin(2 * PI * 440 * sample / rate)).toFloat()
        }
        val raw = FloatArray(150) { if (it < 100) .28f else .9f }
        val expected = VocalPhraseTracker.calibrateVocalPresence(raw, VocalPhraseTracker.midBandRmsDb(pcm, rate))
        val actual = calibrateHostVocalPresence(raw, pcm, rate)
        assertContentEquals(expected, actual)
        assertTrue(actual.take(45).all { it == 0f }, "silence must not retain Syvenu's baseline")
        assertTrue(actual[125] > actual[75], "active-vocal evidence survives baseline correction")
    }

    @Test fun numericJniPickupSentinelBecomesAbsentWithoutLosingZero() {
        fun parse(field: String) = TrackFeatures.parse(Json.parseToJsonElement("{$field}").jsonObject).pickupTime
        assertNull(parse(""))
        assertNull(parse("\"pickupTime\":-1"))
        assertNull(parse("\"pickupTime\":null"))
        assertNull(parse("\"pickupTime\":\"NaN\""))
        assertEquals(0.0, parse("\"pickupTime\":0"))
        assertEquals(.375, parse("\"pickupTime\":0.375"))
    }
}
