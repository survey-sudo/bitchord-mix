package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NpuSessionGpuProbeTest {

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
            assertEquals("CPU+XNNPACK", plan.executionProvider)
            assertEquals("CPU+XNNPACK (ORT 4T; verified)", plan.description)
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
}
