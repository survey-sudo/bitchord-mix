package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Recurrent stem graphs must not use ORT's CPU arena allocator: a 476-frame SCNet
 * computation coincided with native Heap Alloc 444,594 -> 2,690,288 KB on a POCO M6 Pro.
 * Analysis models keep the arena (see NpuSession.useCpuArenaAllocator).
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
    fun analysisModelsKeepCpuArena() {
        assertTrue(NpuSession.useCpuArenaAllocator("syvenu.ort"))
        assertTrue(NpuSession.useCpuArenaAllocator("nirovi_int8.ort"))
        assertTrue(NpuSession.useCpuArenaAllocator("beat_this_final0_q8.onnx"))
    }

    /**
     * Run options must match the session route: every catalogue stem file opens arena-off
     * through StemEngines -> OrtStemEngine -> NpuSession, so neither the pinned nor the
     * fallback run may carry an arena-shrinkage entry (ORT may reject shrinkage with no arena).
     */
    @Test
    fun everyCatalogueStemSessionGetsNoShrinkageEntry() {
        val stemFiles = StemModels.SCNET_INT8.files + StemModels.SCNET_DYN_INT8.files +
            StemModels.VOCALS_UMXHQ.files + StemModels.UMXHQ4_INT8.files
        assertTrue(stemFiles.isNotEmpty())
        for (file in stemFiles) {
            assertFalse(NpuSession.useCpuArenaAllocator(file.fileName), file.fileName)
            assertTrue(
                OrtStemEngine.arenaShrinkageEntry(file.fileName) == null,
                "shrinkage entry must be absent for arena-off model ${file.fileName}",
            )
        }
    }

    @Test
    fun arenaSessionsKeepShrinkageEntry() {
        assertEquals(
            "memory.enable_memory_arena_shrinkage" to "cpu:0",
            OrtStemEngine.arenaShrinkageEntry("syvenu.ort"),
        )
    }
}
