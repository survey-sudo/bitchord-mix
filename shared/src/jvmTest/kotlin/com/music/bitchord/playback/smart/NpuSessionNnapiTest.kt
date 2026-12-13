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
    fun verifiedCnnModelsTakeTheRequestedThreadsAndRouteFp32ToXnnpack() {
        val saved = NpuSession.preferXnnpack
        try {
            NpuSession.preferXnnpack = true
            val syvenu = NpuSession.resolveExecutionPlan(
                modelPath = "/models/syvenu.ort",
                requestedThreads = 4,
                androidRuntime = true,
            )
            assertFalse(syvenu.useNnapi)
            assertEquals(4, syvenu.threads)
            assertEquals(4, syvenu.effectiveThreads)
            assertEquals("CPU+XNNPACK", syvenu.executionProvider)
            assertEquals("CPU+XNNPACK (ORT 4T; verified)", syvenu.description)

            // Quantized INT8/Q8 models stay on pure ORT MLAS CPU EP with full threads.
            val nirovi = NpuSession.resolveExecutionPlan(
                modelPath = "/models/nirovi_int8.ort",
                requestedThreads = 4,
                androidRuntime = true,
            )
            assertFalse(nirovi.useNnapi)
            assertEquals(4, nirovi.threads)
            assertEquals(4, nirovi.effectiveThreads)
            assertEquals("CPU", nirovi.executionProvider)
            assertEquals("CPU (ORT 4T; verified)", nirovi.description)

            assertEquals(2, NpuSession.analysisIntraOpThreads(concurrentSibling = true))
            assertEquals(4, NpuSession.analysisIntraOpThreads(concurrentSibling = false))
            NpuSession.preferXnnpack = false
            val cpu = NpuSession.resolveExecutionPlan(
                modelPath = "/models/syvenu.ort",
                requestedThreads = 2,
                androidRuntime = true,
            )
            assertEquals("CPU", cpu.executionProvider)
            assertEquals(2, cpu.effectiveThreads)
            assertEquals("CPU (ORT 2T; verified)", cpu.description)
        } finally {
            NpuSession.preferXnnpack = saved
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

        val saved = NpuSession.preferXnnpack
        try {
            NpuSession.preferXnnpack = true
            val recurrent = NpuSession.resolveExecutionPlan(
                modelPath = "/models/scnet.int8.onnx",
                requestedThreads = 3,
                androidRuntime = true,
                allowUnverifiedNnapi = true,
            )
            assertFalse(recurrent.useNnapi)
            assertEquals(3, recurrent.threads)
            assertEquals("CPU", recurrent.executionProvider)
            assertEquals("CPU (recurrent/LSTM model)", recurrent.description)

            NpuSession.preferXnnpack = false
            val recurrentCpu = NpuSession.resolveExecutionPlan(
                modelPath = "/models/scnet.int8.onnx",
                requestedThreads = 3,
                androidRuntime = true,
                allowUnverifiedNnapi = true,
            )
            assertEquals("CPU (recurrent/LSTM model)", recurrentCpu.description)

            val desktop = NpuSession.resolveExecutionPlan(
                modelPath = "/models/beat_this_final0_q8.onnx",
                requestedThreads = 2,
                androidRuntime = false,
            )
            assertFalse(desktop.useNnapi)
            assertEquals(2, desktop.threads)
            assertEquals("CPU (non-Android JVM)", desktop.description)
        } finally {
            NpuSession.preferXnnpack = saved
        }
    }
}
