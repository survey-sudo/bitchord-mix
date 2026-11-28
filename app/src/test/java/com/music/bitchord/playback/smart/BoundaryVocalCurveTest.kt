package com.music.bitchord.playback.smart

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class BoundaryVocalCurveTest {

    @Test
    fun loudEdmBleedAtMinus34dbfsScoresBelow0Point1() {
        val rate = 22_050
        val frames = rate
        val vocalAmp = 10.0.pow(-34.0 / 20.0).toFloat() // ~0.01995 (-34 dBFS)
        val mixAmp = 10.0.pow(-6.0 / 20.0).toFloat()    // ~0.50119 (-6 dBFS)

        val vocal = FloatArray(frames) { vocalAmp }
        val dry = FloatArray(frames) { mixAmp }
        val stems = StemSet(
            sampleRate = rate,
            frames = frames,
            regionStartSec = 0.0,
            left = mapOf(StemKind.VOCALS to vocal),
            right = mapOf(StemKind.VOCALS to vocal),
            stemCount = 4,
            confidence = 1f,
        )

        val measured = requireNotNull(BoundaryVocalCurve.measure(stems, dry, dry))
        assertTrue(measured.values.isNotEmpty())
        assertTrue(
            "Expected EDM bleed at -34 dBFS vs -6 dBFS mix to score < 0.1f, got max=${measured.values.maxOrNull()}",
            measured.values.all { it < 0.1f },
        )
    }

    @Test
    fun quietBalladVocalScoresAbove0Point7() {
        val rate = 22_050
        val frames = rate
        val vocalAmp = 10.0.pow(-22.0 / 20.0).toFloat() // ~0.07943 (-22 dBFS)
        val mixAmp = 10.0.pow(-20.0 / 20.0).toFloat()   // ~0.10000 (-20 dBFS)

        val vocal = FloatArray(frames) { vocalAmp }
        val dry = FloatArray(frames) { mixAmp }
        val stems = StemSet(
            sampleRate = rate,
            frames = frames,
            regionStartSec = 0.0,
            left = mapOf(StemKind.VOCALS to vocal),
            right = mapOf(StemKind.VOCALS to vocal),
            stemCount = 4,
            confidence = 1f,
        )

        val measured = requireNotNull(BoundaryVocalCurve.measure(stems, dry, dry))
        assertTrue(measured.values.isNotEmpty())
        assertTrue(
            "Expected quiet ballad vocal (-22 dBFS vs -20 dBFS mix) to score > 0.7f, got min=${measured.values.minOrNull()}",
            measured.values.all { it > 0.7f },
        )
    }

    @Test
    fun belowMinus46dbfsOutputsZero() {
        val rate = 22_050
        val frames = rate
        val quietAmp = 0.004f // < 0.005 (-46 dBFS gate)
        val vocal = FloatArray(frames) { quietAmp }
        val dry = FloatArray(frames) { quietAmp }
        val stems = StemSet(
            sampleRate = rate,
            frames = frames,
            regionStartSec = 0.0,
            left = mapOf(StemKind.VOCALS to vocal),
            right = mapOf(StemKind.VOCALS to vocal),
            stemCount = 4,
            confidence = 1f,
        )

        val measured = requireNotNull(BoundaryVocalCurve.measure(stems, dry, dry))
        assertTrue(measured.values.isNotEmpty())
        assertTrue(measured.values.all { it == 0f })
    }
}
