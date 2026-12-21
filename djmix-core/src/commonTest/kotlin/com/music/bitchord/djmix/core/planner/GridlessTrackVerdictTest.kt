package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.recipes.CanonicalFixture
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.djmix.core.recipes.ScriptExecutionGuard
import kotlin.math.roundToLong
import kotlin.test.*

/**
 * Fully analyzed tracks without a steady beat grid are not "waiting on analysis":
 * a measured closing fade still yields a dry native natural fade-out floor, and
 * every other pair gets the gridless equal-power crossfade floor (S5 Simple fade).
 * Only when even that has no room (or its recipe is excluded) is it a typed
 * LOW_GRID_CONFIDENCE abstention.
 */
class GridlessTrackVerdictTest {
    @Test fun analysisLevelNoneStillReturnsWaitingOnAnalysis() {
        val gridlessWithFade = track("out", 0.0, shortFade(), gridless = true).copy(analysisLevel = AnalysisLevel.NONE)
        val gridded = track("in", 120.0, FLAT)
        val outgoingNone = request(gridlessWithFade, gridded)
        val outgoingVerdict = requireAbstainVerdict(PairPlanner.plan(outgoingNone))
        assertEquals(RefusalReason.WAITING_ON_ANALYSIS, outgoingVerdict.reason)
        assertEquals("ABSTAIN_GAPLESS", outgoingVerdict.tier)
        assertEquals(RefusalReason.WAITING_ON_ANALYSIS, assertIs<MixOutcome.Refused>(PairPlanner.planFloor(outgoingNone, anchor())).reason)
        assertEquals(RefusalReason.WAITING_ON_ANALYSIS, assertIs<MixOutcome.Refused>(PairPlanner.planLastResortMusicalExit(outgoingNone)).reason)
        assertEquals(RefusalReason.WAITING_ON_ANALYSIS,
            ClubEnginePlanner.generateCandidates(outgoingNone, BuiltInRecipeCatalog.entries).refusalReason)

        val incomingNone = request(track("out", 120.0, FLAT), gridlessWithFade.copy(trackId = "in"))
        assertEquals(RefusalReason.WAITING_ON_ANALYSIS, requireAbstainVerdict(PairPlanner.plan(incomingNone)).reason)
        assertEquals(RefusalReason.WAITING_ON_ANALYSIS, assertIs<MixOutcome.Refused>(PairPlanner.planFloor(incomingNone, anchor())).reason)
        assertEquals(RefusalReason.WAITING_ON_ANALYSIS, assertIs<MixOutcome.Refused>(PairPlanner.planLastResortMusicalExit(incomingNone)).reason)
    }

    @Test fun gridlessOutWithoutClosingFadeGetsEqualPowerCrossfadeFloor() {
        val out = track("out", 0.0, FLAT, gridless = true)
        val incoming = track("in", 120.0, FLAT)
        val req = request(out, incoming)
        val verdict = assertIs<MixVerdict.Floor>(PairPlanner.plan(req))
        assertEquals("FLOOR", verdict.tier)
        val plan = assertNotNull(verdict.plan)
        assertGridlessCrossfade(plan, req, out, incoming)
        val lastResort = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(req)).value
        assertGridlessCrossfade(lastResort, req, out, incoming)
        val portfolio = ClubEnginePlanner.generateCandidates(req, BuiltInRecipeCatalog.entries)
        assertTrue(portfolio.candidates.isNotEmpty())
        assertEquals("S5", portfolio.candidates.first().recipeId)
        // A beat-matched floor anchored to an existing plan still needs a grid; the engine ladder
        // drops to its real fallback crossfade instead.
        val floorRefusal = assertIs<MixOutcome.Refused>(PairPlanner.planFloor(req, anchor()))
        assertEquals(RefusalReason.LOW_GRID_CONFIDENCE, floorRefusal.reason)
        assertEquals("no_usable_beat_grid", floorRefusal.detail)
    }

    @Test fun griddedOutWithGridlessIncomingGetsEqualPowerCrossfadeFloor() {
        val out = track("out", 120.0, FLAT)
        val incoming = track("in", 0.0, FLAT, gridless = true)
        val req = request(out, incoming)
        val plan = requirePlanVerdict(PairPlanner.plan(req))
        assertGridlessCrossfade(plan, req, out, incoming)
        val lastResort = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(req)).value
        assertGridlessCrossfade(lastResort, req, out, incoming)
    }

    @Test fun gridlessPairWithNoRoomForACrossfadeIsStillTypedLowGridRefusal() {
        val out = track("out", 0.0, FLAT, gridless = true)
        val incoming = track("in", 120.0, FLAT)
        val late = request(out, incoming).copy(positionMs = 218_000L)
        val refusal = requireAbstainVerdict(PairPlanner.plan(late))
        assertEquals(RefusalReason.LOW_GRID_CONFIDENCE, refusal.reason)
        assertEquals("no_usable_beat_grid", refusal.detail)
        assertEquals("ABSTAIN_GAPLESS", refusal.tier)
    }

    @Test fun creativePairReturnsPlannedTier() {
        val out = track("out", 120.0, FLAT)
        val incoming = track("in", 120.0, FLAT)
        val verdict = assertIs<MixVerdict.Planned>(PairPlanner.plan(request(out, incoming)))
        assertEquals("PLANNED", verdict.tier)
        assertFalse(verdict.plan.isFloor)
    }

    @Test fun thermalDeferredIsTypedAndSkipsPlanning() {
        val out = track("out", 120.0, FLAT)
        val incoming = track("in", 120.0, FLAT)
        val verdict = assertIs<MixVerdict.ThermalDeferred>(
            PairPlanner.plan(request(out, incoming), thermalDeferred = true),
        )
        assertEquals("THERMAL_DEFERRED", verdict.tier)
        assertEquals(RefusalReason.THERMAL_THROTTLED, verdict.reason)
        assertEquals("thermal_deferred", verdict.detail)
    }

    private fun assertGridlessCrossfade(
        plan: TransitionPlanV1, req: PlannerRequest, out: TrackAnalysisV3, incoming: TrackAnalysisV3,
    ) {
        assertTrue(plan.isFloor)
        assertTrue(plan.requiredStems.isEmpty())
        assertTrue(plan.hasNoStemVariant)
        assertEquals("S5", plan.recipeId)
        assertEquals(2_000L, plan.barDurationMs)
        assertEquals(1.0, plan.recipeParams["gridlessCrossfade"])
        val move = assertNotNull(plan.choreography)
        assertEquals(DjTechnique.CLEAN_PHRASE_HANDOVER, move.technique)
        assertFalse(move.beatMatched)
        assertEquals(1.0, move.outgoingRate)
        assertEquals(1.0, move.incomingRate)
        assertTrue(plan.overlapDurationMs in 2_000L..10_000L)
        assertTrue(plan.frozenExitMs + plan.overlapDurationMs <= TrackSignalOps.safeOutEndMs(out))
        assertTrue(plan.frozenExitMs >= req.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS)
        assertTrue(plan.frozenEntryMs >= incoming.silentIntroEndMs)
        // The plan compiles through the same frozen interpreter and guard as every other floor.
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("S5"))
        val base = fixture.plan(recipe, DjLevel.CLUB)
        val compiled = base.copy(
            recipeParams = base.recipeParams + plan.recipeParams.filterKeys {
                it == "clubEngine" || it == "incomingBeatSec" || it == "overlapBars" || it == "gridlessCrossfade"
            },
            choreography = plan.choreography,
        )
        val geometry = RecipeInterpreter.freezeVc108DeckRates(compiled, fixture.geometry, fixture.sr)
        val outcome = RecipeInterpreter.compileFrozen(recipe, compiled, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))
        val script = (outcome as? MixOutcome.Ok)?.value ?: error("gridless crossfade compile refused: $outcome")
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, compiled))
    }

    @Test fun gridlessOutWithMeasuredClosingFadeGetsDryNaturalFadeFloor() {
        val out = track("out", 0.0, shortFade(), gridless = true)
        val incoming = track("in", 120.0, FLAT)
        val req = request(out, incoming)
        val verdict = assertIs<MixVerdict.Floor>(PairPlanner.plan(req))
        val plan = assertNotNull(verdict.plan)
        assertTrue(plan.isFloor)
        assertTrue(plan.requiredStems.isEmpty())
        assertTrue(plan.hasNoStemVariant)
        assertEquals("S2", plan.recipeId)
        assertEquals(2_000L, plan.barDurationMs)
        assertEquals(1.0, plan.recipeParams["naturalFadeOut"])
        val move = assertNotNull(plan.choreography)
        assertFalse(move.beatMatched)
        assertEquals(1.0, move.outgoingRate)
        assertEquals(1.0, move.incomingRate)
        assertTrue(plan.frozenExitMs + plan.overlapDurationMs <= TrackSignalOps.safeOutEndMs(out))
        assertTrue(plan.frozenExitMs >= req.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS)

        val lastResort = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(req)).value
        assertTrue(lastResort.isFloor)
        assertEquals(1.0, lastResort.recipeParams["naturalFadeOut"])
        assertFalse(assertNotNull(lastResort.choreography).beatMatched)

        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val base = fixture.plan(recipe, DjLevel.CLUB)
        val compiled = base.copy(
            recipeParams = base.recipeParams + plan.recipeParams.filterKeys {
                it == "clubEngine" || it.startsWith("naturalFade")
            },
            choreography = plan.choreography,
        )
        val geometry = RecipeInterpreter.freezeVc108DeckRates(compiled, fixture.geometry, fixture.sr)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, compiled, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, compiled))
    }

    private fun request(out: TrackAnalysisV3, incoming: TrackAnalysisV3) =
        PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000)

    private fun anchor() = TransitionPlanV1(
        planId = "anchor", generation = 1, outTrackId = "out", inTrackId = "in",
        djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 160_000, frozenEntryMs = 8_000, swapDownbeatMs = 168_000,
        overlapDurationMs = 16_000, barDurationMs = 2_000, recipeId = "S2", recipeName = "Phrase Blend",
    )

    private fun shortFade(): List<Float> = List(CURVE) { i ->
        when {
            i <= 214 -> -14f
            i == 215 -> -17f
            i == 216 -> -28f
            else -> -45f
        }
    }

    private fun track(id: String, bpm: Double, curve: List<Float>, gridless: Boolean = false): TrackAnalysisV3 {
        val beatMs = if (bpm > 1.0) 60_000.0 / bpm else 0.0
        val beats = if (gridless || beatMs <= 0.0) emptyList()
        else (0 until (DURATION / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = if (gridless) emptyList() else beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = DURATION, audibleEndMs = DURATION,
            analysisLevel = AnalysisLevel.FULL, bpm = if (gridless) 0.0 else bpm,
            gridConfidence = if (gridless) 0f else .95f,
            beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((DURATION / 20).toInt()) { 0f },
            energyCurve = List(128) { .7f },
            shortTermLufsCurve = curve, integratedLufs = -14f, loudSectionP90Lufs = -14f,
            structure = if (gridless) SongStructureV3() else SongStructureV3(
                sections = listOf(
                    StructureSectionV3(0, 8_000, type = SectionType.INTRO, energy = .4f, confidence = .8f),
                    StructureSectionV3(8_000, DURATION, type = SectionType.VERSE, energy = .7f, confidence = .8f),
                ),
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) },
            ),
            keyCamelot = "8A", keyConfidence = .9f,
        )
    }

    private companion object {
        const val DURATION = 220_000L
        const val CURVE = 218
        val FLAT = List(CURVE) { -14f }
    }
}
