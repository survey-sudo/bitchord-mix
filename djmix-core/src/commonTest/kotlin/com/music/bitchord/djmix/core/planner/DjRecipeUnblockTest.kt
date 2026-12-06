package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.recipes.CanonicalFixture
import com.music.bitchord.djmix.core.recipes.ChoreoGuard
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeLinter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DjRecipeUnblockTest {
    private fun mergedCatalog() = BuiltInRecipeCatalog.mergeOverrides(RecipeRegistry.all()).associateBy { it.id }

    @Test
    fun bundledOverridesPreserveCutClassification() {
        val catalog = mergedCatalog()
        for (id in listOf("C2", "C7", "F1", "F5", "F10")) {
            assertTrue(catalog.getValue(id).isCut, "$id must remain a cut after merging")
        }
    }

    @Test
    fun exactCueAndLoopRecipesGenerateTheExpectedGeometries() {
        val barMs = 2_000L
        val track = TrackAnalysisV3(
            trackId = "out", durationMs = 120_000L, audibleEndMs = 120_000L,
            bpm = 120.0, gridConfidence = 0.9f,
            downbeatsMs = (0L until 120_000L step barMs).toList(),
            structure = SongStructureV3(
                sections = listOf(StructureSectionV3(0L, 120_000L, type = SectionType.INSTRUMENTAL, loopable = true)),
                drops = listOf(DropEventV3(32_000L)),
            ),
        )
        val request = PlannerRequest(1L, track, track.copy(trackId = "in"), djLevel = DjLevel.FESTIVAL, positionMs = 0L)
        val catalog = mergedCatalog()
        fun geometries(id: String, noStem: Boolean = false, tempoDeltaPct: Double = 0.0): Set<TransitionGeometry> =
            CandidateGenerator.generateForRecipe(
                request.copy(preferNoStemVariant = noStem), catalog.getValue(id), barMs, barMs, tempoDeltaPct,
            ).map { it.geometry }.toSet()

        assertEquals(setOf(TransitionGeometry.STRAIGHT), geometries("C3"))
        assertEquals(setOf(TransitionGeometry.BRIDGE, TransitionGeometry.LOOP), geometries("C3", noStem = true))
        for (id in listOf("C7", "F11")) {
            assertEquals(setOf(TransitionGeometry.STRAIGHT), geometries(id), id)
        }
        assertEquals(setOf(TransitionGeometry.STRAIGHT, TransitionGeometry.LOOP), geometries("F1"))
        assertEquals(setOf(TransitionGeometry.STRAIGHT), geometries("F10"))
        assertTrue(requireNotNull(RecipeRegistry.builtIn("F10")).enabled)
        assertEquals(setOf(TransitionGeometry.BRIDGE, TransitionGeometry.LOOP), geometries("S1"))
        assertEquals(setOf(TransitionGeometry.STRAIGHT, TransitionGeometry.LOOP), geometries("S1", noStem = true))
        assertEquals(setOf(TransitionGeometry.STRAIGHT), geometries("F12"))
    }

    @Test
    fun catalogLintsAndAcapellaRideMetadataMatches() {
        val recipes = RecipeRegistry.all()
        val report = RecipeLinter.lintAll(recipes)
        assertTrue(report.passed, report.errors.joinToString { "${it.recipeId}: ${it.message}" })
        val c3 = recipes.single { it.id == "C3" }
        assertFalse(c3.requirements.requiresHarmony)
        assertEquals(6, c3.requirements.minStemCount)
        assertEquals(6, c3.requirements.requiredStems.size)
        assertEquals(listOf(8, 16), c3.lengthOptionsBars)
        assertEquals(c3.requirements.requiredStems, BuiltInRecipeCatalog.C3.requiredStems)
        assertFalse(BuiltInRecipeCatalog.C3.requiresHarmony)
        assertEquals(8, BuiltInRecipeCatalog.C3.defaultOverlapBars)
        assertEquals(4, BuiltInRecipeCatalog.C3.minOverlapBars)
    }

    @Test
    fun acapellaRideCompilesBothVariantsWithoutBassClash() {
        val recipe = requireNotNull(RecipeRegistry.builtIn("C3"))
        val fixture = CanonicalFixture(release = 16.0)
        val plan = fixture.plan(recipe).copy(geometry = TransitionGeometry.STRAIGHT)
        val outRegion = fixture.region(DeckTarget.OUT)
        val inRegion = fixture.region(DeckTarget.IN)
        val stems = recipe.requirements.requiredStems.map { (deck, kind) ->
            val region = if (deck == DeckTarget.OUT) outRegion else inRegion
            StemRegionRef(deck, kind, region.trackId, region.startMs, region.endMs, sampleRateHz = fixture.sr)
        }
        for (noStem in listOf(false, true)) {
            val result = RecipeInterpreter.compileFrozen(
                recipe, plan, fixture.geometry, outRegion, inRegion,
                stems = if (noStem) emptyList() else stems, useNoStemVariant = noStem,
            )
            if (noStem) {
                assertEquals("forbidden_legacy_filter", assertIs<MixOutcome.Refused>(result).detail)
                continue
            }
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(result, "C3/noStem=$noStem: $result").value
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ChoreoGuard.validate(script, plan))
            val bassLanes = script.envelopes.filter { it.kind == EnvelopeKind.STEM_BASS }
            assertEquals(2, bassLanes.size)
            for (lane in bassLanes) {
                assertEquals(0.25, lane.timesSec.last() - lane.timesSec[lane.timesSec.lastIndex - 1])
            }
        }
    }
}
