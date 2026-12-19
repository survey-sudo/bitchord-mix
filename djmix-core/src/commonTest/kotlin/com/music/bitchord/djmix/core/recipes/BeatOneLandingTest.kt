package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc108FilterMode
import com.music.bitchord.djmix.core.contracts.Vc108RackConfig
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BeatOneLandingTest {
    @Test
    fun dropsExchangeBodyAcrossBeatOneInsteadOfZappingToUnity() {
        for (energy in listOf(0, 25, 50, 75, 100)) for (technique in listOf(
            DjTechnique.DROP_SWAP, DjTechnique.RISER_BUILD_DROP, DjTechnique.LOOP_ROLL_DROP_SLAM,
            DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE, DjTechnique.DOUBLE_DROP,
        )) {
            val fixture = CanonicalFixture(release = 16.0, hold = 13.5)
            val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
            val move = Vc108Choreography(technique, nativeDrop = technique != DjTechnique.DOUBLE_DROP)
            val base = fixture.plan(recipe, DjLevel.SUBTLE)
            val plan = base.copy(mixEnergy = energy, swapDownbeatMs = base.frozenExitMs + 14_000,
                choreography = move, recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0, "beatRollSafe" to 1.0))
            val curves = ClubEngineCurves(plan, move)
            val fader = curves.fader(DeckTarget.IN)
            val outFader = curves.fader(DeckTarget.OUT)
            val lowPass = assertNotNull(curves.filterLane(DeckTarget.IN))
            if (technique == DjTechnique.DOUBLE_DROP) {
                assertEquals(1f, ChoreoGuard.evaluateLaneAt(fader, curves.strike), 1e-5f)
                assertEquals(20000f, ChoreoGuard.evaluateLaneAt(lowPass, curves.strike), 1f)
            } else {
                assertTrue(ChoreoGuard.evaluateLaneAt(fader, curves.strike) in 0.63f..0.81f)
                assertEquals(12000f, ChoreoGuard.evaluateLaneAt(lowPass, curves.strike))
            }
            assertEquals(1f, ChoreoGuard.evaluateLaneAt(fader, curves.arrivalEnd))
            assertEquals(20000f, ChoreoGuard.evaluateLaneAt(lowPass, curves.arrivalEnd))
            assertEquals(1f, outFader.values[outFader.timesSec.indexOf(curves.arrivalStart)])
            assertTrue(curves.strike - curves.arrivalStart >= curves.beat)
            assertTrue(ChoreoGuard.evaluateLaneAt(outFader, curves.strike + curves.beat) > .1f)
            val outgoingCutoff = ChoreoGuard.evaluateLaneAt(assertNotNull(curves.filterLane(DeckTarget.OUT)), curves.strike)
            if (technique == DjTechnique.RISER_BUILD_DROP || technique == DjTechnique.DOUBLE_DROP) {
                // Both moves clear low-end kick/sub masking cleanly by beat 1 without hollowing mids.
                assertTrue(outgoingCutoff in 260f..420f, "$technique strike HPF: $outgoingCutoff")
            } else if (curves.nativeBridge) {
                // Wide-BPM bridges sweep A's sub/bass out over their last beats; a ballad keeps its warm body.
                assertTrue(outgoingCutoff in 220f..560f, "$technique/$energy bridge strike HPF: $outgoingCutoff")
            } else assertEquals(20f, outgoingCutoff, "$technique must retain its own filter gesture")
            assertTrue(fader.timesSec.zip(fader.values).count { (time, gain) ->
                time in curves.arrivalStart..curves.strike && gain in 0.01f..0.99f
            } >= 8)
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val compiled = RecipeInterpreter.compileFrozen(recipe, plan, geometry,
                fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry), useNoStemVariant = true)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$technique/$energy: $compiled").value
            val rack = assertNotNull(script.vc108Rack)
            assertEquals(Vc108FilterMode.HPF, rack.outgoing.filterMode)
            assertEquals(Vc108FilterMode.LPF24, rack.incoming.filterMode)
            if (technique == DjTechnique.DOUBLE_DROP) {
                assertTrue(outFader.values[outFader.timesSec.indexOf(curves.strike)] >= .7f)
                assertEquals((curves.strike * fixture.sr).roundToLong(), rack.outgoing.riserImpactFrame)
                val riser = rack.outgoing.lanes.single { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
                assertEquals(.22f + .16f * energy / 100f, riser.values.max(), 1e-6f)
                assertEquals(.05f, riser.values[riser.timesSec.indexOf(curves.strike)])
            }
        }
    }

    @Test
    fun unmatchedDropSwapGetsItsBarRunwayWithoutLosingBeatOneImpact() {
        val fixture = CanonicalFixture(release = 16.091)
        val recipe = assertNotNull(RecipeRegistry.builtIn("F1"))
        val base = fixture.plan(recipe, DjLevel.CLUB)
        val inBeat = 0.5707661287688913
        val strikeMs = 15_520L
        val holdSec = strikeMs / 1000.0 - 4 * inBeat
        val move = Vc108Choreography(DjTechnique.DROP_SWAP, nativeDrop = true, beatMatched = false)
        val plan = base.copy(
            swapDownbeatMs = base.frozenExitMs + strikeMs,
            overlapDurationMs = 16_091,
            barDurationMs = 1940,
            recipeParams = mapOf("clubEngine" to 1.0, "incomingBeatSec" to inBeat, "incomingHoldSec" to holdSec),
            choreography = move,
        )
        val curves = ClubEngineCurves(plan, move)
        val b = curves.fader(DeckTarget.IN)
        val a = curves.fader(DeckTarget.OUT)
        val lpf = assertNotNull(curves.filterLane(DeckTarget.IN))
        fun at(lane: com.music.bitchord.djmix.core.contracts.EnvelopeLane, t: Double) =
            ChoreoGuard.evaluateLaneAt(lane, t)

        assertEquals(holdSec, curves.arrivalStart, 1e-6)
        assertTrue(curves.strike - curves.arrivalStart >= 3 * curves.beat)
        assertTrue(at(b, curves.arrivalStart) < .02f)
        assertTrue(at(b, curves.strike - 2 * curves.beat) > .25f, "B must climb before the last two beats")
        val preStrike = at(b, curves.strike - curves.beat)
        val atStrike = at(b, curves.strike)
        assertTrue(atStrike in .70f.. .81f, "strike impact must remain: $atStrike")
        assertTrue(atStrike - preStrike < .20f, "one-beat cliff: ${atStrike - preStrike}")
        assertEquals(1f, at(a, curves.arrivalStart), 1e-4f)
        assertTrue(at(a, curves.strike) in .55f.. .65f, "A must yield inside the runway: ${at(a, curves.strike)}")
        assertEquals(1f, at(b, curves.arrivalEnd), 1e-4f)
        assertEquals(0f, at(a, curves.arrivalEnd), 1e-4f)
        assertEquals(12000f, at(lpf, curves.strike), 1f)
        assertEquals(20000f, at(lpf, curves.arrivalEnd), 1f)
        assertTrue(at(lpf, curves.strike - curves.beat) > 8500f, "filter opens across the runway")
    }

    @Test
    fun unmatchedRiserBuildDropGetsItsBarRunwayWithoutLosingBeatOneImpact() {
        val fixture = CanonicalFixture(release = 9.054)
        val recipe = assertNotNull(RecipeRegistry.builtIn("F1"))
        val base = fixture.plan(recipe, DjLevel.CLUB)
        val inBeat = 0.33416667373700903
        val strikeMs = 8_720L
        val holdSec = strikeMs / 1000.0 - 4 * inBeat
        val move = Vc108Choreography(DjTechnique.RISER_BUILD_DROP, nativeDrop = true, beatMatched = false, harmonicWash = true)
        val plan = base.copy(
            mixEnergy = 59,
            swapDownbeatMs = base.frozenExitMs + strikeMs,
            overlapDurationMs = 9_054,
            barDurationMs = 2_180,
            recipeParams = mapOf("clubEngine" to 1.0, "incomingBeatSec" to inBeat, "incomingHoldSec" to holdSec),
            choreography = move,
        )
        val curves = ClubEngineCurves(plan, move)
        val b = curves.fader(DeckTarget.IN)
        val a = curves.fader(DeckTarget.OUT)
        val lpf = assertNotNull(curves.filterLane(DeckTarget.IN))
        val outHpf = assertNotNull(curves.filterLane(DeckTarget.OUT))
        fun at(lane: com.music.bitchord.djmix.core.contracts.EnvelopeLane, t: Double) =
            ChoreoGuard.evaluateLaneAt(lane, t)

        assertTrue(!curves.nativeBridge, "RISER_BUILD_DROP stays off nativeBridge")
        assertEquals(holdSec, curves.arrivalStart, 1e-6)
        assertTrue(curves.strike - curves.arrivalStart >= 4 * inBeat - 1e-6)
        assertTrue(at(b, curves.arrivalStart) < .02f)
        assertTrue(at(b, curves.strike - 2 * inBeat) > .25f, "B must climb before the final half-bar")
        val preStrike = at(b, curves.strike - inBeat)
        val atStrike = at(b, curves.strike)
        assertTrue(atStrike in .70f.. .81f, "strike impact must remain: $atStrike")
        assertTrue(atStrike - preStrike < .20f, "one-beat cliff: ${atStrike - preStrike}")
        assertEquals(1f, at(a, curves.arrivalStart), 1e-4f)
        assertTrue(at(a, curves.strike) in .55f.. .65f, "A must yield inside the runway: ${at(a, curves.strike)}")
        assertEquals(1f, at(b, curves.arrivalEnd), 1e-4f)
        assertEquals(0f, at(a, curves.arrivalEnd), 1e-4f)
        assertEquals(12000f, at(lpf, curves.strike), 1f)
        assertEquals(20000f, at(lpf, curves.arrivalEnd), 1f)
        assertTrue(at(lpf, curves.strike - inBeat) > 8500f, "filter opens across the runway")
        assertEquals(320f, at(outHpf, curves.strike), 1f)
    }

    @Test
    fun unmatchedNativeMuffleStartsItsRevealAtTheAvailableCueWithoutMovingTheStrike() {
        val fixture = CanonicalFixture(release = 19.584)
        val base = fixture.plan()
        val inBeat = 0.7150000000000034
        val holdSec = 18.154
        val strikeMs = 18_869L
        val move = Vc108Choreography(DjTechnique.MUFFLE_FILTER_OPEN, nativeDrop = true, beatMatched = false)
        val plan = base.copy(
            swapDownbeatMs = base.frozenExitMs + strikeMs,
            overlapDurationMs = 19_584,
            barDurationMs = 2_359,
            recipeParams = mapOf("clubEngine" to 1.0, "incomingBeatSec" to inBeat, "incomingHoldSec" to holdSec),
            choreography = move,
        )
        val curves = ClubEngineCurves(plan, move)
        val b = curves.fader(DeckTarget.IN)
        val lpf = assertNotNull(curves.filterLane(DeckTarget.IN))
        fun at(lane: com.music.bitchord.djmix.core.contracts.EnvelopeLane, t: Double) =
            ChoreoGuard.evaluateLaneAt(lane, t)

        assertEquals(strikeMs / 1000.0, curves.strike, 1e-6)
        assertEquals(holdSec, curves.arrivalStart, 1e-6)
        assertTrue(curves.arrivalStart < curves.strike - curves.beat, "reveal uses available cue time")
        assertTrue(at(b, curves.strike - curves.beat) > .02f, "B is audible before the last outgoing beat")
        assertEquals(.74f, at(b, curves.strike), .01f, "downbeat impact is preserved")
        assertEquals(12000f, at(lpf, curves.strike), 1f)
        assertEquals(20000f, at(lpf, curves.arrivalEnd), 1f)
        assertEquals(1800f, at(lpf, holdSec), 1f)

        val controlMove = move.copy(beatMatched = true)
        val controlPlan = plan.copy(choreography = controlMove)
        val control = ClubEngineCurves(controlPlan, controlMove)
        val controlB = control.fader(DeckTarget.IN)
        val controlLpf = assertNotNull(control.filterLane(DeckTarget.IN))
        assertEquals(control.strike - control.beat, control.arrivalStart, 1e-6)
        assertEquals(0f, at(controlB, holdSec), 1e-4f)
        assertEquals(450f, at(controlLpf, holdSec), 1f)
        assertEquals(1800f, at(controlLpf, control.arrivalStart), 1f)
        assertEquals(.74f, at(controlB, control.strike), .01f)
        assertEquals(12000f, at(controlLpf, control.strike), 1f)
    }

    @Test
    fun hookTeaseCompilesAQualifiedIncomingLoopWithoutLegacyRoll() {
        val fixture = CanonicalFixture(release = 16.0)
        val recipe = assertNotNull(RecipeRegistry.builtIn("C8"))
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        val deck = fixture.geometry.inbound
        val loopStart = deck.regionStartSec + deck.knotPositions.first() / fixture.sr
        val plan = base.copy(geometry = TransitionGeometry.STRAIGHT,
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 8.0),
            choreography = Vc108Choreography(DjTechnique.HOOK_INTERPOLATION_TEASE, beatMatched = true,
                incomingLoopStartSec = loopStart, incomingLoopEndSec = loopStart + 4,
                incomingLoopStartMixSec = 0.0, incomingLoopReleaseMixSec = 8.0))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe,
            plan, geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))
        assertEquals(DjTechnique.HOOK_INTERPOLATION_TEASE, script.archetypeTechnique)
        assertTrue(script.fxParams.roll?.enabled != true)
        val cutoff = script.envelopes.single { it.deck == DeckTarget.IN && it.kind == EnvelopeKind.LOW_PASS_HZ }
        assertEquals(450f, cutoff.values.first())
        assertEquals(12000f, ChoreoGuard.evaluateLaneAt(cutoff, 8.0))
        assertEquals(20000f, ChoreoGuard.evaluateLaneAt(cutoff, 10.0))
    }

    @Test
    fun heldCueKeepsItsBeatOneAttackAndOutgoingBodyCarriesItsLanding() {
        for (technique in listOf(DjTechnique.DROP_SWAP, DjTechnique.MUFFLE_FILTER_OPEN,
            DjTechnique.DUB_ECHO_FREEZE, DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)) {
            val fixture = CanonicalFixture(release = 16.0, hold = 12.0)
            val base = fixture.plan()
            val move = Vc108Choreography(technique, nativeDrop = true)
            val plan = base.copy(swapDownbeatMs = base.frozenExitMs + 12_000, choreography = move,
                recipeParams = base.recipeParams + ("clubEngine" to 1.0))
            val curves = ClubEngineCurves(plan, move)
            val a = curves.fader(DeckTarget.OUT)
            val b = curves.fader(DeckTarget.IN)
            assertEquals(0f, ChoreoGuard.evaluateLaneAt(b, curves.strike - .001))
            assertTrue(ChoreoGuard.evaluateLaneAt(b, curves.strike) >= .7f, "$technique cue attack softened/delayed")
            assertEquals(1f, ChoreoGuard.evaluateLaneAt(a, curves.strike))
            assertTrue(ChoreoGuard.evaluateLaneAt(a, curves.strike + curves.beat) > .1f)
            for (deck in DeckTarget.entries) for (kind in listOf(Vc109LaneKind.LR4_LOW_MID_GAIN, Vc109LaneKind.LR4_HIGH_MID_GAIN)) {
                val band = curves.rackLanes(deck).single { it.kind == kind }
                if (technique == DjTechnique.DROP_SWAP) {
                    // The isolator sculpts overlap; it must not mute either body
                    // or reopen A at the cue. Other moves keep their flat bands.
                    assertTrue(band.values.all { it > 0f && it <= 1f }, "$deck $kind body continuity")
                    assertTrue(band.values.any { it < 1f }, "$deck $kind must exchange ownership")
                    if (deck == DeckTarget.IN) assertEquals(1f, band.values.last())
                } else assertTrue(band.values.all { it == 1f }, "$technique $deck $kind")
            }
            assertEquals(0f, ChoreoGuard.evaluateLaneAt(a, curves.arrivalEnd))
            assertEquals(1f, ChoreoGuard.evaluateLaneAt(b, curves.arrivalEnd))
            fun power(time: Double): Double {
                val ga = ChoreoGuard.evaluateLaneAt(a, time).toDouble()
                val gb = ChoreoGuard.evaluateLaneAt(b, time).toDouble()
                return ga * ga + gb * gb
            }
            // Includes the cue attack. This bounds unexplained master power,
            // rather than exempting a solo fader's necessarily audible onset.
            for (millisecond in -500..4000) {
                val time = curves.strike + millisecond / 1000.0
                assertTrue(power(time) in .99..1.66, "$technique power at $time")
                val stepDb = kotlin.math.abs(10 * kotlin.math.log10(power(time + .010) / power(time)))
                assertTrue(stepDb < 2.3, "$technique master-power step $stepDb at $time")
            }
        }
    }

    @Test
    fun compatiblePhraseBlendRetainsItsOwnFaderAndSpectralChoreography() {
        val fixture = CanonicalFixture()
        val plan = fixture.plan()
        val move = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true)
        val blend = ClubEngineCurves(plan, move)
        val flagged = ClubEngineCurves(plan, move.copy(nativeDrop = true))
        for (deck in DeckTarget.entries) assertEquals(blend.fader(deck), flagged.fader(deck))
        assertEquals(null, blend.filterLane(DeckTarget.IN))
        assertEquals(null, flagged.filterLane(DeckTarget.IN))
    }

    @Test
    fun landingReturnsTrackEnergyAndAllHonorWetReduction() {
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("F1"))
        fun compile(energy: Int, returnDb: Float): Vc108RackConfig {
            val base = fixture.plan(recipe, DjLevel.FESTIVAL)
            val plan = base.copy(mixEnergy = energy, choreography = Vc108Choreography(DjTechnique.DROP_SWAP, wetReturnDb = returnDb))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            return assertNotNull(assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe,
                plan, geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value.vc108Rack)
        }
        val smooth = compile(0, 0f)
        val balanced = compile(50, 0f)
        val wild = compile(100, 0f)
        for ((rack, echo, feedback) in listOf(Triple(smooth, .20f, .38f), Triple(balanced, .34f, .50f), Triple(wild, .45f, .60f))) {
            assertEquals(echo, rack.outgoing.echoReturn, 1e-6f)
            assertEquals(feedback, rack.outgoing.echoFeedback, 1e-6f)
        }
        assertEquals(.14f, smooth.outgoing.hallReturn, 1e-6f)
        assertEquals(.20f, balanced.outgoing.hallReturn, 1e-6f)
        assertEquals(.26f, wild.outgoing.hallReturn, 1e-6f)
        assertEquals(.12f, smooth.incoming.hallReturn, 1e-6f)
        assertEquals(.16f, balanced.incoming.hallReturn, 1e-6f)
        assertEquals(.20f, wild.incoming.hallReturn, 1e-6f)
        val ducked = compile(100, -13f)
        for ((actual, original) in listOf(ducked.outgoing.echoReturn to wild.outgoing.echoReturn,
            ducked.outgoing.hallReturn to wild.outgoing.hallReturn, ducked.incoming.hallReturn to wild.incoming.hallReturn)) {
            assertEquals(.501187f, actual / original, 1e-6f)
        }
    }
}
