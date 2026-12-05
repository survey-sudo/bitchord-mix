package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * vc110 admission contract: the native session is refused only for measured
 * danger (non-finite PCM, clipping above -0.95 dBTP) or a missing probe.
 * Advisory gates and missing evidence are diagnostics, not vetoes.
 */
class NativeSessionAdmissionTest {

    private fun report(
        source: AcousticProbeSource = AcousticProbeSource.NATIVE_PCM,
        verdict: AcousticVerdict = AcousticVerdict.PASSED,
        defects: Set<AcousticHardDefect> = emptySet(),
        unavailable: Set<AcousticGate> = emptySet(),
    ) = AcousticVerificationReport(
        gates = AcousticGate.entries.associateWith { it !in unavailable },
        metrics = mapOf("truePeakDbtp" to -1.4),
        source = source,
        unavailableEvidence = unavailable,
        verdict = verdict,
        hardDefects = defects,
    )

    @Test
    fun missingEvidenceAndSoftGateFailuresStillShip() {
        val soft = report(
            verdict = AcousticVerdict.REPAIRED,
            unavailable = setOf(AcousticGate.G5_KICK_LOCK, AcousticGate.G6_HARMONY),
            defects = setOf(AcousticHardDefect.ENERGY_JUMP),
        )
        assertNull(NativeSessionAdmission.refusal(soft))
        assertTrue(NativeSessionAdmission.shipSafe(soft))
        assertTrue(NativeSessionAdmission.safetyDefects(soft).isEmpty())
    }

    @Test
    fun nonFinitePcmIsRefused() {
        val nonFinite = report(verdict = AcousticVerdict.FAILED, defects = setOf(AcousticHardDefect.NON_FINITE_PCM))
        assertEquals("native_pcm_non_finite", NativeSessionAdmission.refusal(nonFinite))
        assertFalse(NativeSessionAdmission.shipSafe(nonFinite))
    }

    @Test
    fun clippingIsRefused() {
        val clipped = report(verdict = AcousticVerdict.FAILED, defects = setOf(AcousticHardDefect.CLIPPING))
        assertTrue(NativeSessionAdmission.refusal(clipped)!!.startsWith("native_peak_clipping:"))
    }

    @Test
    fun anAbsentOrSimulatedProbeIsNotASafetyVeto() {
        assertEquals(null, NativeSessionAdmission.refusal(null))
        val simulated = report(source = AcousticProbeSource.ENVELOPE_SIMULATION)
        assertEquals(null, NativeSessionAdmission.refusal(simulated))
        assertTrue(NativeSessionAdmission.shipSafe(simulated))
    }

    @Test
    fun aNativeProbeWithNoMeasuredWindowsIsAdvisoryNotAVeto() {
        val emptyNativeProbe = report(verdict = AcousticVerdict.NO_PROBE)
        assertEquals(null, NativeSessionAdmission.refusal(emptyNativeProbe))
        assertTrue(NativeSessionAdmission.shipSafe(emptyNativeProbe))
    }
}
