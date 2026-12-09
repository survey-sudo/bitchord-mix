package com.music.bitchord.playback.smart

import com.music.bitchord.playback.djmix.npu.CpuOrtBackend
import com.music.bitchord.playback.djmix.npu.InferenceBackend
import com.music.bitchord.playback.djmix.npu.ModelSpec
import com.music.bitchord.playback.djmix.npu.SelfTestResult
import com.music.bitchord.playback.djmix.npu.Session
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StemAvailabilityTest {
    @Test fun cpuBackendRemainsEligibleUnderUpgradeLadder() {
        assertTrue(liveStemBackendAvailable(CpuOrtBackend()))
    }

    @Test fun availableNonCpuBackendsRemainUsableWithoutOpeningInference() {
        assertTrue(liveStemBackendAvailable(FakeBackend(available = true)))
        assertFalse(liveStemBackendAvailable(FakeBackend(available = false)))
    }

    @Test fun backgroundLaneRunsStageBOnCpuSoDrumsAndBassReachTheCache() {
        assertTrue(stageBMayRun(background = true, backend = CpuOrtBackend()))
        assertTrue(stageBMayRun(background = true, backend = FakeBackend(available = true)))
    }

    @Test fun liveDeadlineLaneNeverStartsFreshCpuStageB() {
        assertFalse(stageBMayRun(background = false, backend = CpuOrtBackend()))
    }

    @Test fun liveLaneStillRunsStageBOnAcceleratedBackends() {
        assertTrue(stageBMayRun(background = false, backend = FakeBackend(available = true)))
    }

    private class FakeBackend(private val available: Boolean) : InferenceBackend {
        override val id = "test-accelerated"
        override fun isAvailable() = available
        override fun open(model: ModelSpec): Session = error("Availability must not start inference")
        override fun selfTest(model: ModelSpec): SelfTestResult = error("Availability must not run a self-test")
    }
}
