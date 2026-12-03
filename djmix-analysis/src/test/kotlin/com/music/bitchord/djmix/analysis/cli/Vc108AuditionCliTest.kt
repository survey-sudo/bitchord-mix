package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.core.contracts.Vc108DeckConfig
import com.music.bitchord.djmix.core.contracts.Vc108RackConfig
import com.music.bitchord.djmix.core.contracts.Vc108TempoRamp
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Vc108AuditionCliTest {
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
        assertNull(window.summedSubBassRms)
        assertNull(window.kickLagMs)
        assertNull(window.harmonicRoughness)
    }

    @Test fun rejectsMalformedNativeEvidence() {
        assertFailsWith<IllegalArgumentException> {
            Vc108AuditionCli.decodeProbe(NATIVE.replace("[0.11,0.12]", "[0.11]"))
        }
        assertFailsWith<IllegalArgumentException> {
            Vc108AuditionCli.decodeProbe(NATIVE.replace("4800,\"dryRms", "0,\"dryRms"))
        }
    }

    @Test fun legacyHelpStillWorks() {
        assertTrue(AuditionPlanDriver.run(arrayOf("--help")) == 0)
        assertTrue(AuditionPlanDriver.run(arrayOf("--vc108", "--help")) == 0)
    }

    @Test fun translatesEveryActiveRackParameterIntoHostWireShape() {
        val ramp = Vc108TempoRamp(0, 48_000, endRate = .98)
        val out = Vc108DeckConfig(tempoRamp = ramp, hallFreezeFrame = 96_000)
        val input = Vc108DeckConfig(bandGains = listOf(.25f, 1f, 1f, 1f))
        val host = Vc108AuditionCli.hostRack(Vc108RackConfig(.5, out, input, vocalReleaseEndFrame = 120_000))
        val (a, b) = host.getValue("decks").jsonArray.map { it.jsonObject }
        val hostRamp = a.getValue("tempoRamp").jsonObject
        assertEquals(48_000, hostRamp.getValue("rampEndFrame").jsonPrimitive.int)
        assertEquals(0, hostRamp.getValue("rampStartFrame").jsonPrimitive.int)
        assertEquals(.98, hostRamp.getValue("endRate").jsonPrimitive.double)
        assertEquals(96_000, a.getValue("hallFreezeFrame").jsonPrimitive.int)
        assertEquals(.25, b.getValue("bandGains").jsonArray.first().jsonPrimitive.double)
        assertEquals(120_000, host.getValue("vocalReleaseEndFrame").jsonPrimitive.int)
        assertNull(a["bandGains"])
        assertNull(b["tempoRamp"])
        assertNull(Vc108AuditionCli.hostRack(Vc108RackConfig(.5))["vocalReleaseEndFrame"])
    }

    private companion object {
        const val NATIVE = """{"sampleRateHz":48000,"windows":[{"startFrame":-4800,"frameCount":4800,"dryRms":[0.11,0.12],"vocalRms":[0.21,0.22],"subBassRms":[0.31,0.32],"kickOnsetPeak":[0.41,0.42],"summedLufs":-14,"truePeakDbtp":-1.2}]}"""
    }
}
