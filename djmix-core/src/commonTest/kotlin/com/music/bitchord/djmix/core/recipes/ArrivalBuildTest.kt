package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A drop that lands far above a mellow A builds into the landing (B's fader and low-pass open
 * over the last bars) instead of stepping at the strike. Zero lift, and every move that is not
 * a drop arrival, keeps its previous curves.
 */
class ArrivalBuildTest {
    private val fixture = CanonicalFixture(release = 32.0, hold = 2.0)

    private fun recipe(technique: DjTechnique): RecipeV2 =
        assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId), "$technique recipe")

    /** A beat-matched plan with B audible from 2 s and the strike at 16 s, so a long build fits. */
    private fun plan(technique: DjTechnique, lift: Double?, move: Vc108Choreography =
        Vc108Choreography(technique, beatMatched = true, nativeDrop = false)): TransitionPlanV1 {
        // A frozen plan names its own recipe; the compile step checks the script against it.
        val base = fixture.plan(RecipeRegistry.builtIn(technique.trueDjRecipeId) ?: recipe(DjTechnique.DROP_SWAP), DjLevel.FESTIVAL)
        val liftParams: Map<String, Double> =
            if (lift != null) mapOf(MusicalEventAlignment.ARRIVAL_LIFT_DB to lift) else emptyMap()
        return base.copy(mixEnergy = 50, choreography = move,
            recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0) + liftParams)
    }

    private fun curves(plan: TransitionPlanV1) = ClubEngineCurves(plan, assertNotNull(plan.choreography))

    private fun at(lane: EnvelopeLane, time: Double) = ChoreoGuard.evaluateLaneAt(lane, time)

    private fun isNonDecreasing(lane: EnvelopeLane) = lane.values.zipWithNext().all { (a, b) -> b >= a - 1e-4f }

    /** Largest rise of [lane] inside any window of [windowSec] between [from] and [to]. */
    private fun maxRise(lane: EnvelopeLane, windowSec: Double, from: Double, to: Double): Float {
        var worst = 0f
        var t = from
        while (t + windowSec <= to) {
            worst = maxOf(worst, at(lane, t + windowSec) - at(lane, t))
            t += .005
        }
        return worst
    }

    private fun assertSameCurves(expected: ClubEngineCurves, actual: ClubEngineCurves, label: String) {
        for (deck in DeckTarget.entries) {
            assertEquals(expected.fader(deck), actual.fader(deck), "$label fader $deck")
            assertEquals(expected.filterLane(deck), actual.filterLane(deck), "$label filter $deck")
        }
    }

    @Test
    fun dropArrivalsWithoutALiftKeepTheirCurves() {
        for (technique in listOf(DjTechnique.DROP_SWAP, DjTechnique.RISER_BUILD_DROP)) {
            val absent = curves(plan(technique, null))
            // Below the 3 dB dead zone the landing is level enough to need no build.
            for (lift in listOf(0.0, -6.0, 2.9, Double.NaN, Double.POSITIVE_INFINITY)) {
                assertSameCurves(absent, curves(plan(technique, lift)), "$technique lift=$lift")
            }
        }
    }

    @Test
    fun aLoudLandingBuildsBIntoTheDropInsteadOfSteppingAtTheStrike() {
        for (technique in listOf(DjTechnique.DROP_SWAP)) {
            val level = curves(plan(technique, null))
            val planned = plan(technique, 11.0)
            val built = curves(planned)
            assertTrue(built.arrivalStart - fixture.hold >= 10 * built.beat, "$technique: B must be audible well before the strike")
            val b = built.fader(DeckTarget.IN)
            val a = built.fader(DeckTarget.OUT)
            val filter = assertNotNull(built.filterLane(DeckTarget.IN))
            val levelB = level.fader(DeckTarget.IN)
            val levelFilter = assertNotNull(level.filterLane(DeckTarget.IN))

            val arrivalStart = built.arrivalStart
            assertTrue(at(b, arrivalStart) >= .60f, "$technique: B at arrivalStart ${at(b, arrivalStart)}")
            assertTrue(at(b, arrivalStart) > at(levelB, arrivalStart) + .15f, "$technique: B should build higher than a level tease")
            // The build starts several beats before the last one, not inside it.
            assertTrue(at(b, arrivalStart - 4 * built.beat) > at(levelB, arrivalStart - 4 * built.beat) + .05f,
                "$technique: build must be audible 4 beats ahead")
            assertTrue(isNonDecreasing(b), "$technique: B must never fall while building")
            assertTrue(a.values.zipWithNext().all { (x, y) -> y <= x + 1e-4f }, "$technique: A must only give way")
            assertTrue(at(a, arrivalStart) < .85f, "$technique: A should already be giving way ${at(a, arrivalStart)}")
            assertTrue(at(a, arrivalStart) > .5f, "$technique: A is still the main body ${at(a, arrivalStart)}")
            assertEquals(1f, at(b, built.arrivalEnd), 1e-6f)
            assertEquals(0f, at(a, built.arrivalEnd), 1e-6f)

            assertTrue(at(filter, arrivalStart) > 8000f, "$technique: low-pass at arrivalStart ${at(filter, arrivalStart)}")
            assertTrue(at(filter, arrivalStart) > at(levelFilter, arrivalStart))
            assertTrue(isNonDecreasing(filter), "$technique: low-pass only opens")
            assertEquals(12000f, at(filter, built.strike), 1f)
            assertEquals(20000f, at(filter, built.arrivalEnd), 1f)

            // The biggest one-beat rise of B's fader (the step into the strike) shrinks substantially.
            val window = built.beat
            val cliff = maxRise(levelB, window, 0.0, built.arrivalEnd)
            val softened = maxRise(b, window, 0.0, built.arrivalEnd)
            assertTrue(cliff - softened > .15f, "$technique: one-beat rise $cliff -> $softened")

            val geometry = RecipeInterpreter.freezeVc108DeckRates(planned, fixture.geometry, fixture.sr)
            val compiled = RecipeInterpreter.compileFrozen(recipe(technique), planned, geometry,
                fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry), useNoStemVariant = true)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$technique: $compiled").value
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, planned), "$technique")
        }
    }

    @Test
    fun riserBuildDropUsesItsRiserInsteadOfBuildingTheFullIncomingSongUnderA() {
        val unmeasured = curves(plan(DjTechnique.RISER_BUILD_DROP, null))
        val loudLanding = curves(plan(DjTechnique.RISER_BUILD_DROP, 11.0))
        assertSameCurves(unmeasured, loudLanding, "RISER_BUILD_DROP")
        val lane = loudLanding.rackLanes(DeckTarget.OUT).single {
            it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL
        }
        assertTrue(lane.values.max() > .1f, "the riser itself still builds audibly")
    }

    @Test
    fun beatMatchedLoopRollKeepsItsIncomingBedWhateverTheArrivalLift() {
        val move = Vc108Choreography(DjTechnique.LOOP_ROLL_DROP_SLAM, beatMatched = true, nativeDrop = false)
        val level = curves(plan(DjTechnique.LOOP_ROLL_DROP_SLAM, null, move))
        val loudLanding = curves(plan(DjTechnique.LOOP_ROLL_DROP_SLAM, 12.0, move))
        assertSameCurves(level, loudLanding, "LOOP_ROLL_DROP_SLAM")
    }

    @Test
    fun loopRollWithSingingIncomingKeepsBClosedUntilTheSlam() {
        val move = Vc108Choreography(DjTechnique.LOOP_ROLL_DROP_SLAM, beatMatched = true, nativeDrop = false)
        val base = plan(DjTechnique.LOOP_ROLL_DROP_SLAM, null, move)
        val open = curves(base)
        val closedPlan = base.copy(recipeParams = base.recipeParams +
            mapOf("beatRollSafe" to 1.0, "rollIncomingClosed" to 1.0))
        val closed = curves(closedPlan)
        assertTrue(closed.rollIncomingClosed)
        val b = closed.fader(DeckTarget.IN)
        // Closed: B is silent through the whole roll and lands at the strike.
        assertEquals(0f, at(b, closed.rollStart), 1e-6f)
        assertEquals(0f, at(b, closed.gapStart), 1e-6f)
        assertTrue(at(b, closed.strike) >= .79f, "B slams in at the strike: ${at(b, closed.strike)}")
        // Open (unchanged execution): B is already audible before the strike.
        assertTrue(at(open.fader(DeckTarget.IN), open.gapStart) > .1f,
            "open execution ${at(open.fader(DeckTarget.IN), open.gapStart)}")
        val filter = assertNotNull(closed.filterLane(DeckTarget.IN))
        assertEquals(2000f, at(filter, closed.gapStart), 1f)
        assertEquals(2000f, at(filter, closed.strike), 1f)
        // The closed stamp means nothing to other techniques.
        val swapBase = plan(DjTechnique.DROP_SWAP, null)
        val swap = curves(swapBase.copy(recipeParams = swapBase.recipeParams + mapOf("rollIncomingClosed" to 1.0)))
        assertTrue(!swap.rollIncomingClosed)
        assertSameCurves(curves(swapBase), swap, "DROP_SWAP ignores rollIncomingClosed")
        // And the closed roll still compiles and validates as a frozen script.
        val geometry = RecipeInterpreter.freezeVc108DeckRates(closedPlan, fixture.geometry, fixture.sr)
        val compiled = RecipeInterpreter.compileFrozen(recipe(DjTechnique.LOOP_ROLL_DROP_SLAM), closedPlan, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry), useNoStemVariant = true)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$compiled").value
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, closedPlan), "closed roll validates")
    }

    @Test
    fun theBuildGrowsWithTheLiftAndSaturates() {
        val gains = listOf(3.0, 6.0, 9.0, 12.0, 30.0).map { lift ->
            val landing = curves(plan(DjTechnique.DROP_SWAP, lift))
            at(landing.fader(DeckTarget.IN), landing.arrivalStart)
        }
        assertTrue(gains.zipWithNext().all { (x, y) -> y >= x - 1e-6f }, "$gains")
        assertTrue(gains[0] < gains[3], "$gains")
        assertEquals(gains[3], gains[4], 1e-6f)
        assertTrue(gains.max() <= .70f, "the build stays under the landing level: $gains")
    }

    @Test
    fun doubleDropsAndHookTeasesKeepTheirGesturesWhateverTheLift() {
        val doubleDrop = Vc108Choreography(DjTechnique.DOUBLE_DROP, beatMatched = true)
        assertSameCurves(curves(plan(DjTechnique.DOUBLE_DROP, null, doubleDrop)),
            curves(plan(DjTechnique.DOUBLE_DROP, 11.0, doubleDrop)), "DOUBLE_DROP")
        val hook = Vc108Choreography(DjTechnique.HOOK_INTERPOLATION_TEASE, beatMatched = true,
            incomingLoopStartSec = 4.0, incomingLoopEndSec = 8.0, incomingLoopStartMixSec = 0.0, incomingLoopReleaseMixSec = 8.0)
        assertSameCurves(curves(plan(DjTechnique.HOOK_INTERPOLATION_TEASE, null, hook)),
            curves(plan(DjTechnique.HOOK_INTERPOLATION_TEASE, 11.0, hook)), "HOOK_INTERPOLATION_TEASE")
    }

    @Test
    fun nativeRateMovesThatAreNotDropArrivalsAreUntouchedByTheLift() {
        // arrivalContinuity is also true for these (nativeDrop / muffled teaser); their faders
        // do not all use the arrival branch, so a filter that opened early would change them alone.
        for (technique in listOf(DjTechnique.MUFFLE_FILTER_OPEN, DjTechnique.DUB_ECHO_FREEZE,
            DjTechnique.INSTRUMENTAL_BED, DjTechnique.SPLIT_MID_SWEEP, DjTechnique.PHRASE_BLEND)) {
            val move = Vc108Choreography(technique, nativeDrop = true)
            assertSameCurves(curves(plan(technique, null, move)), curves(plan(technique, 11.0, move)), "$technique")
        }
    }
}
