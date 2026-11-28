package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NpuSessionNnapiTest {
    private val analysisModels = listOf("nirovi_int8.ort", "syvenu.ort", "beat_this_final0_q8.onnx")
    private val recurrentModels = listOf("scnet_dyn_int8.onnx", "scnet.int8.onnx", "vocals_umxhq_int8.onnx")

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
    fun nnapiIsDisabledByDefaultForEveryModel() {
        // models.json pins the verified models to `"backends": ["cpu-ort"]` — NNAPI is dormant.
        for (model in analysisModels + recurrentModels) {
            assertFalse(NpuSession.isNnapiEligible("/models/$model", androidRuntime = true), model)
            assertFalse(NpuSession.isNnapiEligible("/models/$model", androidRuntime = false), model)
        }
        assertFalse(NpuSession.isNnapiEligible("", androidRuntime = true))
    }

    @Test
    fun verifiedCpuModelsResolveToTwoThreadCpuOnAndroid() {
        for (model in listOf("nirovi_int8.ort", "syvenu.ort")) {
            assertFalse(NpuSession.isNnapiEligible("/models/$model", androidRuntime = true), model)
            // vc103: background analysis models stay capped to 2 intra-op CPU threads to avoid
            // starving real-time audio callbacks on big cores.
            val plan = NpuSession.resolveExecutionPlan(
                modelPath = "/models/$model",
                requestedThreads = 4,
                androidRuntime = true,
            )
            assertFalse(plan.useNnapi, model)
            assertEquals(2, plan.threads, model)
            assertEquals("CPU (ORT 2T; verified)", plan.description, model)
        }
    }

    @Test
    fun allowUnverifiedNnapiReenablesOnlyNonRecurrentAndroidModels() {
        for (model in analysisModels) {
            assertTrue(
                NpuSession.isNnapiEligible(
                    "/models/$model", androidRuntime = true, allowUnverifiedNnapi = true,
                ),
                model,
            )
        }
        // Never for recurrent/LSTM models, never off Android, never for an empty path.
        for (model in recurrentModels) {
            assertFalse(
                NpuSession.isNnapiEligible(
                    "/models/$model", androidRuntime = true, allowUnverifiedNnapi = true,
                ),
                model,
            )
        }
        for (model in analysisModels + recurrentModels) {
            assertFalse(
                NpuSession.isNnapiEligible(
                    "/models/$model", androidRuntime = false, allowUnverifiedNnapi = true,
                ),
                model,
            )
        }
        assertFalse(NpuSession.isNnapiEligible("", androidRuntime = true, allowUnverifiedNnapi = true))
    }

    @Test
    fun executionPlanUsesNnapiOnlyWhenExplicitlyAllowed() {
        val eligible = NpuSession.resolveExecutionPlan(
            modelPath = "/models/beat_this_final0_q8.onnx",
            requestedThreads = 9,
            androidRuntime = true,
            allowUnverifiedNnapi = true,
        )
        assertTrue(eligible.useNnapi)
        assertEquals(4, eligible.threads)
        assertEquals("NNAPI (Android NPU/DSP delegate; FP16)", eligible.description)

        val recurrent = NpuSession.resolveExecutionPlan(
            modelPath = "/models/scnet.int8.onnx",
            requestedThreads = 3,
            androidRuntime = true,
            allowUnverifiedNnapi = true,
        )
        assertFalse(recurrent.useNnapi)
        assertEquals(3, recurrent.threads)
        assertEquals("CPU (recurrent/LSTM model)", recurrent.description)

        val desktop = NpuSession.resolveExecutionPlan(
            modelPath = "/models/beat_this_final0_q8.onnx",
            requestedThreads = 2,
            androidRuntime = false,
        )
        assertFalse(desktop.useNnapi)
        assertEquals(2, desktop.threads)
        assertEquals("CPU (non-Android JVM)", desktop.description)
    }
}
