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
    fun dropsAreBrightAndAtUnityOnBeatOneAcrossTheDial() {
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
            assertEquals(1f, fader.values[fader.timesSec.indexOf(curves.strike)])
            assertEquals(20000f, lowPass.values[lowPass.timesSec.indexOf(curves.strike)])
            assertEquals(1f, outFader.values[outFader.timesSec.indexOf(curves.arrivalStart)])
            assertTrue(curves.strike - curves.arrivalStart in 0.029..0.036)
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
                assertEquals(.55f + .20f * energy / 100f, riser.values.max(), 1e-6f)
                assertEquals(.075f, riser.values[riser.timesSec.indexOf(curves.strike)])
            }
        }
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
        assertEquals(20000f, cutoff.values[cutoff.timesSec.indexOf(8.0)])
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
