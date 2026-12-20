package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.core.contracts.Vc108DeckConfig
import com.music.bitchord.djmix.core.contracts.Vc108FilterMode
import com.music.bitchord.djmix.core.contracts.Vc108RackConfig
import com.music.bitchord.djmix.core.contracts.Vc108TempoRamp
import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Vc108AuditionCliTest {
    @Test fun renderDistinguishesAttemptedAndAcceptedCalibration() {
        val clean = AcousticVerificationReport(emptyMap(), emptyMap(), AcousticProbeSource.NATIVE_PCM,
            verdict = AcousticVerdict.PASSED)
        val attempted = clean.copy(repairPasses = 1)
        val repaired = attempted.copy(verdict = AcousticVerdict.REPAIRED)
        val failed = clean.copy(verdict = AcousticVerdict.FAILED, hardDefects = setOf(AcousticHardDefect.ENERGY_HOLE))
        assertEquals(attempted, Vc108AuditionCli.renderedReport(clean, attempted))
        assertEquals(repaired, Vc108AuditionCli.renderedReport(clean, repaired))
        assertEquals(failed.copy(repairPasses = 1), Vc108AuditionCli.renderedReport(failed, repaired))
    }

    @Test fun nativeScoreExposesAllSixMeasuredGatesAndRepairPasses() {
        val report = AcousticVerificationReport(AcousticGate.entries.associateWith { true }, emptyMap(),
            AcousticProbeSource.NATIVE_PCM, repairsApplied = listOf("Native loudness calibration"),
            repairPasses = 1, verdict = AcousticVerdict.REPAIRED)
        val score = Vc108AuditionCli.acousticScore(report, report)
        assertEquals("REPAIRED", score.getValue("verdict").jsonPrimitive.content)
        assertEquals(1, score.getValue("repairPasses").jsonPrimitive.int)
        assertTrue(score.getValue("unavailableEvidence").jsonArray.isEmpty())
        assertEquals(6, score.getValue("gates").jsonObject.size)
        assertTrue(score.getValue("gates").jsonObject.values.all { it.jsonPrimitive.boolean })
        val advisory = report.copy(gates = report.gates + (AcousticGate.G6_HARMONY to false))
        val admitted = Vc108AuditionCli.acousticScore(report, advisory)
        assertTrue(admitted.getValue("admitted").jsonPrimitive.boolean)
        assertEquals(false, admitted.getValue("gates").jsonObject.getValue("G6_HARMONY").jsonPrimitive.boolean)
        for (defect in AcousticHardDefect.entries) {
            val failed = advisory.copy(hardDefects = setOf(defect), verdict = AcousticVerdict.FAILED)
            val rejected = Vc108AuditionCli.acousticScore(report, failed)
            assertEquals("FAILED", rejected.getValue("verdict").jsonPrimitive.content)
            assertEquals(false, rejected.getValue("admitted").jsonPrimitive.boolean)
        }
    }

    @Test fun decodesNativeTapOrderWithoutInventingUnavailableMeasurements() {
        val probe = Vc108AuditionCli.decodeProbe(NATIVE)
        val window = probe.windows.single()
        assertEquals(48_000, probe.sampleRateHz)
        assertEquals(-4800L, window.startFrame)
        assertEquals(4800, window.frameCount)
        assertEquals(.12, window.incomingDryRms)
        assertEquals(.21, window.outgoingVocalRms)
        assertEquals(.32, window.incomingSubBassRms)
        assertEquals(.41, window.outgoingKickOnsetPeak)
        assertEquals(-14.0, window.summedLufs)
        assertEquals(-1.2, window.truePeakDbtp)
        assertEquals(.35, window.summedSubBassRms)
        assertNull(window.kickLagMs)
        assertEquals(.07, window.harmonicRoughness)
    }

    @Test fun rejectsMalformedNativeEvidence() {
        assertFailsWith<IllegalArgumentException> {
            Vc108AuditionCli.decodeProbe(NATIVE.replace("[0.11,0.12]", "[0.11]"))
        }
        assertFailsWith<IllegalArgumentException> {
            Vc108AuditionCli.decodeProbe(NATIVE.replace("4800,\"dryRms", "0,\"dryRms"))
        }
        assertFailsWith<IllegalArgumentException> {
            Vc108AuditionCli.decodeProbe(NATIVE.replace("\"probeStride\":16", "\"probeStride\":12"))
        }
    }

    @Test fun legacyHelpStillWorks() {
        assertTrue(AuditionPlanDriver.run(arrayOf("--help")) == 0)
        assertTrue(AuditionPlanDriver.run(arrayOf("--vc108", "--help")) == 0)
    }

    @Test fun translatesEveryActiveRackParameterIntoHostWireShape() {
        val ramp = Vc108TempoRamp(0, 48_000, endRate = .98)
        val out = Vc108DeckConfig(tempoRamp = ramp, hallFreezeFrame = 96_000,
            riserImpactEnabled = true, riserImpactFrame = 96_000)
        val input = Vc108DeckConfig(bandGains = listOf(.25f, 1f, 1f, 1f),
            filterMode = Vc108FilterMode.LPF24, muffleWarmth = .75f)
        val host = Vc108AuditionCli.hostRack(Vc108RackConfig(.5, out, input, vocalReleaseEndFrame = 120_000))
        val (a, b) = host.getValue("decks").jsonArray.map { it.jsonObject }
        val hostRamp = a.getValue("tempoRamp").jsonObject
        assertEquals(48_000, hostRamp.getValue("rampEndFrame").jsonPrimitive.int)
        assertEquals(0, hostRamp.getValue("rampStartFrame").jsonPrimitive.int)
        assertEquals(.98, hostRamp.getValue("endRate").jsonPrimitive.double)
        assertEquals(96_000, a.getValue("hallFreezeFrame").jsonPrimitive.int)
        assertTrue(a.getValue("riserImpactEnabled").jsonPrimitive.boolean)
        assertEquals(96_000, a.getValue("riserImpactFrame").jsonPrimitive.int)
        assertEquals("LPF24", b.getValue("filterMode").jsonPrimitive.content)
        assertEquals(.75, b.getValue("muffleWarmth").jsonPrimitive.double)
        assertEquals(.25, b.getValue("bandGains").jsonArray.first().jsonPrimitive.double)
        assertEquals(120_000, host.getValue("vocalReleaseEndFrame").jsonPrimitive.int)
        assertNull(a["bandGains"])
        assertNull(b["tempoRamp"])
        assertNull(Vc108AuditionCli.hostRack(Vc108RackConfig(.5))["vocalReleaseEndFrame"])
    }

    private companion object {
        const val NATIVE = """{"sampleRateHz":48000,"probeStride":16,"windows":[{"startFrame":-4800,"frameCount":4800,"dryRms":[0.11,0.12],"vocalRms":[0.21,0.22],"subBassRms":[0.31,0.32],"kickOnsetPeak":[0.41,0.42],"summedSubBassRms":0.35,"kickLagMs":null,"harmonicRoughness":0.07,"masterShortTermLufs":-14,"masterTruePeakDbtp":-1.2,"contextFlag":0}]}"""
    }
}
