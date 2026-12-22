package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * No ORT session opened through [NpuSession] may keep the CPU arena allocator or memory-pattern
 * optimization. Recurrent stem graphs (SCNet/Open-Unmix) must stay arena-off: a 476-frame SCNet
 * computation coincided with native Heap Alloc 444,594 -> 2,690,288 KB on a POCO M6 Pro.
 * Analysis graphs retain the same way while warm (models stay open for TrackAnalyzer's idle
 * reap window): host probes measured `syvenu.ort` holding ~211 MB over baseline after a forward
 * with arena + memory pattern vs ~58 MB without, and releasing the three warm analysis sessions
 * reclaimed ~118 MB PSS. No capability is disabled; this only changes ORT's allocator policy.
 */
class StemSessionArenaTest {

    @Test
    fun stemSeparationModelsRunWithoutCpuArena() {
        assertFalse(NpuSession.useCpuArenaAllocator("scnet.int8.onnx"))
        assertFalse(NpuSession.useCpuArenaAllocator("scnet_dyn_int8.onnx"))
        assertFalse(NpuSession.useCpuArenaAllocator("stems_scnet_q8.onnx"))
        assertFalse(NpuSession.useCpuArenaAllocator("vocals_umxhq_int8.onnx"))
        assertFalse(NpuSession.useCpuArenaAllocator("drums_umxhq_int8.onnx"))
        assertFalse(NpuSession.useCpuArenaAllocator("/models/scnet.int8.onnx"))
    }

    @Test
    fun analysisModelsAlsoRunWithoutCpuArena() {
        assertFalse(NpuSession.useCpuArenaAllocator("syvenu.ort"))
        assertFalse(NpuSession.useCpuArenaAllocator("nirovi_int8.ort"))
        assertFalse(NpuSession.useCpuArenaAllocator("beat_this_final0_q8.onnx"))
        assertFalse(NpuSession.useCpuArenaAllocator("sections_int8.ort"))
        assertFalse(NpuSession.useCpuArenaAllocator("allinone_harmonix_fold0.int8.onnx"))
        assertFalse(NpuSession.useCpuArenaAllocator("/data/models/SYVENU.ORT"))
    }

    /**
     * Run options must match the session route: every session opened through [NpuSession] is
     * arena-off, so neither the pinned nor the fallback stem run may carry an arena-shrinkage
     * entry (ORT may reject shrinkage with no arena).
     */
    @Test
    fun everyCatalogueStemSessionGetsNoShrinkageEntry() {
        val stemFiles = StemModels.SCNET_INT8.files + StemModels.SCNET_DYN_INT8.files +
            StemModels.VOCALS_UMXHQ.files + StemModels.UMXHQ4_INT8.files
        assertTrue(stemFiles.isNotEmpty())
        for (file in stemFiles) {
            assertFalse(NpuSession.useCpuArenaAllocator(file.fileName), file.fileName)
            assertNull(
                OrtStemEngine.arenaShrinkageEntry(file.fileName),
                "shrinkage entry must be absent for arena-off model ${file.fileName}",
            )
        }
    }

    @Test
    fun analysisModelsGetNoShrinkageEntryEither() {
        assertNull(OrtStemEngine.arenaShrinkageEntry("syvenu.ort"))
        assertNull(OrtStemEngine.arenaShrinkageEntry("nirovi_int8.ort"))
        assertNull(OrtStemEngine.arenaShrinkageEntry("sections_int8.ort"))
    }
}
