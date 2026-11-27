package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.recipes.CanonicalFixture
import com.music.bitchord.djmix.core.recipes.ChoreoGuard
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeLinter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DjRecipeCatalogPolishTest {
    @Test
    fun bassTradeV2CompilesItsAuthoredDryShelves() {
        val recipe = requireNotNull(RecipeRegistry.builtIn("F12"))
        val report = RecipeLinter.lintRecipe(recipe)
        assertTrue(report.passed, report.errors.joinToString { it.message })
        assertTrue("sol-v2" in recipe.description)
        assertFalse(recipe.requirements.requiresBeatMatch)
        assertTrue(recipe.noStemSteps.none { it is RecipeStepV2.SwapLows })
        for (bars in recipe.lengthOptionsBars) {
            val fixture = CanonicalFixture(release = bars * 2.0)
            val plan = fixture.plan(recipe).copy(geometry = TransitionGeometry.STRAIGHT)
            val result = RecipeInterpreter.compileFrozen(
                recipe, plan, fixture.geometry, fixture.region(DeckTarget.OUT), fixture.region(DeckTarget.IN),
                useNoStemVariant = true,
            )
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(result, "$bars bars: $result").value
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ChoreoGuard.validate(script, plan))
            assertTrue(script.envelopes.any { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.LOW_DB && 3.5f in it.values })
        }
    }

    @Test
    fun stemRecipesDeclareEveryAuthoredStemLane() {
        val counts = mapOf("C1" to 6, "C4" to 5, "F1" to 4, "F3" to 8, "F4" to 5, "F8" to 5)
        for ((id, count) in counts) {
            val recipe = requireNotNull(RecipeRegistry.builtIn(id))
            val requirements = recipe.requirements
            val authored = recipe.steps.filterIsInstance<RecipeStepV2.LaneCurve>().mapNotNull { lane ->
                val stem = when (lane.kind) {
                    EnvelopeKind.STEM_BASS -> StemKind.BASS
                    EnvelopeKind.STEM_DRUMS -> StemKind.DRUMS
                    EnvelopeKind.STEM_VOCALS -> StemKind.VOCALS
                    EnvelopeKind.STEM_OTHER -> StemKind.OTHER
                    else -> null
                }
                stem?.let { DeckStemRequirement(lane.deck, it) }
            }.toSet()
            assertTrue(requirements.requiredStems.containsAll(authored), "$id has undeclared lanes: ${authored - requirements.requiredStems}")
            assertEquals(count, requirements.requiredStems.size, id)
            assertEquals(requirements.requiredStems.size, requirements.minStemCount, id)
            assertEquals(requirements.requiredStems, BuiltInRecipeCatalog.byId(id)?.requiredStems, id)
        }
    }

    @Test
    fun longFestivalBlendsOfferEightBars() {
        for (id in listOf("F3", "F4", "F6")) {
            val recipe = requireNotNull(RecipeRegistry.builtIn(id))
            assertTrue(8 in recipe.lengthOptionsBars, id)
            assertEquals(recipe.lengthOptionsBars.first(), BuiltInRecipeCatalog.byId(id)?.defaultOverlapBars, id)
        }
    }

    @Test
    fun enabledDryVariantsHaveNoNarrowDeepShelfSwap() {
        for (recipe in RecipeRegistry.all().filter { it.enabled }) {
            val swaps = recipe.noStemSteps.filterIsInstance<RecipeStepV2.SwapLows>()
            assertTrue(swaps.none { it.widthBeats <= 0.25 && it.inLowBeforeDb <= -18f }, recipe.id)
        }
        val s1 = requireNotNull(RecipeRegistry.builtIn("S1")).noStemSteps.filterIsInstance<RecipeStepV2.SwapLows>().single()
        assertEquals(1.0, s1.widthBeats)
        assertEquals(-6f, s1.inLowBeforeDb)
        // S2 holds OUT=1 and IN=0.85 at SWAP, unlike S1's equal-power midpoint.
        val s2 = requireNotNull(RecipeRegistry.builtIn("S2")).noStemSteps.filterIsInstance<RecipeStepV2.SwapLows>().single()
        assertEquals(0.5, s2.widthBeats)
        assertEquals(-10f, s2.inLowBeforeDb)
    }

    private fun dropSectionTrack(id: String, bpm: Double): TrackAnalysisV3 {
        val durationMs = 240_000L
        val barMs = (240_000.0 / bpm).roundToLong().coerceAtLeast(1000L)
        val beatMs = barMs / 4L
        val totalBars = (durationMs / barMs).toInt()
        fun sec(startBar: Int, endBar: Int, type: SectionType, energy: Float) = StructureSectionV3(
            startMs = startBar * barMs, endMs = endBar * barMs,
            startBar = startBar, endBar = endBar, type = type, energy = energy,
        )
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = 0.9f,
            beatsMs = (0L until durationMs step beatMs).toList(),
            downbeatsMs = (0L until durationMs step barMs).toList(),
            keyCamelot = "8A", keyConfidence = 0.85f,
            vocalPresence50fps = List((durationMs / 20L).toInt()) { 0.05f },
            structure = SongStructureV3(
                sections = listOf(
                    sec(0, 16, SectionType.INTRO, 0.5f),
                    sec(16, 32, SectionType.CHORUS, 0.8f),
                    sec(32, 40, SectionType.DROP, 0.9f),
                    sec(40, if (id == "out") 72 else totalBars, SectionType.OUTRO, 0.5f),
                ) + if (id == "out") listOf(
                    sec(72, 80, SectionType.DROP, 0.9f),
                    sec(80, totalBars, SectionType.OUTRO, 0.5f),
                ) else emptyList(),
                phrases = (0L until durationMs step barMs * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) },
                drops = emptyList(),
            ),
            silentIntroEndMs = 0L, audibleEndMs = if (id == "out") 196_000L else durationMs,
        )
    }

    @Test
    fun dropSectionsWithEmptyExplicitDropsUnlockDropRecipesNoStem() {
        for ((outBpm, inBpm) in listOf(124.0 to 124.0, 126.0 to 124.0)) {
            val out = dropSectionTrack("out", outBpm)
            val inn = dropSectionTrack("in", inBpm)
            assertTrue(out.structure.drops.isEmpty() && inn.structure.drops.isEmpty())
            for (id in listOf("F8", "F1", "C7")) {
                val entry = requireNotNull(BuiltInRecipeCatalog.byId(id))
                val request = PlannerRequest(
                    1L, out, inn, djLevel = entry.level, positionMs = 0L, preferNoStemVariant = true,
                )
                val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
                    PairPlanner.plan(request, listOf(entry)), "$id ${outBpm}->$inBpm no-stem",
                ).value
                assertEquals(id, plan.recipeId)
                val recipe = requireNotNull(RecipeRegistry.builtIn(id))
                val loop = recipe.requirements.requiresOutLoop || recipe.steps.any {
                    it is RecipeStepV2.ConfigureFx &&
                        it.fx in setOf(RecipeFxType.LOOP, RecipeFxType.ROLL, RecipeFxType.LOOP_ROLL)
                }
                val fixture = CanonicalFixture(release = recipe.lengthOptionsBars.first() * 2.0, outLoop = loop)
                assertIs<MixOutcome.Ok<TransitionScriptV1>>(
                    RecipeInterpreter.compileFrozen(
                        recipe, fixture.plan(recipe), fixture.geometry,
                        fixture.region(DeckTarget.OUT), fixture.region(DeckTarget.IN),
                        useNoStemVariant = true,
                    ),
                    "$id compileFrozen no-stem ${outBpm}->$inBpm",
                )
            }
        }
    }

    @Test
    fun acapellaOnlyRecipesRemainRefusedNoStem() {
        for ((outBpm, inBpm) in listOf(124.0 to 124.0, 126.0 to 124.0)) {
            val out = dropSectionTrack("out", outBpm)
            val inn = dropSectionTrack("in", inBpm)
            for (id in listOf("C3", "F4")) {
                val entry = requireNotNull(BuiltInRecipeCatalog.byId(id))
                val request = PlannerRequest(
                    1L, out, inn, djLevel = entry.level, positionMs = 0L, preferNoStemVariant = true,
                )
                assertIs<MixOutcome.Refused>(
                    PairPlanner.plan(request, listOf(entry)), "$id ${outBpm}->$inBpm must refuse no-stem",
                )
            }
        }
    }

    @Test
    fun earlyOnlyOutgoingDropCannotUnlockDoubleDrop() {
        val out = dropSectionTrack("in", 124.0).copy(trackId = "out")
        val inn = dropSectionTrack("in", 124.0)
        val result = PairPlanner.plan(
            PlannerRequest(1L, out, inn, djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = true),
            listOf(BuiltInRecipeCatalog.F8),
        )
        assertIs<MixOutcome.Refused>(result)
    }

    @Test
    fun mellowIncomingPrefersOutgoingMellowOutro() {
        val base = dropSectionTrack("in", 120.0)
        val out = base.copy(
            trackId = "upbeat", durationMs = 200_000L, audibleEndMs = 196_000L,
            energyCurve = List(200) { if (it < 130) 0.85f else 0.25f },
            structure = SongStructureV3(sections = listOf(
                StructureSectionV3(0L, 130_000L, type = SectionType.CHORUS, energy = 0.85f),
                StructureSectionV3(130_000L, 196_000L, type = SectionType.OUTRO, energy = 0.25f),
            )),
        )
        val inn = base.copy(trackId = "mellow", energyCurve = List(240) { 0.25f })
        val result = PairPlanner.plan(PlannerRequest(
            1L, out, inn, djLevel = DjLevel.FESTIVAL, positionMs = 0L,
            preferNoStemVariant = true, transitionsSinceLastAbrupt = 20,
        ))
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(result).value
        val selected = requireNotNull(BuiltInRecipeCatalog.byId(plan.recipeId))
        assertTrue(plan.frozenExitMs >= 130_000L, "exit ${plan.frozenExitMs}")
        assertTrue(selected.abruptness == AbruptnessClass.SMOOTH || selected.id in setOf("C2", "C6", "F5", "F6"), plan.recipeId)
        assertFalse(selected.isCut || selected.isDropRecipe, plan.recipeId)
    }

    @Test
    fun incompatibleCamelotDoesNotMaskOtherRefusals() {
        val out = dropSectionTrack("out", 87.0).copy(keyCamelot = "1A")
        val inn = dropSectionTrack("in", 87.0).copy(keyCamelot = "7B")
        val request = PlannerRequest(1L, out, inn, djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = true)
        val outcome = PairPlanner.plan(request, listOf(BuiltInRecipeCatalog.F4, BuiltInRecipeCatalog.F8))
        if (outcome is MixOutcome.Refused) {
            assertTrue(outcome.reason != RefusalReason.HARMONY_INCOMPATIBLE, outcome.detail)
            assertFalse(outcome.detail.startsWith("F4: incompatible Camelot keys"))
            assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(request))
        }
    }

    @Test
    fun duplicateResolvedCutKnotsKeepTheLastRetiringValue() {
        val candidate = TransitionCandidate(60_000L, 0L, 64_000L, 4, 8_000L, 2_000L, TransitionGeometry.STRAIGHT)
        val lane = RecipeStepV2.LaneCurve(
            DeckTarget.OUT, EnvelopeKind.GAIN,
            points = listOf(
                WaypointV2(StepTimeV2(RecipeAnchor.ZERO), 1f),
                WaypointV2(StepTimeV2(RecipeAnchor.SWAP), 1f),
                WaypointV2(StepTimeV2(RecipeAnchor.OVERLAP_FRAC, param = 0.5), 0f),
            ),
        )
        val recipe = BuiltInRecipeCatalog.S4.copy(outgoingGainLane = lane, outgoingNoStemGainLane = lane)
        for (noStem in listOf(false, true)) {
            val knots = PlacementEvaluator.outgoingGainKnots(candidate, recipe, noStem)
            assertEquals(listOf(0.0 to 1.0, 0.5 to 0.0), knots)
            assertEquals(0.0, PlacementEvaluator.incomingVocalGainAt(knots, 0.5))
            assertEquals(0.0, PlacementEvaluator.incomingVocalGainAt(knots, 0.75))
        }
    }
}
