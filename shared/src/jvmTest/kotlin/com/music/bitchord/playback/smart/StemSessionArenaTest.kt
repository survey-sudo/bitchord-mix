package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Recurrent stem graphs must not use ORT's CPU arena allocator: one 476-frame SCNet chunk
 * measured a ~2.2 GB arena high-water on a POCO M6 Pro (native Heap Alloc
 * 444,594 -> 2,690,288 KB across one stem computation), retained by the warm session.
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
}
