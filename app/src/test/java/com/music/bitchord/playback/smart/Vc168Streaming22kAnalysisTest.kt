package com.music.bitchord.playback.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * vc168 8A: streaming 22.05 kHz whole-track analysis.
 *
 * Pure JVM checks for the transient PCM budget, single-rate routing,
 * chunked int16 mel alignment, and int16 -> float decimation helpers. Native
 * analysis/decoder behavior is covered by the host C++ tests
 * (native/analyzer/streaming_22k_analysis_test.cpp).
 */
class Vc168Streaming22kAnalysisTest {

    @Test
    fun transientPcmBudgetStaysUnder25MiBFor480sSingleRate22kPcm16() {
        assertEquals(25L * 1024 * 1024, MAX_TRANSIENT_ANALYSIS_BYTES)
        assertEquals(22_050.0, WHOLE_TRACK_MODEL_RATE, 0.0)

        val compact = estimateWholeTrackTransientBytes(480.0, singleRate22kPcm16 = true)
        // 480 s * 22,050 Hz * 2 bytes = 21,168,000 bytes = 20.19 MiB.
        assertEquals(480L * 22_050L * 2L, compact)
        assertTrue("compact int16 PCM ($compact B) must stay <= 25 MiB", compact <= MAX_TRANSIENT_ANALYSIS_BYTES)
        assertEquals(20.19, compact / (1024.0 * 1024.0), 0.01)

        val legacyDualRate = estimateWholeTrackTransientBytes(480.0, singleRate22kPcm16 = false)
        // Old 11,025 Hz float32 feature copy + 22,050 Hz float32 model copy.
        assertEquals(480L * 11_025L * 4L + 480L * 22_050L * 4L, legacyDualRate)
        assertEquals(60.56, legacyDualRate / (1024.0 * 1024.0), 0.01)
        assertTrue("old dual-rate float32 exceeded 60 MiB", legacyDualRate > 60L * 1024 * 1024)
        assertTrue("compact path must save at least 40 MiB", legacyDualRate - compact >= 40L * 1024 * 1024)
    }

    @Test
    fun modelRateFloatMaterializationRespectsThe25MiBBudget() {
        // <= ~196 s: int16 + 22,050 Hz float copy stays within 25 MiB transient PCM
        // even with the decoder's 5 s priming-pad capacity allowance.
        assertTrue(shouldMaterializeModelRateFloat(180.0))
        assertTrue(shouldMaterializeModelRateFloat(196.0))
        // Longer tracks must use the 11,025 Hz decimated copy instead.
        assertFalse(shouldMaterializeModelRateFloat(197.0))
        assertFalse(shouldMaterializeModelRateFloat(240.0))
        assertFalse(shouldMaterializeModelRateFloat(480.0))
    }

    @Test
    fun wholeTrackRoutingDrops11kCopyAndPreservesBoundedHeadTail() {
        assertEquals(WorkloadBudget.WHOLE_MODEL, selectWorkloadBudget(480.0))
        assertEquals(WorkloadBudget.WINDOWED_MODEL_WHOLE_FEATURES, selectWorkloadBudget(600.0))
        assertEquals(WorkloadBudget.BOUNDED_HEAD_TAIL, selectWorkloadBudget(600.1))

        assertEquals(WholeTrackDecodeRoute.COMPACT_PCM16_22K, wholeTrackDecodeRoute(120.0))
        assertEquals(WholeTrackDecodeRoute.COMPACT_PCM16_22K, wholeTrackDecodeRoute(480.0))
        // 480..600 s windowed-model tracks need only the 11,025 Hz feature copy.
        assertEquals(WholeTrackDecodeRoute.FEATURE_FLOAT_11K, wholeTrackDecodeRoute(600.0))
        // > 600 s stays bounded head+tail; no whole-track PCM is decoded.
        assertEquals(WholeTrackDecodeRoute.BOUNDED_HEAD_TAIL, wholeTrackDecodeRoute(600.1))
        assertEquals(WholeTrackDecodeRoute.BOUNDED_HEAD_TAIL, wholeTrackDecodeRoute(3600.0))
        assertEquals(WholeTrackDecodeRoute.BOUNDED_HEAD_TAIL, wholeTrackDecodeRoute(Double.POSITIVE_INFINITY))
        // Restored-structure feature-only enrichment always decodes 11,025 Hz features.
        assertEquals(WholeTrackDecodeRoute.FEATURE_FLOAT_11K, wholeTrackDecodeRoute(480.0, featureOnly = true))
    }

    @Test
    fun pcm16MelChunkPlanAlignsFramesWithDirectPathContext() {
        val hop = 441
        val half = 512
        val totalSamples = 22_050 * 40
        val totalFrames = totalSamples / hop + 1
        val plan = pcm16MelChunkPlan(totalSamples, hop, half)
        assertTrue(plan.isNotEmpty())
        assertEquals(totalFrames, plan.sumOf { it.outputEndFrame - it.outputStartFrame })

        var expectedStart = 0
        for (chunk in plan) {
            assertEquals(expectedStart, chunk.outputStartFrame)
            expectedStart = chunk.outputEndFrame
            assertEquals(0, chunk.sampleStart % hop)
            assertEquals(chunk.sampleStart / hop, chunk.chunkBaseFrame)
            assertTrue(chunk.sampleStart < chunk.sampleEnd)
            assertTrue(chunk.sampleEnd <= totalSamples)
            assertTrue(chunk.outputEndFrame > chunk.outputStartFrame)

            // Output frames map to chunk frames starting at outputStart - chunkBase.
            val firstChunkFrame = chunk.outputStartFrame - chunk.chunkBaseFrame
            assertTrue(firstChunkFrame >= 0)
            // Direct FFT path needs >= half samples of context on both sides for
            // every interior output frame.
            val firstCenter = chunk.outputStartFrame * hop
            val lastCenter = (chunk.outputEndFrame - 1) * hop
            if (chunk.sampleStart > 0) {
                assertTrue("left context ${firstCenter - chunk.sampleStart} < $half",
                    firstCenter - chunk.sampleStart >= half)
            } else {
                assertEquals(0, chunk.outputStartFrame)
            }
            if (chunk.sampleEnd < totalSamples) {
                assertTrue("right context ${chunk.sampleEnd - lastCenter} < ${half + 1}",
                    chunk.sampleEnd - lastCenter >= half + 1)
            } else {
                assertEquals(totalFrames, chunk.outputEndFrame)
            }
        }
        assertEquals(totalFrames, expectedStart)
        assertEquals(0, plan.first().sampleStart)
        assertEquals(totalSamples, plan.last().sampleEnd)

        // No chunk materializes a full-track Float32 buffer: ~15 s chunk <= 2 MiB.
        val maxChunkSamples = plan.maxOf { it.sampleEnd - it.sampleStart }
        assertTrue("chunk float scratch ${maxChunkSamples * 4} B > 2 MiB",
            maxChunkSamples * 4L <= 2L * 1024 * 1024)
    }

    @Test
    fun pcm16ConversionAndDecimationKeepNormalizedAmplitude() {
        val pcm = shortArrayOf(16384, 16384, -16384, -16384, 32767, 32767, -32768, -32768)
        val asFloat = pcm16ToFloat(pcm, 6)
        assertEquals(6, asFloat.size)
        assertEquals(0.5f, asFloat[0], 1e-5f)
        assertEquals(-0.5f, asFloat[2], 1e-5f)

        // Decimation halves the sample count (2:1) and therefore the byte cost.
        assertEquals(pcm.size / 2, decimatePcm16To11k(pcm).size)

        // Constant amplitude is preserved (normalized windowed-sinc taps).
        val constant = ShortArray(1024) { 16384 }
        val decimated = decimatePcm16To11k(constant)
        assertEquals(512, decimated.size)
        assertTrue(decimated.all { kotlin.math.abs(it - 0.5f) <= 1e-4f })
        assertTrue(decimatePcm16To11k(ShortArray(64)).all { it == 0f })

        // A Nyquist-of-22.05kHz alternating signal lies above the 5.5 kHz
        // cutoff and must be strongly attenuated (anti-alias filter).
        val alternating = ShortArray(1024) { if (it % 2 == 0) 32767 else -32767 }
        val suppressed = decimatePcm16To11k(alternating)
        // Ignore the clamped filter edges; interior output is strongly suppressed.
        assertTrue(suppressed.drop(8).dropLast(8).all { kotlin.math.abs(it) <= 0.02f })
    }
}
