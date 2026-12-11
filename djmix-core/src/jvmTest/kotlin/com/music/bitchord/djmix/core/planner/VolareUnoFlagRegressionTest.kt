package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.recipes.ChoreoGuard
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import kotlinx.serialization.json.Json
import java.util.zip.GZIPInputStream
import kotlin.math.roundToLong
import kotlin.test.*

/** Exact analyses and frozen F1 plan from the owner's vc126 device flag, without audio or user metadata. */
class VolareUnoFlagRegressionTest {
    private val json = Json { ignoreUnknownKeys = true }
    private inline fun <reified T> fixture(name: String): T = GZIPInputStream(requireNotNull(
        javaClass.getResourceAsStream("/vc126-flag/$name.json.gz"),
    )).bufferedReader().use { json.decodeFromString<T>(it.readText()) }

    private fun request() = PlannerRequest(5, fixture<TrackAnalysisV3>("analysis_out"),
        fixture<TrackAnalysisV3>("analysis_in"), djLevel = DjLevel.FESTIVAL,
        outTitle = "Volare", inTitle = "uno+1", positionMs = 20_000,
        preferNoStemVariant = true, mixEnergy = 100)

    private fun flagged() = fixture<TransitionPlanV1>("plan")

    private fun script(plan: TransitionPlanV1): TransitionScriptV1 {
        val sr = 48_000
        val release = plan.overlapDurationMs / 1000.0
        val handover = release + 8 * plan.barDurationMs / 4000.0
        fun deck(cue: Long, hold: Double, inbound: Boolean): DeckRenderSetupV1 {
            val frames = listOf(0.0, hold * sr, release * sr, handover * sr).distinct().sorted()
            val positions = frames.map { cue * sr / 1000.0 + (it - hold * sr).coerceAtLeast(0.0) }
            return DeckRenderSetupV1(0.0, 180 * sr, 0, 0, null, frames, positions,
                inbound, handover + 1, .4, 1f, if (inbound) positions.last() / sr else null)
        }
        val hold = plan.recipeParams.getValue("incomingHoldSec")
        val a = deck(plan.frozenExitMs, 0.0, false)
        val b = deck(plan.frozenEntryMs, hold, true)
        val raw = RenderGeometryV1(a, b, handover, b.knotPositions.last() / sr, hold, plan.frozenEntryMs / 1000.0, true)
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, raw, sr)
        fun region(target: DeckTarget): AudioRegionRef {
            val d = if (target == DeckTarget.OUT) geometry.out else geometry.inbound
            return AudioRegionRef(target, if (target == DeckTarget.OUT) plan.outTrackId else plan.inTrackId,
                0, 180_000, sr, prerollMs = 400, stopAtMixMs = (d.stopAtMixSec * 1000).roundToLong(),
                fadeOutTrackMs = d.fadeOutTrackSec?.let { (it * 1000).roundToLong() }, runOn = d.runOn)
        }
        val result = RecipeInterpreter.compileFrozen(assertNotNull(RecipeRegistry.byId(plan.recipeId)), plan,
            geometry, region(DeckTarget.OUT), region(DeckTarget.IN), useNoStemVariant = true)
        return assertIs<MixOutcome.Ok<TransitionScriptV1>>(result, result.toString()).value
    }

    private fun value(lane: Vc109AutomationLane, time: Double) = ChoreoGuard.evaluateLaneAt(
        EnvelopeLane(DeckTarget.OUT, EnvelopeKind.GAIN, lane.timesSec, lane.values), time,
    )

    @Test fun heldNativeDropKeepsTheOnlyAudibleMelodyAndLowMids() {
        val plan = flagged()
        val curves = ClubEngineCurves(plan, assertNotNull(plan.choreography))
        val compiled = script(plan)
        val lanes = assertNotNull(compiled.vc108Rack).outgoing.lanes
        for (kind in listOf(Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_LOW_MID_GAIN)) {
            val lane = lanes.single { it.kind == kind }
            for (ms in 0 until (curves.hold * 1000).toInt() step 25)
                assertEquals(1f, value(lane, ms / 1000.0), .001f, "$kind at $ms ms, B held until ${curves.hold}")
        }
    }

    @Test fun dropSwapHasANativeRiserAndWashAcrossTheStrike() {
        val plan = flagged()
        val curves = ClubEngineCurves(plan, assertNotNull(plan.choreography))
        val rack = assertNotNull(script(plan).vc108Rack).outgoing
        val riser = rack.lanes.singleOrNull { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
        assertNotNull(riser, "F1 must author a harmonic riser, including a wide-BPM native drop")
        assertTrue(value(riser, curves.strike - 4 * curves.beat) > 0f, "native riser builds before deck B enters")
        assertTrue(value(riser, curves.strike + .04) > 0f, "riser tail bridges the strike")
        assertTrue(rack.riserEndFrame > rack.riserStartFrame)
        assertTrue(curves.tensionHz in 900f..1350f)
        for (kind in listOf(EnvelopeKind.REVERB_SEND, EnvelopeKind.ECHO_SEND))
            assertTrue(ChoreoGuard.evaluateLaneAt(curves.landingSend(kind), curves.strike - .1) > 0f)
    }

    @Test fun layeredMelodySwapsAlsoWaitForTheIncomingDeck() {
        val frozen = flagged()
        for (technique in listOf(DjTechnique.SPLIT_MID_SWEEP, DjTechnique.STAGGERED_STEM_SHUFFLE)) {
            val plan = frozen.copy(recipeParams = frozen.recipeParams + ("incomingHoldSec" to 17.0),
                choreography = frozen.choreography!!.copy(technique = technique, nativeDrop = false))
            val lanes = ClubEngineCurves(plan, plan.choreography!!).rackLanes(DeckTarget.OUT)
            for (kind in listOf(Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_LOW_MID_GAIN))
                for (ms in 0 until 17_000 step 25)
                    assertEquals(1f, value(lanes.single { it.kind == kind }, ms / 1000.0), .001f, "$technique $kind at $ms")
        }
    }

    @Test fun exactIncomingImpactIsBar13DownbeatNotTheMidBeatDropLabel() {
        val incoming = request().inTrack
        assertEquals(26_865, incoming.structure.drops.first().timeMs)
        assertTrue(26_561L in incoming.beatsMs && 27_094L in incoming.beatsMs && 27_642L in incoming.downbeatsMs)
        val arrivals = TrackSignalOps.musicalArrivals(incoming)
        assertTrue(27_642L in arrivals, "$arrivals")
        assertFalse(26_865L in arrivals, "$arrivals")
    }

    @Test fun plannedF1AndCompiledScriptKeepEnergyThroughTheExactPairLanding() {
        val request = request()
        // Execution regression, not a preference assertion: inspect the full admitted pool,
        // never use a global recipe taste bonus to force this fixture into the exported top three.
        val pool = ClubEnginePlanner.candidatePool(request, BuiltInRecipeCatalog.entries)
        val options = com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker.scored(pool.request, pool.candidates).map { it.first }
        val plan = assertNotNull(options.firstOrNull {
            it.choreography?.technique == DjTechnique.DROP_SWAP
        }, "Exact flagged pair must retain F1 as a musical option; got=${options.map { it.recipeId to it.choreography?.technique }}")
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        assertEquals(27_642, plan.incomingAt(strike), "land on the audible bar-13 downbeat")
        val report = AcousticMixVerifier.verify(request, plan)
        val curves = ClubEngineCurves(plan, assertNotNull(plan.choreography))
        val compiled = script(plan)
        val rack = assertNotNull(compiled.vc108Rack).outgoing
        assertTrue(rack.lanes.any { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL })
        println("VOLARE_UNO cue=${plan.frozenEntryMs} strikeMs=$strike landingMs=${plan.incomingAt(strike)} " +
            "highMidAt1s=${value(rack.lanes.single { it.kind == Vc109LaneKind.LR4_HIGH_MID_GAIN }, 1.0)} " +
            "riserPeak=${curves.rackLanes(DeckTarget.OUT).firstOrNull { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }?.values?.max()} " +
            "dip=${report.metrics["energyDipLu"]} G4=${report.gates[AcousticGate.G4_ENERGY]}")
        assertTrue(report.metrics.getValue("energyDipLu") <= 7.5, report.toString())
        assertTrue(report.gates.getValue(AcousticGate.G4_ENERGY), report.toString())
    }

    @Test fun quarterDbNativeTrimDoesNotRequireEightExtraBarsBeforeHandover() {
        val plan = flagged()
        val move = assertNotNull(plan.choreography)
        val seconds = move.trimRecoverySeconds(plan.recipeParams.getValue("incomingBeatSec"))
        assertEquals(4.44, seconds, .001)
        assertTrue(seconds <= 8 * plan.barDurationMs / 4000.0)
        assertEquals(17.76, move.copy(deckBAutoTrimDb = -7f).trimRecoverySeconds(.555), .001,
            "large trims retain the existing slow recovery")
    }

    @Test fun catastrophicSimulationCannotPassOrOutscoreCleanEnergy() {
        val request = request()
        val plan = flagged()
        val baseline = EnvelopeAcousticProbeProvider.probe(request, plan)
        fun report(delta: Double) = AcousticMixVerifier.verify(request, plan, AcousticProbeProvider { _, _ ->
            baseline.copy(windows = baseline.windows.map { window -> window.copy(
                summedLufs = -14.0 + if (window.startFrame in 0 until plan.overlapDurationMs) delta else 0.0,
                truePeakDbtp = -1.0,
            ) })
        })
        val clean = report(0.0)
        for ((delta, defect) in listOf(-25.44 to AcousticHardDefect.ENERGY_HOLE, 8.1 to AcousticHardDefect.ENERGY_JUMP)) {
            val broken = report(delta)
            assertEquals(AcousticVerdict.FAILED, broken.verdict)
            assertTrue(defect in broken.hardDefects)
            assertTrue(broken.qualityScore < clean.qualityScore / 2)
        }
        assertTrue(report(-7.0).passed, "moderate intentional breakdown stays advisory")
    }
}
