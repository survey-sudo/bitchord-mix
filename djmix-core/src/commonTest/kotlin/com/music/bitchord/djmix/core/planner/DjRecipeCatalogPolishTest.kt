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
        assertTrue(recipe.requirements.requiresBeatMatch)
        assertEquals(0.12, recipe.requirements.maxTempoGap)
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
        assertTrue(selected.abruptness == AbruptnessClass.SMOOTH || selected.id in setOf("C2", "C6", "F6"), plan.recipeId)
        assertFalse(selected.isCut || selected.isDropRecipe, plan.recipeId)
    }

    @Test
    fun beatMatchedFestivalPairDoesNotPickF5Tunnel() {
        val request = festivalDanceRequest(124.0)
        val catalog = listOf(BuiltInRecipeCatalog.S1, BuiltInRecipeCatalog.F5.copy(enabled = true))
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(request, catalog)).value
        assertEquals("S1", plan.recipeId)
        assertTrue(plan.topScores.any { it.recipeId == "F5" })
    }

    @Test
    fun tempoGapFestivalPairCanSelectF5Tunnel() {
        val request = festivalDanceRequest(100.0)
        val catalog = listOf(BuiltInRecipeCatalog.S1, BuiltInRecipeCatalog.F5.copy(enabled = true))
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(request, catalog)).value
        assertEquals("F5", plan.recipeId)
    }

    private fun festivalDanceRequest(outBpm: Double) = PlannerRequest(
        1L, dropSectionTrack("in", outBpm).copy(trackId = "dance-out"), dropSectionTrack("in", 124.0),
        djLevel = DjLevel.FESTIVAL, positionMs = 0L, outGenus = "DANCE", inGenus = "DANCE",
        preferNoStemVariant = true,
    )

    @Test
    fun lateOutgoingBuildRidesIntoIncomingDropOnContinuousBridge() {
        val base = dropSectionTrack("out", 124.0)
        val barMs = TrackSignalOps.barDurationMs(base)
        fun section(startBar: Int, endBar: Int, type: SectionType, energy: Float) = StructureSectionV3(
            startBar * barMs, endBar * barMs, startBar, endBar, type, energy = energy,
        )
        val endBar = (base.durationMs / barMs).toInt()
        val out = base.copy(structure = base.structure.copy(sections = listOf(
            section(0, 64, SectionType.VERSE, 0.75f),
            section(64, 72, SectionType.BUILD, 0.85f),
            section(72, 80, SectionType.DROP, 0.90f),
            section(80, endBar, SectionType.OUTRO, 0.85f),
        )))
        val inn = dropSectionTrack("in", 124.0).copy(structure = SongStructureV3(sections = listOf(
            section(0, 16, SectionType.INTRO, 0.80f),
            section(16, 24, SectionType.DROP, 0.90f),
            section(24, endBar, SectionType.OUTRO, 0.85f),
        )))
        val request = PlannerRequest(
            1L, out, inn, djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = true,
        )
        for (recipe in listOf(BuiltInRecipeCatalog.F1, BuiltInRecipeCatalog.F8)) {
            val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(request, listOf(recipe)), recipe.id).value
            assertEquals(TransitionGeometry.BRIDGE, plan.geometry, recipe.id)
            assertEquals(64L * barMs, plan.frozenExitMs, recipe.id)
            assertEquals(72L * barMs, plan.swapDownbeatMs, recipe.id)
            assertEquals(8L * barMs, plan.frozenEntryMs, recipe.id)
            assertTrue(plan.placementReasons.any { CandidateGenerator.BUILD_RIDE_EXIT_TAG in it }, recipe.id)
            val expectedKnotBars = if (recipe.isCut) listOf(0L, 8L) else listOf(0L, 8L, 16L)
            assertEquals(expectedKnotBars.map { it * barMs }, plan.tempoKnots.map { it.mixTimeMs }, recipe.id)

            val ride = CandidateGenerator.generateForRecipe(request, recipe, barMs, barMs, 0.0).single {
                it.isBuildToDropRide && it.exitMs == plan.frozenExitMs && it.entryMs == plan.frozenEntryMs
            }
            assertEquals(16L * barMs, ride.entryDropMs, recipe.id)
            val misaligned = ride.copy(entryDropMs = 18L * barMs)
            val refusal = assertIs<PlacementVerdict.Rejected>(
                PlacementEvaluator.evaluate(request, misaligned, recipe, tempoDeltaPct = 0.0, harmonyScore = 1.0),
            )
            assertEquals(RefusalReason.NO_INCOMING_DROP, refusal.reason)
        }
    }

    @Test
    fun routineBlendWaitsForLateBodyWhileBuildToDropUnlocksEarlierClimax() {
        val base = dropSectionTrack("out", 120.0)
        // The file is 240s long and its audible tail ends at 210s.
        val out = base.copy(audibleEndMs = 210_000L, structure = SongStructureV3(sections = listOf(
            StructureSectionV3(0L, 140_000L, type = SectionType.VERSE, energy = 0.80f),
            StructureSectionV3(140_000L, 144_000L, type = SectionType.BUILD, energy = 0.85f),
            StructureSectionV3(144_000L, 152_000L, type = SectionType.DROP, energy = 0.90f),
            StructureSectionV3(152_000L, 180_000L, type = SectionType.VERSE, energy = 0.80f),
            StructureSectionV3(180_000L, 194_000L, type = SectionType.CHORUS, energy = 0.85f),
            StructureSectionV3(194_000L, 210_000L, type = SectionType.OUTRO, energy = 0.80f),
        )))
        val inn = dropSectionTrack("in", 120.0)
        val request = PlannerRequest(
            1L, out, inn, djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true,
        )
        val barMs = TrackSignalOps.barDurationMs(out)
        val phraseMs = TrackSignalOps.phraseBars(out) * barMs
        val routineFloor = PlacementEvaluator.routineExitFloorMs(out, barMs, phraseMs)
        val highlightFloor = PlacementEvaluator.minMusicalExitMs(out, barMs, phraseMs)
        val s1 = BuiltInRecipeCatalog.S1
        assertTrue(CandidateGenerator.generateForRecipe(request, s1, barMs, barMs, 0.0).all { it.exitMs >= routineFloor })
        val routine = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(request, listOf(s1)),
        ).value
        assertTrue(routine.frozenExitMs >= routineFloor)
        val highlight = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(request, listOf(BuiltInRecipeCatalog.C7)),
        ).value
        assertTrue(highlight.frozenExitMs < highlightFloor)
        assertEquals(144_000L, highlight.swapDownbeatMs)
        assertTrue(highlight.swapDownbeatMs in highlightFloor until routineFloor)
        assertTrue(highlight.placementReasons.any { CandidateGenerator.BUILD_RIDE_EXIT_TAG in it })
    }

    @Test
    fun upbeatToUpbeatSkipsLongAmbientIntroToGroove() {
        val base = dropSectionTrack("in", 120.0)
        val barMs = TrackSignalOps.barDurationMs(base)
        val out = base.copy(trackId = "upbeat", energyCurve = listOf(0.85f))
        val inn = base.copy(trackId = "ambient-intro", structure = SongStructureV3(sections = listOf(
            StructureSectionV3(0L, 24L * barMs, type = SectionType.INTRO, energy = 0.20f),
            StructureSectionV3(24L * barMs, base.durationMs, type = SectionType.CHORUS, energy = 0.85f),
        )))
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(
            PlannerRequest(1L, out, inn, djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true),
            listOf(BuiltInRecipeCatalog.S1),
        )).value
        assertEquals(16L * barMs, plan.frozenEntryMs)
        assertTrue(plan.placementReasons.any { CandidateGenerator.ENTRY_GROOVE_TAG in it })
    }

    @Test
    fun buildupToBuildupMatchesIncomingHeadBuildup() {
        val base = dropSectionTrack("out", 120.0)
        val barMs = TrackSignalOps.barDurationMs(base)
        fun section(startBar: Int, endBar: Int, type: SectionType, energy: Float) = StructureSectionV3(
            startBar * barMs, endBar * barMs, startBar, endBar, type, energy = energy,
        )
        val out = base.copy(structure = base.structure.copy(sections = listOf(
            section(0, 68, SectionType.VERSE, 0.75f),
            section(68, 76, SectionType.PRE_CHORUS, 0.75f),
            section(76, 80, SectionType.VERSE, 0.75f),
            section(80, 88, SectionType.CHORUS, 0.75f),
            section(88, 98, SectionType.OUTRO, 0.75f),
        )))
        val inn = dropSectionTrack("in", 120.0).copy(structure = SongStructureV3(sections = listOf(
            section(0, 16, SectionType.INTRO, 0.20f),
            section(16, 24, SectionType.BUILD, 0.75f),
            section(24, 120, SectionType.CHORUS, 0.90f),
        )))
        val request = PlannerRequest(1L, out, inn, djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = true)
        val recipe = BuiltInRecipeCatalog.F3
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(request, listOf(recipe))).value
        assertEquals(16L * barMs, plan.frozenEntryMs)
        assertTrue(plan.placementReasons.any { CandidateGenerator.ENTRY_BUILDUP_TAG in it })

        val candidates = CandidateGenerator.generateForRecipe(request, recipe, barMs, barMs, 0.0)
        val preChorusHandoff = candidates.first {
            it.exitMs == 68L * barMs && it.overlapBars == 8 && it.entryMs == 16L * barMs && it.isClimaxHandoff
        }
        val routineFloor = PlacementEvaluator.routineExitFloorMs(out, barMs, TrackSignalOps.phraseBars(out) * barMs)
        assertTrue(preChorusHandoff.exitMs < routineFloor)
        assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(request, preChorusHandoff, recipe, 0.0, 1.0))
        assertTrue(candidates.filter { it.entryMs == 0L }.all { !it.isClimaxHandoff && it.exitMs >= routineFloor })
    }

    @Test
    fun repeatableHookPhraseUnlocksLoopExtend() {
        val base = dropSectionTrack("out", 120.0)
        // vc103: C5 (Loop extend) unlocks on vocal-free repeatable hooks (vocal <= 0.20)
        // and forbids looping sung bars (vocal > 0.20).
        val out = base.copy(
            vocalPresence50fps = base.vocalPresence50fps.map { 0.15f },
            structure = SongStructureV3(sections = listOf(
                StructureSectionV3(0L, 32_000L, type = SectionType.VERSE, energy = 0.55f),
                StructureSectionV3(32_000L, 48_000L, type = SectionType.HOOK, energy = 0.78f),
                StructureSectionV3(48_000L, 144_000L, type = SectionType.VERSE, energy = 0.55f),
                StructureSectionV3(144_000L, 196_000L, type = SectionType.HOOK, energy = 0.78f),
            )),
        )
        val request = PlannerRequest(
            1L, out, dropSectionTrack("in", 120.0), djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true,
        )
        val recipe = BuiltInRecipeCatalog.C5
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(request, listOf(recipe))).value
        assertEquals("C5", plan.recipeId)
        assertEquals(TransitionGeometry.LOOP, plan.geometry)
        assertTrue(plan.frozenExitMs in 144_000L until 196_000L)
        val barMs = TrackSignalOps.barDurationMs(out)
        assertTrue(TrackSignalOps.isRepeatableHookPhrase(out, plan.frozenExitMs, barMs))
        val unmeasured = out.copy(
            vocalPresence50fps = emptyList(),
            structure = out.structure.copy(sections = out.structure.sections.map { it.copy(energy = 0f) }),
        )
        assertFalse(TrackSignalOps.isRepeatableHookPhrase(unmeasured, plan.frozenExitMs, barMs))

        val sungOut = out.copy(vocalPresence50fps = out.vocalPresence50fps.map { 0.35f })
        val sungRequest = request.copy(outTrack = sungOut)
        assertTrue(
            CandidateGenerator.generateForRecipe(sungRequest, recipe, barMs, barMs, 0.0)
                .none { it.geometry == TransitionGeometry.LOOP },
            "C5 must not generate LOOP candidates on sung bars (vocal > 0.20)",
        )
        assertIs<MixOutcome.Refused>(PairPlanner.plan(sungRequest, listOf(recipe)))
    }

    @Test
    fun tightVocalSeamBeatsDeadIntroGap() {
        val base = dropSectionTrack("in", 120.0)
        val barMs = TrackSignalOps.barDurationMs(base)
        val exitMs = 80L * barMs
        val chorusMs = 16L * barMs
        val out = base.copy(
            trackId = "vocal-out", energyCurve = listOf(0.75f),
            vocalPresence50fps = base.vocalPresence50fps.mapIndexed { i, _ ->
                if (i * TrackSignalOps.VOCAL_FRAME_MS in (exitMs + barMs) until (exitMs + 6L * barMs)) 0.75f else 0f
            },
        )
        val inn = base.copy(
            energyCurve = List(240) { if (it * 1_000L < chorusMs) 0.30f else 0.78f },
            vocalPresence50fps = base.vocalPresence50fps.mapIndexed { i, _ ->
                if (i * TrackSignalOps.VOCAL_FRAME_MS >= chorusMs) 0.78f else 0f
            },
            structure = SongStructureV3(sections = listOf(
                StructureSectionV3(0L, chorusMs, type = SectionType.INTRO, energy = 0.30f),
                StructureSectionV3(chorusMs, base.durationMs, type = SectionType.CHORUS, energy = 0.78f),
            )),
        )
        val request = PlannerRequest(1L, out, inn, djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = true)
        val recipe = BuiltInRecipeCatalog.F6
        val candidates = CandidateGenerator.generateForRecipe(request, recipe, barMs, barMs, 0.0).filter {
            it.exitMs == exitMs && it.overlapBars == 8 && it.geometry == TransitionGeometry.BRIDGE
        }
        // vc103: the pre-vocal 8-bar landing is now tagged as a verified build/groove
        // entry (the old ENTRY_SPOTLIGHT_TAG was superseded by the energy-aware anchors).
        val spotlight = candidates.single { it.entryMs == 8L * barMs }
        val intro = candidates.single { it.entryMs == 0L }
        val tight = assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(request, spotlight, recipe, 0.0, 1.0))
        val gap = assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(request, intro, recipe, 0.0, 1.0))
        assertTrue("tight vocal seam" in tight.reasons)
        assertEquals(0.36, tight.components.exitScore - gap.components.exitScore, absoluteTolerance = 0.000001)
        assertTrue(tight.placementScore > gap.placementScore)
    }

    @Test
    fun upbeatFestivalPairPrefersExpressiveCraftOverDryFade() {
        val base = festivalDanceRequest(124.0)
        val request = base.copy(
            outTrack = base.outTrack.copy(energyCurve = listOf(0.76f)),
            inTrack = base.inTrack.copy(energyCurve = listOf(0.78f)),
        )
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(request)).value
        // vc104: F_LOOP_CARRY (loop-stem carry) is a legitimate expressive-craft festival move.
        assertTrue(plan.recipeId in setOf("F1", "F3", "F4", "F8", "F11", "C5", "C7", "F_LOOP_CARRY"), plan.recipeId)
    }

    @Test
    fun f12RefusesUnbeatmatchedPair() {
        val out = dropSectionTrack("out-unmatched", 100.0)
        val inn = dropSectionTrack("in-unmatched", 115.0)
        val catalogs = listOf(
            listOf(BuiltInRecipeCatalog.F12),
            listOf(BuiltInRecipeCatalog.fromRecipeV2(requireNotNull(RecipeRegistry.builtIn("F12")))),
        )
        for (catalog in catalogs) {
            val refused = assertIs<MixOutcome.Refused>(
                PairPlanner.plan(
                    PlannerRequest(1L, out, inn, djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = true),
                    catalog,
                ),
            )
            assertEquals(RefusalReason.TEMPO_GAP_EXCEEDED, refused.reason)
        }

        val matchedOut = dropSectionTrack("out-matched", 124.0)
        val matchedIn = dropSectionTrack("in-matched", 126.0)
        for (catalog in catalogs) {
            val ok = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
                PairPlanner.plan(
                    PlannerRequest(1L, matchedOut, matchedIn, djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = true),
                    catalog,
                ),
            ).value
            assertEquals("F12", ok.recipeId)
        }
    }

    @Test
    fun f1RefusesDropFreeTrack() {
        fun dropFreeTrack(id: String, bpm: Double): TrackAnalysisV3 {
            val base = dropSectionTrack(id, bpm)
            return base.copy(
                structure = base.structure.copy(
                    sections = listOf(
                        StructureSectionV3(0L, 32_000L, type = SectionType.INTRO, energy = 0.5f),
                        StructureSectionV3(32_000L, 160_000L, type = SectionType.CHORUS, energy = 0.8f),
                        StructureSectionV3(160_000L, base.durationMs, type = SectionType.OUTRO, energy = 0.5f),
                    ),
                    drops = emptyList(),
                ),
            )
        }
        val out = dropFreeTrack("out-nodrop", 124.0)
        val noDropIn = dropFreeTrack("in-nodrop", 124.0)
        val dropIn = dropSectionTrack("in-withdrop", 124.0)
        val dropCatalogs = listOf(
            listOf(BuiltInRecipeCatalog.F1),
            listOf(BuiltInRecipeCatalog.fromRecipeV2(requireNotNull(RecipeRegistry.builtIn("F1")))),
            listOf(BuiltInRecipeCatalog.F11),
            listOf(BuiltInRecipeCatalog.fromRecipeV2(requireNotNull(RecipeRegistry.builtIn("F11")))),
        )
        for (catalog in dropCatalogs) {
            val refused = assertIs<MixOutcome.Refused>(
                PairPlanner.plan(
                    PlannerRequest(1L, out, noDropIn, djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = true),
                    catalog,
                ),
            )
            assertEquals(RefusalReason.NO_INCOMING_DROP, refused.reason)

            val ok = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
                PairPlanner.plan(
                    PlannerRequest(1L, out, dropIn, djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = true),
                    catalog,
                ),
            ).value
            assertEquals(catalog.single().id, ok.recipeId)
        }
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
    @Test
    fun neverSkipsVerse1ToJumpToChorus1() {
        val base = dropSectionTrack("in", 120.0)
        val incoming = base.copy(durationMs = 200_000L, audibleEndMs = 200_000L,
            structure = SongStructureV3(sections = listOf(
                StructureSectionV3(0L, 16_000L, type = SectionType.INTRO),
                StructureSectionV3(16_000L, 48_000L, type = SectionType.VERSE, vocal = 0.8f),
                StructureSectionV3(48_000L, 80_000L, type = SectionType.CHORUS),
            )))
        for (level in DjLevel.entries) {
            val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(
                PlannerRequest(1L, dropSectionTrack("out", 120.0), incoming, djLevel = level,
                    positionMs = 0L, preferNoStemVariant = true),
            ), level.toString()).value
            assertTrue(plan.frozenEntryMs in 0L..16_000L, "$level entry ${plan.frozenEntryMs}")
        }
    }

    @Test
    fun neverCutsOffVerse2AndFinalChorusOnTwoChorusSong() {
        val base = dropSectionTrack("out", 120.0)
        val out = base.copy(durationMs = 210_000L, audibleEndMs = 210_000L,
            structure = SongStructureV3(sections = listOf(
                StructureSectionV3(0L, 20_000L, type = SectionType.INTRO),
                StructureSectionV3(20_000L, 100_000L, type = SectionType.VERSE),
                StructureSectionV3(100_000L, 116_000L, type = SectionType.CHORUS),
                StructureSectionV3(116_000L, 146_000L, type = SectionType.VERSE),
                StructureSectionV3(146_000L, 162_000L, type = SectionType.CHORUS),
                StructureSectionV3(162_000L, 176_000L, type = SectionType.BRIDGE),
                StructureSectionV3(176_000L, 194_000L, type = SectionType.CHORUS),
                StructureSectionV3(194_000L, 210_000L, type = SectionType.OUTRO),
            )))
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(
            PlannerRequest(1L, out, dropSectionTrack("in", 120.0), djLevel = DjLevel.CLUB,
                positionMs = 0L, preferNoStemVariant = true),
        )).value
        assertTrue(plan.frozenExitMs >= 146_000L, "exit ${plan.frozenExitMs}")
    }

    @Test
    fun differentSongStructuresExitAtTheirOwnLandmarks() {
        val base = dropSectionTrack("out", 120.0).copy(durationMs = 200_000L, audibleEndMs = 200_000L)
        fun song(end: Long) = base.copy(structure = SongStructureV3(sections = listOf(
            StructureSectionV3(0L, end - 16_000L, type = SectionType.VERSE),
            StructureSectionV3(end - 16_000L, end, type = SectionType.CHORUS),
            StructureSectionV3(end, 200_000L, type = SectionType.OUTRO),
        )))
        fun plan(out: TrackAnalysisV3, recipe: RecipeCatalogEntry, level: DjLevel): TransitionPlanV1 =
            assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(
                PlannerRequest(1L, out, dropSectionTrack("in", 120.0), djLevel = level,
                    positionMs = 0L, preferNoStemVariant = true), listOf(recipe),
            )).value
        val a = plan(song(144_000L), BuiltInRecipeCatalog.S1, DjLevel.CLUB)
        val build = base.copy(structure = SongStructureV3(sections = listOf(
            StructureSectionV3(0L, 160_000L, type = SectionType.VERSE),
            StructureSectionV3(160_000L, 168_000L, type = SectionType.BUILD),
            StructureSectionV3(168_000L, 176_000L, type = SectionType.DROP),
            StructureSectionV3(176_000L, 200_000L, type = SectionType.OUTRO),
        )))
        val b = plan(build, BuiltInRecipeCatalog.C7, DjLevel.CLUB)
        val c = plan(song(176_000L), BuiltInRecipeCatalog.S1, DjLevel.CLUB)
        assertTrue(a.frozenExitMs < b.frozenExitMs && b.frozenExitMs < c.frozenExitMs,
            "exits ${a.frozenExitMs}, ${b.frozenExitMs}, ${c.frozenExitMs}")
    }

}
