package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NpuSessionNnapiTest {
    @Test
    fun detectsAndroidRuntime() {
        assertTrue(NpuSession.isAndroidRuntime("Dalvik", "unknown"))
        assertTrue(NpuSession.isAndroidRuntime("ART", "unknown"))
        assertTrue(NpuSession.isAndroidRuntime("unknown", "The Android Project"))
        assertFalse(NpuSession.isAndroidRuntime("OpenJDK 64-Bit Server VM", "Eclipse Adoptium"))
        assertFalse(NpuSession.isAndroidRuntime("Java HotSpot(TM) VM", "Oracle Corporation"))
        assertFalse(NpuSession.isAndroidRuntime(null, null))
    }

    @Test
    fun selectsOnlyAndroidNonRecurrentModels() {
        val analysisModels = listOf("nirovi_int8.ort", "syvenu.ort", "beat_this_final0_q8.onnx")
        val recurrentModels = listOf("scnet_dyn_int8.onnx", "scnet.int8.onnx", "vocals_umxhq_int8.onnx")
        for (model in analysisModels) {
            assertTrue(NpuSession.isNnapiEligible("/models/$model", androidRuntime = true), model)
        }
        for (model in recurrentModels) {
            assertFalse(NpuSession.isNnapiEligible("/models/$model", androidRuntime = true), model)
        }
        for (model in analysisModels + recurrentModels) {
            assertFalse(NpuSession.isNnapiEligible(model, androidRuntime = false), model)
        }
        assertFalse(NpuSession.isNnapiEligible("", androidRuntime = true))
    }
}
