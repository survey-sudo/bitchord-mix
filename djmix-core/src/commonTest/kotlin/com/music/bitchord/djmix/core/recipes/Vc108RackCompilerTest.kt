package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.DeckRenderSetupV1
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.SharedTempoGlide
import com.music.bitchord.djmix.core.contracts.Vc108FilterMode
import com.music.bitchord.djmix.core.contracts.EnergyGainPoint
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.StemRegionRef
import com.music.bitchord.djmix.core.contracts.TempoGlideCurve
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.TempoBridgePlanner
import kotlin.math.roundToLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import com.music.bitchord.djmix.core.contracts.InstrumentalBedCarry
import com.music.bitchord.djmix.core.contracts.FxCapability
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Vc108RackCompilerTest {
    @Test fun phaseOneTechniquesCompileTheirActualDspAndRequireTheirAssets() {
        for (technique in listOf(DjTechnique.SPLIT_MID_SWEEP, DjTechnique.GROOVE_TRADE,
                DjTechnique.BASS_TRADE, DjTechnique.HARMONIC_RISER)) {
            val fixture = CanonicalFixture()
            val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
            val base = fixture.plan(recipe, DjLevel.FESTIVAL)
            val plan = base.copy(choreography = Vc108Choreography(technique, bassSwap = true))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
                fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry)), "$technique").value
            val rack = assertNotNull(script.vc108Rack)
            assertEquals(technique, script.archetypeTechnique)
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))
            when (technique) {
                DjTechnique.SPLIT_MID_SWEEP -> {
                    assertEquals(Vc108FilterMode.SPLIT_MID, rack.outgoing.filterMode)
                    assertTrue(script.envelopes.none { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.HIGH_PASS_HZ })
                    val nativePlan = plan.copy(choreography = plan.choreography!!.copy(nativeDrop = true, harmonicWash = true))
                    val nativeGeometry = RecipeInterpreter.freezeVc108DeckRates(nativePlan, fixture.geometry, fixture.sr)
                    val native = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, nativePlan,
                        nativeGeometry, fixture.region(DeckTarget.OUT, nativeGeometry), fixture.region(DeckTarget.IN, nativeGeometry))).value
                    assertEquals(Vc108FilterMode.SPLIT_MID, assertNotNull(native.vc108Rack).outgoing.filterMode)
                }
                DjTechnique.GROOVE_TRADE -> {
                    assertEquals(Vc108FilterMode.HPF, rack.outgoing.filterMode)
                    assertEquals(Vc108FilterMode.HPF, rack.incoming.filterMode)
                    val stems = DeckTarget.entries.flatMap { deck -> StemKind.entries.map { kind ->
                        val region = fixture.region(deck, geometry)
                        StemRegionRef(deck = deck, stem = kind, trackId = region.trackId,
                            startMs = region.startMs, endMs = region.endMs, sampleRateHz = fixture.sr)
                    } }
                    val stemScript = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan,
                        geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry), stems = stems)).value
                    val drums = stemScript.envelopes.single { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.STEM_DRUMS }
                    assertEquals(0f, ChoreoGuard.evaluateLaneAt(drums, 8.0))
                    assertEquals(1f, stemScript.envelopes.single {
                        it.deck == DeckTarget.IN && it.kind == EnvelopeKind.STEM_OTHER }.values.last())
                    assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(stemScript, plan))
                }
                DjTechnique.BASS_TRADE -> {
                    assertTrue(script.envelopes.none { it.kind == EnvelopeKind.STEM_DRUMS })
                    assertEquals(Vc108FilterMode.BYPASS, rack.outgoing.filterMode)
                    val own = ClubEngineCurves(plan, plan.choreography!!).fader(DeckTarget.IN)
                    val alias = ClubEngineCurves(plan, plan.choreography!!.copy(
                        technique = DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)).fader(DeckTarget.IN)
                    assertTrue(own != alias)
                }
                DjTechnique.HARMONIC_RISER -> {
                    val riser = rack.outgoing.lanes.single { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
                    assertTrue(riser.values.max() > 0f)
                    assertEquals(0f, riser.values.last())
                    assertTrue(rack.outgoing.riserImpactEnabled)
                    assertEquals(4f, script.fxParams.gate?.divisionStepsPerBeat)
                    assertEquals(0f, script.envelopes.single { it.kind == EnvelopeKind.GATE_DEPTH }.values.last())
                    assertTrue(ClubEngineCurves(plan, plan.choreography!!).fader(DeckTarget.IN) !=
                        ClubEngineCurves(plan, plan.choreography!!.copy(technique = DjTechnique.RISER_BUILD_DROP)).fader(DeckTarget.IN))
                }
                else -> error("unhandled test technique")
            }
        }
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("C4"))
        val plan = fixture.plan(recipe, DjLevel.FESTIVAL).copy(recipeParams = mapOf("clubEngine" to 1.0, "vocalEntrySec" to 6.0),
            choreography = Vc108Choreography(DjTechnique.INSTRUMENTAL_BED))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val refused = assertIs<MixOutcome.Refused>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry)))
        assertEquals("instrumental-bed-outgoing-vocal-split-unavailable", refused.detail)
        val out = fixture.region(DeckTarget.OUT, geometry)
        val stems = listOf(StemKind.VOCALS, StemKind.OTHER).map { kind -> StemRegionRef(deck = DeckTarget.OUT,
            stem = kind, trackId = out.trackId, startMs = out.startMs, endMs = out.endMs, sampleRateHz = fixture.sr) }
        val bed = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
            out, fixture.region(DeckTarget.IN, geometry), stems = stems)).value
        val voice = bed.envelopes.single { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.STEM_VOCALS }
        assertTrue(ChoreoGuard.evaluateLaneAt(voice, 4.0) > .95f)
        assertEquals(0f, ChoreoGuard.evaluateLaneAt(voice, 6.0))
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(bed, plan))
    }

    @Test fun unifiedCreativeInsertsAreTypedBoundedAndRetireByRelease() {
        val moves = mapOf(
            DjTechnique.LOOP_EXTEND_RIDE to setOf(EnvelopeKind.FLANGER_WET, EnvelopeKind.PUMP_DEPTH),
            DjTechnique.STAGGERED_STEM_SHUFFLE to setOf(EnvelopeKind.FLANGER_WET),
            DjTechnique.MUFFLE_FILTER_OPEN to setOf(EnvelopeKind.PHASER_WET),
            DjTechnique.HOOK_INTERPOLATION_TEASE to setOf(EnvelopeKind.PHASER_WET),
            DjTechnique.STEM_MASHUP_VOCAL_OVER to setOf(EnvelopeKind.PUMP_DEPTH),
            DjTechnique.DOUBLE_DROP to setOf(EnvelopeKind.PUMP_DEPTH, EnvelopeKind.GATE_DEPTH),
            DjTechnique.RISER_BUILD_DROP to setOf(EnvelopeKind.PUMP_DEPTH, EnvelopeKind.GATE_DEPTH),
        )
        for ((technique, expected) in moves) for (energy in listOf(0, 25, 50, 55, 70, 75, 100)) for (level in DjLevel.entries) {
            val hook = technique == DjTechnique.HOOK_INTERPOLATION_TEASE
            val fixture = CanonicalFixture(release = 32.0, outLoop = technique == DjTechnique.LOOP_EXTEND_RIDE,
                hold = if (hook) 16.0 else 0.0)
            val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
            val entry = fixture.plan(recipe).frozenEntryMs / 1000.0
            val move = Vc108Choreography(technique, beatMatched = true,
                incomingLoopStartSec = entry.takeIf { hook }, incomingLoopEndSec = (entry + 4).takeIf { hook },
                incomingLoopStartMixSec = 0.0.takeIf { hook }, incomingLoopReleaseMixSec = 16.0.takeIf { hook })
            val plan = fixture.plan(recipe, level).copy(mixEnergy = energy,
                recipeParams = fixture.plan(recipe).recipeParams + ("clubEngine" to 1.0), choreography = move)
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val compiled = RecipeInterpreter.compileFrozen(recipe, plan, geometry, fixture.region(DeckTarget.OUT, geometry),
                fixture.region(DeckTarget.IN, geometry), useNoStemVariant = true)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$technique/$energy: $compiled").value
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))
            val lanes = script.envelopes.filter { it.kind in expected }
            val wanted = expected.filter { when (it) {
                EnvelopeKind.PUMP_DEPTH -> energy > 55
                EnvelopeKind.GATE_DEPTH -> energy > 70
                else -> energy > 0
            } }.toSet()
            assertEquals(wanted, lanes.map { it.kind }.toSet(), "$technique/$energy")
            val curves = ClubEngineCurves(plan, move)
            for (lane in lanes) {
                assertEquals(0.0, lane.timesSec.first())
                assertEquals(0f, lane.values.first())
                assertEquals(0f, lane.values.last())
                assertTrue(lane.values.all { it in 0f..0.55f })
                if (lane.kind == EnvelopeKind.GATE_DEPTH) {
                    assertTrue(lane.timesSec.last() < curves.strike)
                    assertEquals(0f, ChoreoGuard.evaluateLaneAt(lane, curves.strike))
                } else {
                    assertTrue(ChoreoGuard.evaluateLaneAt(lane, curves.strike) > 0f)
                    assertTrue(lane.timesSec.last() > curves.strike && lane.timesSec.last() <= curves.release)
                }
                assertEquals(0f, ChoreoGuard.evaluateLaneAt(lane, curves.release))
                assertEquals(0f, ChoreoGuard.evaluateLaneAt(lane, geometry.handoverMixSec))
                val fx = script.fxParams
                val capability = when (lane.kind) {
                    EnvelopeKind.FLANGER_WET -> {
                        assertTrue(fx.flanger?.enabled == true)
                        assertEquals(lane.values.max(), fx.flanger?.wetPeak)
                        null
                    }
                    EnvelopeKind.PHASER_WET -> {
                        assertEquals(6, fx.phaser?.stages)
                        assertEquals(lane.values.max(), fx.phaser?.wetPeak)
                        FxCapability.PHASER
                    }
                    EnvelopeKind.PUMP_DEPTH -> { assertTrue(fx.pump?.enabled == true); FxCapability.PUMP }
                    else -> { assertTrue(fx.gate?.enabled == true); FxCapability.GATE }
                }
                if (capability != null) {
                    val refused = assertIs<MixOutcome.Refused>(ScriptExecutionGuard.validateFrozen(script, plan,
                        FxCapability.entries.toSet() - capability))
                    assertEquals("capability_missing:$capability", refused.detail)
                }
                assertIs<MixOutcome.Refused>(ScriptExecutionGuard.validateFrozen(script.copy(fxParams = fx.copy(
                    flanger = null, phaser = null, pump = null, gate = null)), plan))
                val bad = script.copy(envelopes = script.envelopes.map { if (it == lane)
                    it.copy(timesSec = it.timesSec + geometry.handoverMixSec, values = it.values + .01f) else it })
                assertIs<MixOutcome.Refused>(ScriptExecutionGuard.validateFrozen(bad, plan))
            }
        }
    }

    @Test fun modulationRetiresSmoothlyOnShortLandingsAndCannotRestartAfterRelease() {
        for ((technique, kind) in listOf(
            DjTechnique.LOOP_EXTEND_RIDE to EnvelopeKind.FLANGER_WET,
            DjTechnique.MUFFLE_FILTER_OPEN to EnvelopeKind.PHASER_WET,
            DjTechnique.STEM_MASHUP_VOCAL_OVER to EnvelopeKind.PUMP_DEPTH,
        )) for (landingSec in listOf(.25, 4.0)) {
            val fixture = CanonicalFixture(release = 16.0, outLoop = technique == DjTechnique.LOOP_EXTEND_RIDE)
            val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
            val base = fixture.plan(recipe, DjLevel.FESTIVAL)
            val move = Vc108Choreography(technique, beatMatched = true)
            val plan = base.copy(mixEnergy = 100, choreography = move,
                swapDownbeatMs = base.frozenExitMs + ((fixture.release - landingSec) * 1000).roundToLong())
            val curves = ClubEngineCurves(plan, move)
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
                fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry), useNoStemVariant = true)).value
            val lane = script.envelopes.single { it.kind == kind }
            val atStrike = ChoreoGuard.evaluateLaneAt(lane, curves.strike)
            assertTrue(atStrike > 0f)
            assertEquals(minOf(curves.release, curves.strike + 4 * curves.beat), lane.timesSec.last())
            val middle = (curves.strike + lane.timesSec.last()) * .5
            val atMiddle = ChoreoGuard.evaluateLaneAt(lane, middle)
            assertTrue(atMiddle > 0f && atMiddle < atStrike)
            val landingValues = lane.timesSec.zip(lane.values).filter { it.first >= curves.strike }.map { it.second }
            assertTrue(landingValues.size > 8 && landingValues.zipWithNext().all { (a, b) -> b <= a })
            assertEquals(0f, ChoreoGuard.evaluateLaneAt(lane, curves.release))
            assertEquals(0f, ChoreoGuard.evaluateLaneAt(lane, geometry.handoverMixSec))
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))
            val leakEnd = minOf(geometry.handoverMixSec,
                if (lane.deck == DeckTarget.OUT) geometry.out.stopAtMixSec else geometry.inbound.stopAtMixSec)
            for (restartAfterRelease in listOf(false, true)) {
                val leaking = lane.copy(
                    timesSec = if (restartAfterRelease) listOf(0.0, curves.strike, curves.release,
                        (curves.release + leakEnd) * .5, leakEnd)
                        else listOf(0.0, curves.strike, curves.release, leakEnd),
                    values = if (restartAfterRelease) listOf(0f, atStrike, 0f, .01f, 0f)
                        else listOf(0f, atStrike, .01f, 0f),
                )
                val bad = script.copy(envelopes = script.envelopes.map { if (it == lane) leaking else it })
                val refused = assertIs<MixOutcome.Refused>(ScriptExecutionGuard.validateFrozen(bad, plan))
                assertEquals("unified_insert_not_retired_at_release:${lane.deck}/$kind", refused.detail)
            }
        }
    }

    @Test fun metricModulationPassesExactEchoPulseToTheRack() {
        val recipe = assertNotNull(RecipeRegistry.builtIn("F10"))
        for ((outgoingBpm, incomingBpm, echoBeats) in listOf(Triple(86.0, 126.0, 2f / 3f), Triple(132.0, 100.0, 4f / 3f))) {
            val move = assertNotNull(TempoBridgePlanner.ratioBridge(outgoingBpm, incomingBpm))
            val fixture = CanonicalFixture(release = 32.0, hold = move.approachSeconds)
            val plan = fixture.plan(recipe, DjLevel.FESTIVAL).copy(choreography = move,
                barDurationMs = (240_000 / (outgoingBpm * move.outgoingRate)).roundToLong())
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe,
                plan, geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
            assertEquals(echoBeats, assertNotNull(script.vc108Rack).outgoing.echoBeats, 1e-6f)
        }
    }

    @Test
    fun theForegroundVoiceLaneIsShutAtTheSpliceAndByTheHandover() {
        val lane = assertNotNull(vocalForegroundLane(listOf(
            com.music.bitchord.djmix.core.contracts.VocalForegroundSpan(DeckTarget.OUT, 0, 4_000),
            com.music.bitchord.djmix.core.contracts.VocalForegroundSpan(DeckTarget.IN, 4_000, 9_000),
            com.music.bitchord.djmix.core.contracts.VocalForegroundSpan(DeckTarget.OUT, 9_000, 20_000)), DeckTarget.OUT, releaseSec = 16.0))
        assertEquals(0f, lane.values.first())
        assertEquals(0f, lane.values.last())
        assertEquals(16.0, lane.timesSec.last())
        assertTrue(lane.timesSec.zipWithNext().all { (a, b) -> a < b })
        assertNull(vocalForegroundLane(emptyList(), DeckTarget.IN, 16.0))
    }

    @Test fun masterEnergyCorrectionReturnsToUnityAtThePhysicalHandover() {
        val correction = listOf(EnergyGainPoint(0, 6.0), EnergyGainPoint(2_400, -3.0))
        val lane = assertNotNull(energyGainLane(correction, handoverSec = 2.0))
        assertEquals(Vc109LaneKind.ENERGY_GAIN, lane.kind)
        assertEquals(listOf(0.0, 0.120, 1.8, 2.0), lane.timesSec)
        assertEquals(1f, lane.values.first())
        assertEquals(1.9952623f, lane.values[1], 1e-6f)
        assertTrue(lane.values[lane.values.lastIndex - 1] > 1f)
        assertEquals(1f, lane.values.last())

        val shortLane = assertNotNull(energyGainLane(correction, handoverSec = 0.10))
        assertEquals(listOf(0.0, 0.05, 0.10), shortLane.timesSec)
        assertEquals(1f, shortLane.values.last())
    }

    @Test fun rollSendsCloseAtStrikeWhileDryBodySupportsTheRealIncomingAttack() {
        val fixture = CanonicalFixture(release = 16.0, hold = 15.5)
        val technique = DjTechnique.LOOP_ROLL_DROP_SLAM
        val recipe = assertNotNull(RecipeRegistry.builtIn(assertNotNull(technique.festivalRecipeId)))
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        val plan = base.copy(swapDownbeatMs = base.frozenExitMs + 15_500,
            recipeParams = base.recipeParams + ("beatRollSafe" to 1.0),
            choreography = Vc108Choreography(technique, nativeDrop = true, energyGain = listOf(EnergyGainPoint(15_000, -2.0))))
        val curves = ClubEngineCurves(plan, assertNotNull(plan.choreography))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        assertEquals(curves.release + 8 * curves.beat, geometry.handoverMixSec)
        assertEquals(geometry.handoverMixSec * fixture.sr, geometry.inbound.knotFrames.last())
        assertEquals(geometry.handoverTrackSec, geometry.inbound.fadeOutTrackSec)
        assertTrue(geometry.inbound.stopAtMixSec > geometry.handoverMixSec)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe,
            plan, geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(curves.strike, assertNotNull(script.fxParams.roll).releaseMixSec)
        assertEquals((curves.strike * fixture.sr).roundToLong(), rack.outgoing.riserImpactFrame)
        assertEquals((curves.riserEnd * fixture.sr).roundToLong(), rack.outgoing.riserEndFrame)
        val riser = rack.outgoing.lanes.single { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
        assertEquals(.75f, riser.values.max())
        assertEquals(.075f, riser.values[riser.timesSec.indexOf(curves.strike)])
        assertTrue(riser.timesSec[riser.values.indexOf(riser.values.max())] < curves.strike)
        assertEquals(0f, riser.values.last())
        val energy = rack.outgoing.lanes.single { it.kind == Vc109LaneKind.ENERGY_GAIN }
        assertEquals(geometry.handoverMixSec, energy.timesSec.last())
        assertEquals(1f, energy.values.last())
        for (kind in listOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND)) {
            val send = script.envelopes.single { it.deck == DeckTarget.OUT && it.kind == kind }
            assertEquals(curves.strike - 4 * curves.beat, send.timesSec[1])
            assertEquals(0f, send.values[1])
            assertEquals(1f, send.values.max())
            assertEquals(curves.strike, send.timesSec.last())
            assertEquals(0f, send.values.last())
        }
        val out = curves.fader(DeckTarget.OUT)
        val incoming = curves.fader(DeckTarget.IN)
        assertEquals(1f, ChoreoGuard.evaluateLaneAt(out, curves.strike))
        assertEquals(.8f, ChoreoGuard.evaluateLaneAt(incoming, curves.strike))
        assertEquals(0f, ChoreoGuard.evaluateLaneAt(incoming, curves.strike - .001))
        assertEquals(0f, ChoreoGuard.evaluateLaneAt(out, curves.arrivalEnd))
        assertEquals(1f, ChoreoGuard.evaluateLaneAt(incoming, curves.arrivalEnd))
        assertTrue(incoming.timesSec.zip(incoming.values).count { (time, value) ->
            time in curves.strike..curves.arrivalEnd && value in 0.01f..0.99f
        } > 8)
        val low = rack.incoming.lanes.single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertTrue(low.values.all { it == 1f })
    }

    @Test fun dropBassArrivalStaysSmoothAtTenMsResolution() {
        for (bpm in listOf(120.0, 144.0, 180.0)) for (technique in listOf(
            DjTechnique.DROP_SWAP, DjTechnique.RISER_BUILD_DROP, DjTechnique.LOOP_ROLL_DROP_SLAM,
        )) {
            val fixture = CanonicalFixture(release = 16.0, hold = 15.0)
            val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
            val base = fixture.plan(recipe, DjLevel.FESTIVAL)
            val move = Vc108Choreography(technique, nativeDrop = true)
            val plan = base.copy(barDurationMs = (240_000 / bpm).roundToLong(),
                swapDownbeatMs = base.frozenExitMs + 15_000, choreography = move)
            val curves = ClubEngineCurves(plan, move)
            val lane = curves.rackLanes(DeckTarget.IN).single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
            assertEquals(1f, lane.values.last(), "$bpm/$technique")
            assertEquals(1f, lane.values[lane.timesSec.indexOfLast { it <= curves.strike }], "$bpm/$technique")
            fun valueAt(time: Double): Float {
                if (lane.timesSec.size == 1) return lane.values.single()
                val i = lane.timesSec.indexOfLast { it <= time }.coerceIn(0, lane.timesSec.lastIndex - 1)
                val phase = ((time - lane.timesSec[i]) / (lane.timesSec[i + 1] - lane.timesSec[i])).coerceIn(0.0, 1.0)
                return (lane.values[i] + (lane.values[i + 1] - lane.values[i]) * phase).toFloat()
            }
            val start = curves.strike - curves.beat
            for (step in 0..200) {
                val time = start + step * .005
                assertTrue(kotlin.math.abs(valueAt(time + .010) - valueAt(time)) < .35f,
                    "$bpm/$technique has an abrupt 10ms bass edge at $time")
            }
        }
    }

    @Test fun everyNativeLandingRetiresAtTheActualHandoverWithOrWithoutASettle() {
        val fixture = CanonicalFixture(release = 32.0)
        val signatures = DjTechnique.entries.filter { it == it.signatureMove }.mapNotNull { technique ->
            val id = technique.trueDjRecipeId
            val level = DjLevel.entries.lastOrNull { ForbiddenFxGuard.modeRefusal(it, id) == null }
            val recipe = RecipeRegistry.builtIn(id)
            if (level != null && recipe != null) Triple(technique, level, recipe) else null
        }
        for ((technique, level, recipe) in signatures) for (settle in listOf(0.0, .8)) {
            val rate = if (settle > 0.0) 1.02 else 1.0
            val glide = SharedTempoGlide(120.0, 1.0, rate, 0.0, settle)
            val base = fixture.plan(recipe, level)
            val loopStart = fixture.geometry.inbound.let { it.regionStartSec + it.knotPositions.first() / fixture.sr }
            val hook = technique == DjTechnique.HOOK_INTERPOLATION_TEASE
            val plan = base.copy(recipeParams = mapOf("clubEngine" to 1.0) +
                if (hook) mapOf("incomingHoldSec" to 16.0) else emptyMap(), choreography =
                Vc108Choreography(technique, incomingRate = rate, tempoGlide = glide, beatMatched = true,
                    incomingLoopStartSec = loopStart.takeIf { hook }, incomingLoopEndSec = (loopStart + 4 * rate).takeIf { hook },
                    incomingLoopStartMixSec = 0.0.takeIf { hook }, incomingLoopReleaseMixSec = 16.0.takeIf { hook }))
            val curves = ClubEngineCurves(plan, assertNotNull(plan.choreography))
            if (!curves.landingTail) continue
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val compiled = RecipeInterpreter.compileFrozen(recipe, plan, geometry, fixture.region(DeckTarget.OUT, geometry),
                fixture.region(DeckTarget.IN, geometry))
            if (technique == DjTechnique.INSTRUMENTAL_BED) {
                assertEquals("instrumental-bed-outgoing-vocal-split-unavailable", assertIs<MixOutcome.Refused>(compiled).detail)
                continue
            }
            if (technique == DjTechnique.ACAPELLA_RIDE) {
                // Without A's vocal split the ride is not the ride; it is refused, never rewritten into a muffle.
                assertEquals("vocal_stem_move_requires_outgoing_vocal_split", assertIs<MixOutcome.Refused>(compiled).detail)
                continue
            }
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$technique/$settle: $compiled").value
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan), "$technique/$settle")
            val rack = assertNotNull(script.vc108Rack)
            assertEquals(geometry.handoverMixSec, curves.tailEnd, 1.0 / fixture.sr)
            assertEquals((geometry.handoverMixSec * fixture.sr).roundToLong(), rack.handoverFrame)
            assertEquals((fixture.release * fixture.sr).roundToLong(), rack.dryReleaseFrame)
            assertEquals(settle > 0.0, rack.incoming.tempoRamp != null)
            assertEquals(1f, rack.incoming.hallSend)
            assertTrue(rack.incoming.hallReturn in 0.12f..0.20f)
            assertNull(rack.incoming.hallFreezeFrame)
            val send = script.envelopes.single { it.deck == DeckTarget.IN && it.kind == EnvelopeKind.REVERB_SEND }
            assertTrue(send.values.max() in 0.45f..0.80f)
            assertTrue(send.timesSec.last() <= geometry.handoverMixSec - 4 * curves.beat + 1e-9)
            assertTrue(script.envelopes.filter { it.deck == DeckTarget.IN }.all { lane ->
                ChoreoGuard.isNeutral(lane.kind, ChoreoGuard.evaluateLaneAt(lane, geometry.handoverMixSec))
            })
            if (curves.dropArrival) assertEquals(Vc108FilterMode.LPF24, rack.incoming.filterMode)
        }
    }

    @Test fun restrainedDubFreezeSendsOpenWithoutATenMillisecondCliff() {
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("C2"))
        val plan = fixture.plan(recipe, DjLevel.SUBTLE).copy(recipeParams = mapOf("clubEngine" to 1.0), choreography =
            Vc108Choreography(DjTechnique.DUB_ECHO_FREEZE, harmonicWash = true))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe,
            plan, geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
        for (kind in listOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND)) {
            val lane = script.envelopes.single { it.deck == DeckTarget.OUT && it.kind == kind }
            // Restrained sends deliberately peak below unity; smoothness must
            // inspect their actual peak, not require a fully open wet bus.
            val peak = lane.values.indexOf(lane.values.max())
            assertTrue(lane.values[peak] > 0f)
            assertTrue(peak > 0 && lane.timesSec[peak] - lane.timesSec[peak - 1] >= .060)
            for (millisecond in 0..(lane.timesSec.last() * 1000).toInt()) {
                val start = millisecond / 1000.0
                val step = ChoreoGuard.evaluateLaneAt(lane, start + .010) - ChoreoGuard.evaluateLaneAt(lane, start)
                assertTrue(kotlin.math.abs(step) <= .20, "$kind at $start: $step")
                assertTrue(kotlin.math.abs(step) / lane.values[peak] <= .20f,
                    "$kind normalized send cliff at $start: $step")
            }
        }
    }

    @Test fun realVocalRidesAndDrumTradesOperateOnlyOnAttachedStems() {
        val fixture = CanonicalFixture(release = 32.0)
        val backing = setOf(StemKind.DRUMS, StemKind.BASS, StemKind.OTHER)
        for (technique in listOf(DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER,
            DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)) {
            val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
            val plan = fixture.plan(recipe, DjLevel.FESTIVAL).copy(choreography = Vc108Choreography(technique,
                requiresVocalStem = technique != DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE, incomingVocalDelayMs = 32_000))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val outRef = fixture.region(DeckTarget.OUT, geometry)
            val inRef = fixture.region(DeckTarget.IN, geometry)
            val stems = if (technique == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) {
                listOf(outRef to StemKind.DRUMS, inRef to StemKind.DRUMS)
            } else StemKind.entries.map { outRef to it } + (inRef to StemKind.VOCALS)
            val attached = stems.map { (region, kind) -> StemRegionRef(region.deck, kind, region.trackId,
                region.startMs, region.endMs, sampleRateHz = fixture.sr) }
            val compiled = RecipeInterpreter.compileFrozen(recipe, plan, geometry, outRef, inRef, attached)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$technique: $compiled").value
            if (technique == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) {
                val drums = script.envelopes.filter { it.kind == EnvelopeKind.STEM_DRUMS }
                assertEquals(DeckTarget.entries.toSet(), drums.map { it.deck }.toSet())
                assertTrue(drums.all { it.values.toSet().containsAll(setOf(0f, 1f)) })
                val dry = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe,
                    plan, geometry, outRef, inRef, useNoStemVariant = true)).value
                assertTrue(dry.envelopes.none { it.kind.isStem })
                assertTrue(assertNotNull(dry.vc108Rack).outgoing.lanes.single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
                    .values.toSet().containsAll(setOf(0f, 1f)))
            } else {
                for (stem in backing) {
                    val lane = script.envelopes.single { it.deck == DeckTarget.OUT && it.kind.name == "STEM_${stem.name}" }
                    assertEquals(1f, lane.values.first())
                    assertEquals(0f, ChoreoGuard.evaluateLaneAt(lane, 4.0))
                }
                val vocal = script.envelopes.single { it.deck == DeckTarget.IN && it.kind == EnvelopeKind.STEM_VOCALS }
                assertEquals(0f, ChoreoGuard.evaluateLaneAt(vocal, 32.0))
                assertEquals(.5f, ChoreoGuard.evaluateLaneAt(vocal, 32.125), 1e-6f)
                assertEquals(1f, ChoreoGuard.evaluateLaneAt(vocal, 32.25))
            }
        }
    }

    @Test fun melodySwapKeepsOutgoingBodyWhileIncomingTeaserIsMuffled() {
        for (technique in listOf(DjTechnique.DROP_SWAP, DjTechnique.RISER_BUILD_DROP)) {
            for (teaser in listOf(true, false)) {
                val fixture = CanonicalFixture(release = 32.0, hold = 16.0)
                val recipe = assertNotNull(RecipeRegistry.builtIn("F1"))
                val base = fixture.plan(recipe, DjLevel.FESTIVAL)
                val entry = base.frozenEntryMs / 1000.0
                val move = Vc108Choreography(technique, approachSeconds = 8.0, melodySwap = true,
                    incomingLoopStartSec = entry.takeIf { teaser },
                    incomingLoopEndSec = (entry + 4.0).takeIf { teaser },
                    incomingLoopStartMixSec = 8.0.takeIf { teaser },
                    incomingLoopReleaseMixSec = 16.0.takeIf { teaser })
                val plan = base.copy(swapDownbeatMs = base.frozenExitMs + 28_000,
                    recipeParams = base.recipeParams + ("clubEngine" to 1.0), choreography = move)
                val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
                val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe,
                    plan, geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
                val lane = assertNotNull(script.vc108Rack).outgoing.lanes.single { it.kind == Vc109LaneKind.LR4_HIGH_MID_GAIN }
                val probe = 24.0
                val index = lane.timesSec.indexOfLast { it <= probe }.coerceAtMost(lane.values.lastIndex - 1)
                val fraction = (probe - lane.timesSec[index]) / (lane.timesSec[index + 1] - lane.timesSec[index])
                val gain = lane.values[index] + (lane.values[index + 1] - lane.values[index]) * fraction
                assertEquals(1.0, gain, 1e-6,
                    "Keep the outgoing melody until the incoming drop attack, with or without a teaser")
                val outFader = script.envelopes.single { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.GAIN }
                assertEquals(0f, outFader.values.last(), "Outgoing body must still retire cleanly by release")
            }
        }
    }

    @Test fun dropSwapIncomingGainFollowsAudibleStartNotTeaserRelease() {
        for (teaser in listOf(true, false)) for (nativeDrop in listOf(false, true)) {
            val fixture = CanonicalFixture(release = 32.0, hold = 16.0)
            val recipe = assertNotNull(RecipeRegistry.builtIn("F1"))
            val base = fixture.plan(recipe, DjLevel.FESTIVAL)
            val entry = base.frozenEntryMs / 1000.0
            val move = Vc108Choreography(DjTechnique.DROP_SWAP, approachSeconds = 8.0,
                nativeDrop = nativeDrop, beatMatched = !nativeDrop,
                incomingLoopStartSec = entry.takeIf { teaser },
                incomingLoopEndSec = (entry + 4.0).takeIf { teaser },
                incomingLoopStartMixSec = 8.0.takeIf { teaser },
                incomingLoopReleaseMixSec = 16.0.takeIf { teaser })
            val plan = base.copy(swapDownbeatMs = base.frozenExitMs + 28_000,
                recipeParams = base.recipeParams + ("clubEngine" to 1.0), choreography = move)
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe,
                plan, geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
            val lane = script.envelopes.single { it.deck == DeckTarget.IN && it.kind == EnvelopeKind.GAIN }
            val audibleStart = if (teaser) 8.0 else 16.0
            assertTrue(lane.timesSec.zip(lane.values).filter { it.first <= audibleStart }.all { it.second == 0f },
                "The incoming deck must stay silent before its physical start")
            val buildup = lane.timesSec.zip(lane.values).filter { it.first >= audibleStart && it.first < 28.0 }
            assertTrue(buildup.zipWithNext().all { (a, b) -> b.second >= a.second },
                "A drop-swap buildup must not fade back to zero at teaser release: $buildup")
            assertTrue(ChoreoGuard.evaluateLaneAt(lane, 27.75) < 1f)
            val atStrike = ChoreoGuard.evaluateLaneAt(lane, 28.0)
            assertTrue(atStrike in 0.65f..1f, "Drop-swap must land with impact at strike: $atStrike")
            assertEquals(1f, lane.values.last(), "Drop-swap must reach unity by release")
        }
    }

    @Test fun measuredIncomingCorrectionsLargerThanTwentyMsKeepAdvancingKnots() {
        val fixture = CanonicalFixture(release = 32.0, hold = 12.0)
        val recipe = assertNotNull(RecipeRegistry.builtIn("C2"))
        for (nudge in listOf(-75.0, 35.0, 75.0)) {
            val plan = fixture.plan(recipe).copy(recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 12.0),
                choreography = Vc108Choreography(DjTechnique.HALF_DOUBLE_TIME_LOCK,
                    approachSeconds = 12.0, incomingSourceNudgeMs = nudge))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val advancing = geometry.inbound.knotFrames.zip(geometry.inbound.knotPositions).filter { it.first >= 12.0 * fixture.sr }
            assertTrue(advancing.zipWithNext().all { (a, b) -> b.first > a.first && b.second > a.second })
            val compiled = RecipeInterpreter.compileFrozen(recipe, plan, geometry,
                fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$nudge: $compiled")
        }
    }

    @Test fun realStemShuffleRetainsTheBedUntilDistinctAudibleLayerExchanges() {
        val fixture = CanonicalFixture()
        val technique = DjTechnique.STAGGERED_STEM_SHUFFLE
        val recipe = assertNotNull(RecipeRegistry.builtIn(assertNotNull(technique.festivalRecipeId)))
        val plan = fixture.plan(recipe, DjLevel.FESTIVAL).copy(recipeParams = mapOf("clubEngine" to 1.0),
            choreography = Vc108Choreography(technique, melodySwap = true, bassSwap = true))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val stems = DeckTarget.entries.flatMap { deck ->
            val region = fixture.region(deck, geometry)
            StemKind.entries.map { kind -> StemRegionRef(deck, kind, region.trackId, region.startMs, region.endMs, sampleRateHz = fixture.sr) }
        }
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry), stems)).value
        val outgoing = script.envelopes.filter { it.deck == DeckTarget.OUT }
        val drums = outgoing.single { it.kind == EnvelopeKind.STEM_DRUMS }
        val other = outgoing.single { it.kind == EnvelopeKind.STEM_OTHER }
        assertEquals(1f, other.values.first())
        assertTrue(other.timesSec[1] > plan.overlapDurationMs / 2_000.0,
            "Muting OTHER at 20ms erased the only accompaniment in a beatless source")
        assertTrue(drums.timesSec[1] < other.timesSec[1], "Stems must exchange at different musical stages")
    }

    @Test fun repairedBassOwnershipAndZeroStrikeKeepCanonicalSpliceNeutral() {
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("S4"))
        for (owner in DeckTarget.entries) {
            val move = Vc108Choreography(DjTechnique.BREATH_CROSSFADE, soleBassOwner = owner)
            val plan = fixture.plan(recipe).copy(swapDownbeatMs = fixture.plan(recipe).frozenExitMs,
                choreography = move, recipeParams = mapOf("clubEngine" to 1.0))
            val curves = ClubEngineCurves(plan, move)
            assertTrue(curves.rackLanes(DeckTarget.OUT).all { it.values.first() == 1f },
                "Repair must not cut the outgoing spectrum at the frozen splice")
            assertTrue(curves.rackLanes(DeckTarget.IN).all { it.values.last() == 1f },
                "Temporary sole-bass ownership must release before player handover")
        }
    }

    @Test
    fun gracefulVocalReleaseCompilesWithTwoStemAndSplitTimeline() {
        for (loop in listOf(false, true)) {
            val fixture = CanonicalFixture(outLoop = loop)
            val recipe = assertNotNull(RecipeRegistry.builtIn(if (loop) "F_LOOP_CARRY" else "C3"))
            val out = fixture.region(DeckTarget.OUT)
            val stems = listOf(StemKind.VOCALS, StemKind.OTHER).map { kind ->
                StemRegionRef(out.deck, kind, out.trackId, out.startMs, out.endMs, sampleRateHz = fixture.sr)
            }
            val finish = 7_100L
            val move = if (loop) DjTechnique.SPLIT_TIMELINE_LOOP_CARRY_V2 else DjTechnique.ACAPELLA_RIDE
            val plan = fixture.plan(recipe).copy(choreography = Vc108Choreography(move,
                vocalFinishOffsetMs = finish, requiresVocalStem = true,
                bedCarry = InstrumentalBedCarry(0, 16).takeIf { loop }),
                recipeParams = mapOf("clubEngine" to 1.0))
            val result = RecipeInterpreter.compileFrozen(recipe, plan, fixture.geometry, out,
                fixture.region(DeckTarget.IN), stems)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(result, "$move: $result").value
            val rack = assertNotNull(script.vc108Rack)
            assertNull(script.vc105Rack)
            assertEquals(finish * fixture.sr / 1000, rack.vocalReleaseEndFrame)
            assertEquals(move, script.archetypeTechnique)
            assertTrue(rack.outgoing.echoReturn > 0f)
            assertEquals(loop, script.renderGeometry!!.out.loopEndFrame > script.renderGeometry.out.loopStartFrame)
            assertTrue(script.envelopes.none { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.STEM_VOCALS })
        }
    }

    @Test
    fun allEightFlagshipMovesCompileWithoutStemsAndDriveTheNativeRack() {
        val moves = DjTechnique.entries.filter { it.festivalRecipeId != null }
        assertEquals(8, moves.size)
        val signatures = mutableSetOf<String>()
        for (move in moves) {
            val fixture = CanonicalFixture()
            val recipe = assertNotNull(RecipeRegistry.builtIn(assertNotNull(move.festivalRecipeId)))
            val plan = fixture.plan(recipe, DjLevel.FESTIVAL).copy(recipeParams = mapOf("clubEngine" to 1.0,
                "beatRollSafe" to 1.0),
                choreography = Vc108Choreography(move, bassSwap = true, deckBAutoTrimDb = -7f,
                    echoBeats = if (move == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE) .75f else 1f,
                    bedCarry = InstrumentalBedCarry(0, 16).takeIf { move == DjTechnique.SPLIT_TIMELINE_LOOP_CARRY_V2 }))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val outcome = RecipeInterpreter.compileFrozen(recipe, plan, geometry, fixture.region(DeckTarget.OUT, geometry),
                fixture.region(DeckTarget.IN, geometry), useNoStemVariant = true)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(outcome, "$move: $outcome").value
            val rack = assertNotNull(script.vc108Rack)
            assertEquals(move, script.archetypeTechnique)
            assertTrue(rack.unified)
            assertEquals(-7f, rack.deckBAutoTrimDb)
            assertEquals(16.0, rack.postHandoverTrimGlideSec)
            assertNull(rack.outgoing.bandGains)
            assertTrue(script.envelopes.none { it.kind == EnvelopeKind.LOW_DB })
            for ((target, deck) in listOf(DeckTarget.OUT to rack.outgoing, DeckTarget.IN to rack.incoming)) {
                assertTrue(deck.lanes.map { it.kind.nativeId }.containsAll(listOf(20, 21, 22, 23)))
                val hasActiveRack = deck.lanes.any { it.values.toSet().size > 1 }
                val hasActiveFilter = script.envelopes.any { it.deck == target && it.kind != EnvelopeKind.GAIN && it.values.toSet().size > 1 }
                assertTrue(hasActiveRack || hasActiveFilter, "$move $target needs executable DSP automation")
            }
            val tension = move in setOf(DjTechnique.DROP_SWAP, DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE,
                DjTechnique.DOUBLE_DROP)
            assertEquals(tension, rack.outgoing.riserImpactEnabled)
            assertEquals(tension, rack.outgoing.lanes.any { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL && it.values.any { gain -> gain > 0 } })
            signatures += listOf(script.envelopes, rack.outgoing.lanes, script.fxParams.roll,
                rack.outgoing.splitTimelineLoopCarry, rack.outgoing.echoBeats).toString()
            val flat = script.copy(
                envelopes = script.envelopes.filter { it.kind == EnvelopeKind.GAIN },
                vc108Rack = rack.copy(
                    outgoing = rack.outgoing.copy(lanes = rack.outgoing.lanes.map { it.copy(values = it.values.map { 1f }) }),
                    incoming = rack.incoming.copy(lanes = rack.incoming.lanes.map { it.copy(values = it.values.map { 1f }) }),
                ),
            )
            val flatRefusal = assertIs<MixOutcome.Refused>(ScriptExecutionGuard.validate(flat), "$move must reject a unity stub")
            assertEquals("forbidden_flat_rack", flatRefusal.detail)
            assertEquals(if (move == DjTechnique.LOOP_ROLL_DROP_SLAM) listOf(4.0, 2.0, 1.0, .5) else
                if (move == DjTechnique.SPLIT_TIMELINE_LOOP_CARRY_V2) listOf(16.0) else null, script.fxParams.roll?.scheduleBeats)
        }
        assertEquals(8, signatures.size, "Every flagship needs distinct executable automation")
    }

    @Test
    fun universalBansAndUnguardedRackRefusalsRemainIndependentOfEnergy() {
        for (level in DjLevel.entries) {
            for (id in listOf("F2", "F7", "F9")) {
                assertNotNull(ForbiddenFxGuard.modeRefusal(level, id))
            }
            // The hard echo-out is unwanted in Festival only.
            assertEquals(level == DjLevel.FESTIVAL, ForbiddenFxGuard.modeRefusal(level, "S4") != null)
            for ((id, move) in listOf("S1" to DjTechnique.VELVET_BLEND, "C2" to DjTechnique.DUB_ECHO_FREEZE)) {
                assertNull(ForbiddenFxGuard.modeRefusal(level, id))
                val script = CanonicalFixture().script().copy(djLevel = level, recipeId = id, archetypeTechnique = move)
                val refused = assertIs<MixOutcome.Refused>(ScriptExecutionGuard.validate(script))
                assertEquals("forbidden_unguarded_rack", refused.detail)
            }
            assertNull(ForbiddenFxGuard.modeRefusal(level, "S5"))
        }
    }

    @Test
    fun tempoBridgeFreezesOutgoingRateAndNativeIncomingRateBeforeCompilation() {
        val fixture = CanonicalFixture(release = 32.0, hold = 12.0)
        val move = DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE
        val recipe = assertNotNull(RecipeRegistry.builtIn(move.trueDjRecipeId))
        val original = fixture.plan(recipe, DjLevel.CLUB)
        val plan = original.copy(recipeParams = original.recipeParams + ("clubEngine" to 1.0),
            choreography = Vc108Choreography(move, approachSeconds = 12.0, outgoingRate = 84.0 / 86.0,
                echoBeats = .75f, beatMatched = true, harmonicWash = true))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val outcome = RecipeInterpreter.compileFrozen(recipe, plan, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry), useNoStemVariant = true)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(outcome, outcome.toString()).value
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(.75f, rack.outgoing.echoBeats)
        assertTrue(rack.truePeakLimiter)
        val ramp = assertNotNull(rack.outgoing.tempoRamp)
        assertEquals(0L, ramp.startFrame)
        assertEquals(12L * fixture.sr, ramp.endFrame)
        val incoming = geometry.inbound
        assertEquals(incoming.knotPositions.first(), incoming.knotPositions[1])
        assertEquals(incoming.knotFrames.last() - ramp.endFrame,
            incoming.knotPositions.last() - incoming.knotPositions.first(), .0001)
        val rampKnot = geometry.out.knotFrames.indexOf(ramp.endFrame.toDouble())
        val atRampEnd = geometry.out.knotPositions[rampKnot]
        assertEquals(geometry.out.knotPositions.first() + ramp.endFrame * (1 + 84.0 / 86.0) / 2,
            atRampEnd, .0001)
        assertEquals(84.0 / 86.0, (geometry.out.knotPositions.last() - atRampEnd) /
            (geometry.out.knotFrames.last() - ramp.endFrame), .0001)
    }

    @Test
    fun jitteryTrackedBeatsStayWithinFiveMsWithoutSteppedRates() {
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val plan = fixture.plan(recipe).copy(recipeParams = mapOf("clubEngine" to 1.0),
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true))
        val out = fixture.geometry.out
        val sr = fixture.sr.toDouble()
        val frames = (0..32).map { it * .5 * sr } + out.knotFrames.last()
        val positions = frames.mapIndexed { index, frame ->
            val jitter = if (index in 1..31) {
                .008 * sin(PI * index / 32) + if (index % 2 == 0) .0035 else -.0035
            } else 0.0
            out.knotPositions.first() + frame + jitter * sr
        }
        val raw = fixture.geometry.copy(out = out.copy(knotFrames = frames, knotPositions = positions, trackedBeatKnots = true))
        val frozen = RecipeInterpreter.freezeVc108DeckRates(plan, raw, fixture.sr).out
        assertEquals(frames, frozen.knotFrames)
        assertEquals(positions.first(), frozen.knotPositions.first(), 1e-7)
        assertEquals(positions[32], frozen.knotPositions[32], 1e-7)
        assertTrue(positions.zip(frozen.knotPositions).all { (tracked, fitted) -> abs(tracked - fitted) <= .005 * sr + 1e-7 })
        val rates = (1..32).map { (frozen.knotPositions[it] - frozen.knotPositions[it - 1]) / (frames[it] - frames[it - 1]) }
        assertTrue(rates.zipWithNext().all { (a, b) -> abs(b - a) <= .002 + 1e-9 })
    }

    @Test
    fun legacyTempoGlidesRetainTheExactSoloApproachAndSettleIntegral() {
        val fixture = CanonicalFixture(hold = 4.0)
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val move = Vc108Choreography(DjTechnique.PHRASE_BLEND, outgoingRate = 1.024, approachSeconds = 4.0,
            incomingRate = .98, tempoGlide = SharedTempoGlide(120.0, 1.024, .98, 4.0, 1.0), beatMatched = true)
        val plan = fixture.plan(recipe, DjLevel.CLUB).let {
            it.copy(recipeParams = it.recipeParams + ("clubEngine" to 1.0), choreography = move)
        }
        fun withSamples(deck: DeckRenderSetupV1, seconds: List<Double>, hold: Double = 0.0): DeckRenderSetupV1 {
            val frames = (deck.knotFrames + seconds.map { it * fixture.sr }).distinct().sorted()
            val positions = frames.map { deck.knotPositions.first() + (it - hold * fixture.sr).coerceAtLeast(0.0) }
            return deck.copy(knotFrames = frames, knotPositions = positions)
        }
        val raw = fixture.geometry.copy(out = withSamples(fixture.geometry.out, listOf(1.0, 2.0, 3.0)),
            inbound = withSamples(fixture.geometry.inbound, listOf(16.25, 16.5, 16.75), hold = fixture.hold))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, raw, fixture.sr)
        val outcome = RecipeInterpreter.compileFrozen(recipe, plan, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))
        val compiled = assertIs<MixOutcome.Ok<TransitionScriptV1>>(outcome, outcome.toString()).value
        val rack = assertNotNull(compiled.vc108Rack)
        for ((deck, ramp) in listOf(geometry.out to assertNotNull(rack.outgoing.tempoRamp),
            geometry.inbound to assertNotNull(rack.incoming.tempoRamp))) {
            assertTrue(ramp.sCurve)
            val from = ramp.startFrame.toDouble()
            val duration = (ramp.endFrame - ramp.startFrame).toDouble()
            val startPosition = deck.knotPositions[deck.knotFrames.indexOf(from)]
            val delta = ramp.endRate - ramp.startRate
            for (u in listOf(0.0, .25, .5, .75, 1.0)) {
                val expected = startPosition + duration * (ramp.startRate * u + delta * (u * u * u - .5 * u * u * u * u))
                assertEquals(expected, deck.knotPositions[deck.knotFrames.indexOf(from + duration * u)], 1.0)
            }
            for ((u, rate) in listOf(0.0 to ramp.startRate, 1.0 to ramp.endRate)) {
                assertEquals(rate, TempoGlideCurve.rate(ramp.startRate, ramp.endRate, u - .00001), 1e-8)
                assertEquals(rate, TempoGlideCurve.rate(ramp.startRate, ramp.endRate, u + .00001), 1e-8)
            }
        }
    }

    @Test fun sharedBlendClockCompilesIntegralKnotsAndNativeIncomingLanding() {
        val fixture = CanonicalFixture(hold = 4.0)
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val clock = com.music.bitchord.djmix.core.contracts.BlendTempoClock(4.0, 16.0, 128.0 / 124.0, 124.0 / 128.0)
        val move = Vc108Choreography(DjTechnique.PHRASE_BLEND, outgoingRate = clock.outgoingEndRate,
            incomingRate = clock.incomingStartRate, beatMatched = true, blendTempoClock = clock,
            tempoGlide = SharedTempoGlide(126.0, clock.outgoingEndRate, clock.incomingStartRate, 0.0, 0.0))
        val plan = fixture.plan(recipe, DjLevel.CLUB).let {
            it.copy(recipeParams = it.recipeParams + ("clubEngine" to 1.0), choreography = move)
        }
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        for ((target, deck) in listOf(DeckTarget.OUT to geometry.out, DeckTarget.IN to geometry.inbound)) {
            for (index in deck.knotFrames.indices) assertEquals(
                deck.knotPositions.first() + clock.advance(target, deck.knotFrames[index] / fixture.sr) * fixture.sr,
                deck.knotPositions[index], 1.0)
            assertFalse(deck.trackedBeatKnots)
        }
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
        val rack = assertNotNull(script.vc108Rack)
        assertNull(rack.outgoing.tempoRamp, "native must consume the same integral knots, including event corrections")
        assertNull(rack.incoming.tempoRamp, "B is already native at release")
        val releaseFrame = 16.0 * fixture.sr
        val incoming = geometry.inbound
        val index = incoming.knotFrames.indexOf(releaseFrame)
        assertTrue(index >= 0)
        assertEquals(incoming.knotFrames.last() - releaseFrame,
            incoming.knotPositions.last() - incoming.knotPositions[index], 1.0)

        for (excluded in listOf(move.copy(outgoingLoopStartSec = 60.0, outgoingLoopEndSec = 64.0),
            move.copy(incomingLoopStartSec = 4.0, incomingLoopEndSec = 8.0),
            move.copy(technique = DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE))) {
            val legacy = plan.copy(choreography = excluded.copy(blendTempoClock = null))
            val unchanged = RecipeInterpreter.freezeVc108DeckRates(plan.copy(choreography = excluded), fixture.geometry, fixture.sr)
            assertEquals(RecipeInterpreter.freezeVc108DeckRates(legacy, fixture.geometry, fixture.sr), unchanged)
        }
    }

    @Test fun harmonicRiserGateRetiresBeforeStrikeEvenOnShortHold() {
        for (holdSec in listOf(15.20, 15.80)) {
            val fixture = CanonicalFixture(release = 20.0, hold = holdSec)
            val recipe = assertNotNull(RecipeRegistry.builtIn(DjTechnique.HARMONIC_RISER.trueDjRecipeId))
            val base = fixture.plan(recipe, DjLevel.FESTIVAL)
            val plan = base.copy(
                mixEnergy = 100,
                swapDownbeatMs = base.frozenExitMs + 16_000,
                recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to holdSec),
                choreography = Vc108Choreography(DjTechnique.HARMONIC_RISER),
            )
            val curves = ClubEngineCurves(plan, assertNotNull(plan.choreography))
            val gate = curves.creativeFxLanes().singleOrNull { it.kind == EnvelopeKind.GATE_DEPTH }
            if (holdSec == 15.20) assertNotNull(gate) else assertNull(gate)
            if (gate != null) {
                assertTrue(gate.timesSec.zipWithNext().all { (a, b) -> a < b }, gate.timesSec.toString())
                assertTrue(gate.timesSec.last() < curves.strike)
                assertEquals(0f, gate.values.last())
            }
        }
    }

    @Test fun harmonicRiserRollDoesNotStopDryOnDownbeatWhileSlamDoes() {
        val fixture = CanonicalFixture(release = 20.0, hold = 8.0)
        for (technique in listOf(DjTechnique.HARMONIC_RISER, DjTechnique.LOOP_ROLL_DROP_SLAM)) {
            val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
            val base = fixture.plan(recipe, DjLevel.FESTIVAL)
            val plan = base.copy(
                mixEnergy = 100,
                swapDownbeatMs = base.frozenExitMs + 16_000,
                recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 8.0, "beatRollSafe" to 1.0),
                choreography = Vc108Choreography(technique),
            )
            val roll = assertNotNull(ClubEngineCurves(plan, assertNotNull(plan.choreography)).loopFx())
            assertEquals(technique == DjTechnique.LOOP_ROLL_DROP_SLAM, roll.stopOnDownbeat, technique.name)
        }
    }

    @Test fun flangerLanesSerializeWithNativeIdsAndBoundedValues() {
        assertEquals(listOf(27, 28, 29), listOf(Vc109LaneKind.FLANGER_LANE_WET, Vc109LaneKind.FLANGER_LANE_FEEDBACK,
            Vc109LaneKind.FLANGER_LANE_PERIOD).map { it.nativeId })
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("C5"))
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        val flangerLanes = listOf(
            Vc109AutomationLane(Vc109LaneKind.FLANGER_LANE_WET, listOf(0.0, 1.0, 2.0), listOf(0f, 0.55f, 0f)),
            Vc109AutomationLane(Vc109LaneKind.FLANGER_LANE_FEEDBACK, listOf(0.0, 2.0), listOf(0.45f, 0.72f)),
            Vc109AutomationLane(Vc109LaneKind.FLANGER_LANE_PERIOD, listOf(0.0, 1.0, 2.0), listOf(4f, 4f, 2f)),
        )
        val plan = base.copy(recipeParams = base.recipeParams + ("clubEngine" to 1.0),
            choreography = Vc108Choreography(DjTechnique.LOOP_EXTEND_RIDE, bassSwap = true, flangerLanes = flangerLanes))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(listOf(27, 28, 29), rack.outgoing.lanes.filter { it.kind.name.startsWith("FLANGER_LANE_") }.map { it.kind.nativeId })
        val withFlanger = script
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(withFlanger, plan))
        val json = Json { encodeDefaults = true }
        val encoded = json.encodeToString(TransitionScriptV1.serializer(), withFlanger)
        assertTrue(encoded.contains("FLANGER_LANE_WET") && encoded.contains("FLANGER_LANE_FEEDBACK") &&
            encoded.contains("FLANGER_LANE_PERIOD"))
        val decoded = json.decodeFromString(TransitionScriptV1.serializer(), encoded)
        val lanes = assertNotNull(decoded.vc108Rack).outgoing.lanes.filter { it.kind.name.startsWith("FLANGER_LANE_") }
        assertEquals(listOf(27, 28, 29), lanes.map { it.kind.nativeId })
        val bad = withFlanger.copy(vc108Rack = rack.copy(outgoing = rack.outgoing.copy(lanes = rack.outgoing.lanes +
            Vc109AutomationLane(Vc109LaneKind.FLANGER_LANE_FEEDBACK, listOf(0.0, 2.0), listOf(0.45f, 0.73f)))))
        val refused = assertIs<MixOutcome.Refused>(ScriptExecutionGuard.validateFrozen(bad, plan))
        assertEquals("clubengine_automation_values", refused.detail)
        val badWet = withFlanger.copy(vc108Rack = rack.copy(outgoing = rack.outgoing.copy(lanes = rack.outgoing.lanes +
            Vc109AutomationLane(Vc109LaneKind.FLANGER_LANE_WET, listOf(0.0, 2.0), listOf(0.1f, 0f)))))
        assertEquals("clubengine_automation_values",
            assertIs<MixOutcome.Refused>(ScriptExecutionGuard.validateFrozen(badWet, plan)).detail)
    }
}
