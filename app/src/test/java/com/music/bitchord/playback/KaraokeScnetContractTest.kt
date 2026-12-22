package com.music.bitchord.playback

import com.music.bitchord.playback.karaoke.StemSeparator
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.playback.smart.StemModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 8C SCNet consolidation verdict: Karaoke's `stems_scnet_q8.onnx` and
 * AutoMix's `scnet.int8.onnx` are both STFT-CAC SCNet graphs, but their static
 * tensor contracts genuinely differ (segment length => different static frame
 * count T, plus waveform-mono vs whole-tensor-STFT normalisation), so Karaoke
 * must NOT be pointed at the AutoMix checkpoint. This test pins the mismatch:
 * if a future export ever aligns both contracts, this test should fail loudly
 * and consolidation can be revisited deliberately.
 */
class KaraokeScnetContractTest {
    @Test
    fun automixScnetContractIs476FramesOver11Seconds() {
        assertEquals(476, StemModels.SCNET_INT8.frames)
        assertEquals(485_100, StemModels.SCNET_INT8.segmentSamples)
        assertEquals("scnet.int8.onnx", StemModels.SCNET_INT8.files.single().fileName)
        assertEquals("scnet.int8.onnx", AutomixModels.SCNET.fileName)
        assertEquals(12_900_277L, AutomixModels.SCNET.bytes)
    }

    @Test
    fun karaokeScnetContractIs338FramesOver7Point8Seconds() {
        // Karaoke StemSeparator: PADDED_SAMPLES = 345_088 at HOP = 1024 -> T = 338.
        val karaokeFrames = 345_088 / StemSeparator.HOP + 1
        assertEquals(338, karaokeFrames)
        assertEquals(343_980, StemSeparator.SEGMENT_SAMPLES)
        assertEquals(44_100.0, StemSeparator.RATE, 0.0)
        assertEquals(2049, StemSeparator.BINS)
        assertEquals("stems_scnet_q8.onnx", AutomixModels.STEMS.fileName)
        assertEquals(26_844_182L, AutomixModels.STEMS.bytes)
    }

    @Test
    fun contractsGenuinelyDifferSoNoForcedConsolidation() {
        val karaokeFrames = 345_088 / StemSeparator.HOP + 1
        assertNotEquals(StemModels.SCNET_INT8.frames, karaokeFrames)
        assertNotEquals(StemModels.SCNET_INT8.segmentSamples, StemSeparator.SEGMENT_SAMPLES)
        assertNotEquals(AutomixModels.SCNET.fileName, AutomixModels.STEMS.fileName)
        assertNotEquals(AutomixModels.SCNET.sha256, AutomixModels.STEMS.sha256)
        assertNotEquals(AutomixModels.SCNET.bytes, AutomixModels.STEMS.bytes)
        // Same model family (both 2049-bin STFT-CAC): the blocker is the static
        // frame count / segment / normalisation scope, not the frontend family.
        assertEquals(2049, StemSeparator.BINS)
        assertTrue(StemModels.SCNET_INT8.frames > karaokeFrames)
    }

    @Test
    fun karaokeResolutionStaysOnItsOwnCheckpoint() {
        // KaraokeMasks resolves AutomixModels.path(STEMS); the SCNET checkpoint
        // is AutoMix's and must remain a distinct download. (path() throws until
        // a model is verified on disk, so assert the managed-list distinction.)
        assertNotEquals(AutomixModels.STEMS.fileName, AutomixModels.SCNET.fileName)
        assertNotEquals(AutomixModels.STEMS.sha256, AutomixModels.SCNET.sha256)
        assertEquals(26_844_182L, AutomixModels.STEMS.bytes)
        assertEquals(12_900_277L, AutomixModels.SCNET.bytes)
    }
}
