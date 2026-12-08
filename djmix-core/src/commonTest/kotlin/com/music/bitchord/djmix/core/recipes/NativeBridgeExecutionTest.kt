package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wide-BPM native handovers (flag reports ap1/ap3/ap5/ap8) used to cut A dry: the riser got under one beat,
 * A's sub/bass sat at 20 Hz until the strike and the echo/hall sends were small or shut before it. These
 * pin the execution of the three bridge moves only; beat-matched blends, rolls and risers are unchanged.
 */
class NativeBridgeExecutionTest {
    private val bridgeMoves = listOf(DjTechnique.DOUBLE_DROP, DjTechnique.DROP_SWAP,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)
    private val energies = listOf(0, 25, 40, 55, 65, 75, 85, 100)

    // release 16 s, strike 14 s, bar 2 s (beat .5 s), B held until a beat before the strike.
    private class Case(val fixture: CanonicalFixture, val plan: TransitionPlanV1,
        val move: Vc108Choreography, val curves: ClubEngineCurves)

    private fun case(technique: DjTechnique, energy: Int, nativeDrop: Boolean = true, level: DjLevel = DjLevel.FESTIVAL): Case {
        val fixture = CanonicalFixture(release = 16.0, hold = 13.5)
        val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
        val base = fixture.plan(recipe, level)
        val move = Vc108Choreography(technique, nativeDrop = nativeDrop)
        val plan = base.copy(mixEnergy = energy, swapDownbeatMs = base.frozenExitMs + 14_000, choreography = move,
            recipeParams = base.recipeParams + ("clubEngine" to 1.0))
        return Case(fixture, plan, move, ClubEngineCurves(plan, move))
    }

    private fun club(energy: Int) = ((energy / 100f - .40f) / .45f).coerceIn(0f, 1f)

    @Test
    fun bridgeRiserHasARealRunwayAndScalesWithTheEnergyDial() {
        for (energy in energies) for (technique in bridgeMoves) {
            val c = case(technique, energy).curves
            assertTrue(c.nativeBridge, "$technique")
            assertTrue(c.strike - c.riserStart >= 4 * c.beat - 1e-9, "$technique riser runway ${c.strike - c.riserStart}s")
            val riser = c.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
            val expectedPeak = if (technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)
                .10f + .52f * club(energy) else .08f + .44f * club(energy)
            assertEquals(expectedPeak, riser.values.max(), 1e-5f, "$technique/$energy riser peak")
            // The climb is audible well before beat one, not squeezed into the last beat.
            val fourBeatsOut = c.strike - 4 * c.beat
            val index = riser.timesSec.indexOfFirst { it >= fourBeatsOut }
            assertTrue(riser.values[index] > 0f, "$technique/$energy riser silent four beats out")
            // ...and it is monotonic up to its peak (no dips that read as a dropout).
            val peakIndex = riser.values.indexOf(riser.values.max())
            for (i in 1..peakIndex) assertTrue(riser.values[i] >= riser.values[i - 1] - 1e-6f, "$technique/$energy riser dips at $i")
        }
        // A ballad keeps a breath, a club mix a clear sweep.
        val ballad = case(DjTechnique.DROP_SWAP, 40).curves.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
        val peak = case(DjTechnique.DROP_SWAP, 85).curves.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
        assertTrue(ballad.values.max() <= .09f && peak.values.max() >= .5f)
    }

    @Test
    fun bridgeClearsOutgoingBassProgressivelyInsteadOfCuttingItAtTheStrike() {
        for (energy in energies) for (technique in bridgeMoves) {
            val c = case(technique, energy).curves
            val hpf = assertNotNull(c.filterLane(DeckTarget.OUT))
            assertEquals(EnvelopeKind.HIGH_PASS_HZ, hpf.kind)
            assertEquals(20f, ChoreoGuard.evaluateLaneAt(hpf, 0.0), "neutral at the splice")
            assertEquals(20f, ChoreoGuard.evaluateLaneAt(hpf, c.strike - 6 * c.beat), 1e-3f)
            val atStrike = ChoreoGuard.evaluateLaneAt(hpf, c.strike)
            assertEquals(240f + 260f * club(energy), atStrike, 1f, "$technique/$energy strike HPF")
            // Rising all the way to the strike: the sub/bass leaves over beats, not in one step.
            var previous = 0f
            var t = c.strike - 6 * c.beat
            while (t <= c.strike) {
                val hz = ChoreoGuard.evaluateLaneAt(hpf, t)
                assertTrue(hz >= previous - 1e-3f, "$technique/$energy HPF fell at $t"); previous = hz; t += c.beat / 4
            }
            assertTrue(ChoreoGuard.evaluateLaneAt(hpf, c.strike - 2 * c.beat) in 20f..atStrike)
            assertTrue(ChoreoGuard.evaluateLaneAt(hpf, c.strike - 3 * c.beat) >= 25f, "$technique/$energy still dry 3 beats out")
        }
        // A ballad keeps its warm body; a club mix clears to ~500 Hz.
        assertEquals(240f, ChoreoGuard.evaluateLaneAt(assertNotNull(case(DjTechnique.DOUBLE_DROP, 40).curves.filterLane(DeckTarget.OUT)),
            case(DjTechnique.DOUBLE_DROP, 40).curves.strike), 1f)
    }

    @Test
    fun bridgeCarriesATailThroughTheStrikeAndRetiresCleanlyAtRelease() {
        for (energy in energies) for (technique in bridgeMoves) {
            val c = case(technique, energy).curves
            val ballad = energy / 100f <= .45f
            val poly = technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE
            for (kind in listOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND)) {
                val lane = c.landingSend(kind)
                val echo = kind == EnvelopeKind.ECHO_SEND
                val peak = when { echo && ballad -> .55f; ballad -> .82f; echo -> if (poly) .92f else .88f; else -> .62f }
                val held = when { echo && ballad -> .50f; ballad -> .78f; echo -> .80f; else -> .56f }
                assertEquals(0f, lane.values.first())
                assertEquals(0f, lane.values.last(), "$technique/$energy $kind retires")
                assertEquals(c.release, lane.timesSec.last(), 1e-9)
                assertTrue(lane.timesSec.zipWithNext().all { (a, b) -> b > a }, "$technique/$kind timestamps strictly increase")
                assertEquals(peak, lane.values.max(), 1e-5f, "$technique/$energy $kind peak")
                // THROUGH the strike, not shut before it.
                assertEquals(held, ChoreoGuard.evaluateLaneAt(lane, c.strike), 1e-3f, "$technique/$energy $kind at strike")
                assertTrue(ChoreoGuard.evaluateLaneAt(lane, c.strike + c.beat / 4) >= held * .9f)
                assertTrue(ChoreoGuard.evaluateLaneAt(lane, c.strike - 2 * c.beat) > 0f)
            }
        }
    }

    @Test
    fun bridgeCompilesWithStrongerWetReturnsAndPassesTheFrozenGuards() {
        for (energy in listOf(40, 65, 85, 100)) for (technique in bridgeMoves) {
            val bridge = case(technique, energy)
            val geometry = RecipeInterpreter.freezeVc108DeckRates(bridge.plan, bridge.fixture.geometry, bridge.fixture.sr)
            val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, bridge.plan, geometry,
                bridge.fixture.region(DeckTarget.OUT, geometry), bridge.fixture.region(DeckTarget.IN, geometry),
                useNoStemVariant = true), "$technique/$energy").value
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, bridge.plan), "$technique/$energy")
            val rack = assertNotNull(script.vc108Rack).outgoing
            val e = energy / 100f
            val poly = technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE
            assertEquals(((if (poly) .48f + .16f * e else .38f + .20f * e)).coerceAtMost(.75f), rack.echoReturn, 1e-5f)
            assertEquals(((if (poly) .58f + .12f * e else .52f + .14f * e)).coerceAtMost(.72f), rack.echoFeedback, 1e-5f)
            assertEquals((.24f + .16f * e).coerceAtMost(.45f), rack.hallReturn, 1e-5f)
            assertTrue(rack.echoFeedback <= .94f)
        }
    }

    @Test
    fun beatMatchedMovesRollsAndRisersKeepTheirExistingExecution() {
        for (energy in energies) {
            // Beat-matched DOUBLE_DROP / DROP_SWAP (p2, ab1, p5 ...): not a bridge, wet returns bit-for-bit legacy.
            for (technique in listOf(DjTechnique.DOUBLE_DROP, DjTechnique.DROP_SWAP)) {
                val matched = case(technique, energy, nativeDrop = false)
                assertFalse(matched.curves.nativeBridge, "$technique beat-matched")
                val geometry = RecipeInterpreter.freezeVc108DeckRates(matched.plan, matched.fixture.geometry, matched.fixture.sr)
                val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
                val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, matched.plan,
                    geometry, matched.fixture.region(DeckTarget.OUT, geometry), matched.fixture.region(DeckTarget.IN, geometry),
                    useNoStemVariant = true), "$technique/$energy").value
                val rack = assertNotNull(script.vc108Rack).outgoing
                val e = energy / 100f
                assertEquals(if (e <= .5f) .20f + .28f * e else .34f + .22f * (e - .5f), rack.echoReturn, 1e-6f)
                assertEquals(if (e <= .5f) .38f + .24f * e else .50f + .20f * (e - .5f), rack.echoFeedback, 1e-6f)
                assertEquals(.14f + .12f * e, rack.hallReturn, 1e-6f)
            }
            // Beat-matched DOUBLE_DROP keeps its riser, HPF and send shape.
            val dd = case(DjTechnique.DOUBLE_DROP, energy, nativeDrop = false).curves
            val riser = dd.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
            assertEquals(.22f + .16f * energy / 100f, riser.values.max(), 1e-6f)
            val ddHpf = ChoreoGuard.evaluateLaneAt(assertNotNull(dd.filterLane(DeckTarget.OUT)), dd.strike)
            assertTrue(ddHpf in 260f..420f, "beat-matched DOUBLE_DROP HPF $ddHpf")
            assertEquals(.24f, dd.landingSend(EnvelopeKind.ECHO_SEND).values.max(), 1e-6f)
            assertEquals(.16f, dd.landingSend(EnvelopeKind.REVERB_SEND).values.max(), 1e-6f)

            // Loop Roll Drop Slam and the rest are not bridges even when native.
            // (BeatOneLandingTest keeps asserting the roll's own 20 Hz-at-strike filter gesture.)
            for (technique in listOf(DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.RISER_BUILD_DROP, DjTechnique.DUB_ECHO_FREEZE,
                DjTechnique.PHRASE_BLEND)) {
                assertFalse(case(technique, energy).curves.nativeBridge, "$technique")
            }
        }
    }
}
