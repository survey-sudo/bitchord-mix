package com.music.bitchord.playback.smart

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NpuSessionGpuProbeTest {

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
    fun verifiedCnnModelsTakeTheRequestedThreadsAndRouteFp32ToXnnpack() {
        val saved = NpuSession.preferXnnpack
        try {
            NpuSession.preferXnnpack = true
            val syvenu = NpuSession.resolveExecutionPlan(
                modelPath = "/models/syvenu.ort",
                requestedThreads = 4,
                androidRuntime = true,
            )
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
    fun recurrentAndDesktopModelsStayOnCpu() {
        val saved = NpuSession.preferXnnpack
        try {
            NpuSession.preferXnnpack = true
            val recurrent = NpuSession.resolveExecutionPlan(
                modelPath = "/models/scnet.int8.onnx",
                requestedThreads = 3,
                androidRuntime = true,
            )
            assertEquals(3, recurrent.threads)
            assertEquals("CPU", recurrent.executionProvider)
            assertEquals("CPU (recurrent/LSTM model)", recurrent.description)

            NpuSession.preferXnnpack = false
            val recurrentCpu = NpuSession.resolveExecutionPlan(
                modelPath = "/models/scnet.int8.onnx",
                requestedThreads = 3,
                androidRuntime = true,
            )
            assertEquals("CPU (recurrent/LSTM model)", recurrentCpu.description)

            val desktop = NpuSession.resolveExecutionPlan(
                modelPath = "/models/beat_this_final0_q8.onnx",
                requestedThreads = 2,
                androidRuntime = false,
            )
            assertEquals(2, desktop.threads)
            assertEquals("CPU (non-Android JVM)", desktop.description)
        } finally {
            NpuSession.preferXnnpack = saved
        }
    }

    @Test
    fun verifiedCpuCapReportsRequestedAndEffectiveThreads() {
        val saved = NpuSession.preferXnnpack
        try {
            NpuSession.preferXnnpack = true
            val plan = NpuSession.resolveExecutionPlan(
                modelPath = "/models/nirovi_int8.ort",
                requestedThreads = 4,
                androidRuntime = true,
            )
            assertEquals(4, plan.requestedThreads)
            assertEquals(4, plan.effectiveThreads)
            assertEquals(4, plan.threads)
            assertEquals("CPU", plan.executionProvider)
            assertEquals("CPU (ORT 4T; verified)", plan.description)
            val described = NpuSession.describePlan(plan)
            assertTrue(described.contains("requestedThreads=4"), described)
            assertTrue(described.contains("effectiveThreads=4"), described)
        } finally {
            NpuSession.preferXnnpack = saved
        }
    }

    @Test
    fun failingOrSlowerGpuProbeIsBlacklistedAndFallsBackToCpu() {
        val blacklist = NpuSession.GpuEpBlacklist
        blacklist.clear()
        val fingerprint = "poco-f6-test"
        val slow = NpuSession.GpuProbeSample(
            provider = NpuSession.GpuExecutionProvider.VULKAN,
            rmsError = 1e-4,
            elapsedMs = 800L,
            cpuElapsedMs = 400L,
        )
        assertEquals("CPU", NpuSession.verifyGpuProbe(slow, fingerprint, blacklist))
        assertTrue(blacklist.isBlocked(fingerprint, NpuSession.GpuExecutionProvider.VULKAN))
        assertEquals(
            "CPU",
            NpuSession.verifyGpuProbe(slow.copy(elapsedMs = 100L, cpuElapsedMs = 400L), fingerprint, blacklist),
        )

        val inaccurate = NpuSession.GpuProbeSample(
            provider = NpuSession.GpuExecutionProvider.XNNPACK,
            rmsError = 2e-2,
            elapsedMs = 100L,
            cpuElapsedMs = 400L,
        )
        assertEquals("CPU", NpuSession.verifyGpuProbe(inaccurate, fingerprint, blacklist))
        assertTrue(blacklist.isBlocked(fingerprint, NpuSession.GpuExecutionProvider.XNNPACK))

        val accepted = NpuSession.GpuProbeSample(
            provider = NpuSession.GpuExecutionProvider.OPENCL,
            rmsError = 1e-3,
            elapsedMs = 200L,
            cpuElapsedMs = 500L,
        )
        assertEquals("OPENCL", NpuSession.verifyGpuProbe(accepted, fingerprint, blacklist))
        assertFalse(blacklist.isBlocked(fingerprint, NpuSession.GpuExecutionProvider.OPENCL))
        blacklist.clear()
    }

    @Test
    fun qnnSplitPresenceFailsClosedWhenLibrariesAbsent() {
        val dir = Files.createTempDirectory("qnn-split-test").toFile()
        try {
            val emptyDir = File(dir, "empty").apply { mkdirs() }
            assertFalse(NpuSession.qnnGpuLibraryPresent(listOf(emptyDir)))
            assertFalse(NpuSession.qnnHtpLibraryPresent(listOf(emptyDir)))
            assertEquals(
                setOf(CertifiedProvider.CPU_XNNPACK),
                NpuSession.availableCertificationProviders(listOf(emptyDir)),
                "absent QNN split must offer CPU/XNNPACK only and never be probed",
            )
            assertEquals(
                setOf(CertifiedProvider.CPU_XNNPACK),
                NpuSession.availableCertificationProviders(listOf(File(dir, "does-not-exist"))),
            )

            val gpuDir = File(dir, "gpu").apply { mkdirs() }
            File(gpuDir, "libQnnGpu.so").writeBytes(byteArrayOf(0))
            assertTrue(NpuSession.qnnGpuLibraryPresent(listOf(gpuDir)))
            assertFalse(NpuSession.qnnHtpLibraryPresent(listOf(gpuDir)))
            assertTrue(
                CertifiedProvider.QNN_GPU_FP16 in
                    NpuSession.availableCertificationProviders(listOf(gpuDir)),
            )

            // HTP requires libQnnHtp.so AND a per-generation stub; either alone fails closed.
            val htpNoStub = File(dir, "htp-nostub").apply { mkdirs() }
            File(htpNoStub, "libQnnHtp.so").writeBytes(byteArrayOf(0))
            assertFalse(NpuSession.qnnHtpLibraryPresent(listOf(htpNoStub)))
            val htpDir = File(dir, "htp").apply { mkdirs() }
            File(htpDir, "libQnnHtp.so").writeBytes(byteArrayOf(0))
            File(htpDir, "libQnnHtpV73Stub.so").writeBytes(byteArrayOf(0))
            assertTrue(NpuSession.qnnHtpLibraryPresent(listOf(htpDir)))
            assertEquals(
                setOf(CertifiedProvider.CPU_XNNPACK, CertifiedProvider.QNN_HTP_W8A16),
                NpuSession.availableCertificationProviders(listOf(htpDir)),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun runtimeRevocationDelegatesThroughNpuSessionGuard() {
        val saved = NpuSession.preferXnnpack
        try {
            NpuSession.preferXnnpack = true
            AcceleratorCertifier.revocationListener = null
            AcceleratorCertifier.configure("npu-guard", null)
            AcceleratorCertifier.certify(
                "npu-guard", "syvenu.ort",
                BenchmarkSample(cpuElapsedMs = 1_000L, xnnpackElapsedMs = 500L, rmsError = 1e-4),
            )
            assertTrue(NpuSession.useXnnpackFor("syvenu.ort"))
            assertFalse(
                NpuSession.checkRuntimeInference("syvenu.ort", elapsedMs = 500L, hasNonFinite = false),
            )
            assertTrue(
                NpuSession.checkRuntimeInference(
                    "syvenu.ort", elapsedMs = 1L, hasNonFinite = false,
                    exception = RuntimeException("OrtException: Hexagon SSR"),
                ),
            )
            assertEquals(CertifiedProvider.CPU, AcceleratorCertifier.activeRecordFor("syvenu.ort")?.provider)
            assertFalse(NpuSession.useXnnpackFor("syvenu.ort"))
        } finally {
            AcceleratorCertifier.revocationListener = null
            AcceleratorCertifier.configure("", null)
            NpuSession.preferXnnpack = saved
        }
    }
}
