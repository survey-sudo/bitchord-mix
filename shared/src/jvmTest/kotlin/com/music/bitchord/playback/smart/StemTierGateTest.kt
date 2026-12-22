package com.music.bitchord.playback.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** Batch 8C: three-tier residualRatio surgical authority gate. */
class StemTierGateTest {
    @Test
    fun certifiedAtAndBelow012() {
        assertEquals(StemTier.STEM_CERTIFIED, StemMath.stemTier(0.0, 0.9f, 4))
        assertEquals(StemTier.STEM_CERTIFIED, StemMath.stemTier(0.12, 0.9f, 4))
        assertEquals(StemTier.STEM_CERTIFIED, StemMath.stemTier(0.1199, 0.55f, 4))
        assertEquals(StemTier.STEM_CERTIFIED, StemMath.stemTier(0.05, 0.5f, 2))
    }

    @Test
    fun cappedAbove012Below025() {
        assertEquals(StemTier.STEM_CAPPED, StemMath.stemTier(0.1201, 0.9f, 4))
        assertEquals(StemTier.STEM_CAPPED, StemMath.stemTier(0.18, 0.9f, 4))
        assertEquals(StemTier.STEM_CAPPED, StemMath.stemTier(0.2499, 0.9f, 4))
        assertEquals(StemTier.STEM_CAPPED, StemMath.stemTier(0.20, 0.5f, 2))
    }

    @Test
    fun rejectedAt025NonFiniteAndLowConfidence() {
        // 0.25 stays REJECTED per the shipped >= 0.25 ERB-fallback contract.
        assertEquals(StemTier.STEM_RESIDUAL_REJECTED, StemMath.stemTier(0.25, 1.0f, 4))
        assertEquals(StemTier.STEM_RESIDUAL_REJECTED, StemMath.stemTier(0.9, 1.0f, 4))
        assertEquals(StemTier.STEM_RESIDUAL_REJECTED, StemMath.stemTier(Double.NaN, 1.0f, 4))
        assertEquals(StemTier.STEM_RESIDUAL_REJECTED, StemMath.stemTier(Double.POSITIVE_INFINITY, 1.0f, 4))
        assertEquals(StemTier.STEM_RESIDUAL_REJECTED, StemMath.stemTier(0.05, 0.5499f, 4))
        assertEquals(StemTier.STEM_RESIDUAL_REJECTED, StemMath.stemTier(0.05, Float.NaN, 4))
        assertEquals(StemTier.STEM_RESIDUAL_REJECTED, StemMath.stemTier(0.05, 0.30f, 2))
    }

    @Test
    fun cappedFloorIsMinus6Db() {
        val expected = 10.0.pow(-6.0 / 20.0)
        assertEquals(expected, StemMath.STEM_CAPPED_GAIN_FLOOR.toDouble(), 1e-6)
    }

    @Test
    fun stemSetExtensionMatchesMath() {
        fun set(residual: Double, confidence: Float, stems: Int) = StemSet(
            sampleRate = 44_100,
            frames = 4,
            regionStartSec = 0.0,
            left = mapOf(StemKind.VOCALS to FloatArray(4)),
            right = mapOf(StemKind.VOCALS to FloatArray(4)),
            stemCount = stems,
            confidence = confidence,
            residualRatio = residual,
        )
        assertEquals(StemTier.STEM_CERTIFIED, set(0.05, 0.9f, 4).stemTier())
        assertEquals(StemTier.STEM_CAPPED, set(0.18, 0.9f, 4).stemTier())
        assertEquals(StemTier.STEM_RESIDUAL_REJECTED, set(0.4, 0.9f, 4).stemTier())
        // REJECTED agrees with the ERB fallback predicate everywhere; CAPPED never falls back.
        for ((residual, confidence) in listOf(
            0.0 to 1.0f, 0.12 to 0.9f, 0.13 to 0.9f, 0.24 to 0.9f,
            0.25 to 0.9f, 0.05 to 0.4f, Double.NaN to 0.9f,
        )) {
            val tier = StemMath.stemTier(residual, confidence, 4)
            val fallback = StemMath.shouldFallbackToErbUnmasker(residual, confidence, 4)
            assertTrue(
                "tier=$tier fallback=$fallback residual=$residual conf=$confidence",
                (tier == StemTier.STEM_RESIDUAL_REJECTED) == fallback,
            )
        }
    }
}
