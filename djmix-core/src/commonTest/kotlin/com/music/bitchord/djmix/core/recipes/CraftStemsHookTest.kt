package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.StemRegionRef
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TeaseMask
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog
import com.music.bitchord.djmix.core.planner.ClubEnginePlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Prepared stems hook the craft tease masks: key-clash drum lead and vocal-clash vocal ducking. */
class CraftStemsHookTest {
    private val noteA = List(12) { if (it == 0) 1f else 0f }
    private val noteB = List(12) { if (it == 1) 1f else 0f }
    private val beatCount = 440

    private fun track(
        id: String,
        key: String,
        chroma: List<List<Float>> = emptyList(),
        vocal: List<Float> = emptyList(),
    ): TrackAnalysisV3 {
        val duration = 220_000L
        val beatMs = 500L
        val beats = (0 until beatCount).map { it * beatMs }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL, bpm = 120.0,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = vocal, energyCurve = List(128) { .7f },
            structure = SongStructureV3(
                sections = listOf(StructureSectionV3(0, duration, type = SectionType.INSTRUMENTAL, energy = .7f, loopable = true)),
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) },
            ),
            keyCamelot = key, keyConfidence = .9f, perBeatChroma = chroma,
        )
    }

    private fun request(
        out: TrackAnalysisV3,
        incoming: TrackAnalysisV3,
        stemsExpected: Boolean,
        preferNoStem: Boolean,
    ) = PlannerRequest(
        1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000, mixEnergy = 50,
        stemsExpected = stemsExpected, preferNoStemVariant = preferNoStem,
    )

    private fun at(lane: EnvelopeLane, time: Double): Float = ChoreoGuard.evaluateLaneAt(lane, time)

    private fun canonicalPlan(
        recipe: com.music.bitchord.djmix.core.contracts.RecipeV2,
        fixture: CanonicalFixture,
        blend: CraftBlend,
        params: Map<String, Double>,
        stems: Set<DeckStemRequirement>,
    ): TransitionPlanV1 {
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        return base.copy(
            mixEnergy = 50,
            recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0) + params,
            choreography = Vc108Choreography(
                DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true, craft = blend,
            ),
            requiredStems = stems,
        )
    }

    @Test
    fun craftKeyClashWithPreparedStemsStaysOnDryMasksWhileDrumLeadScriptStillPassesGuard() {
        val outChroma = List(beatCount) { if (it % 2 == 0) noteA else noteB }
        val inChroma = List(beatCount) { if (it % 2 == 0) noteB else noteA }
        val out = track("a", "8A", chroma = outChroma)
        val incoming = track("b", "10A", chroma = inChroma)
        val candidates = ClubEnginePlanner.generateCandidates(
            request(out, incoming, stemsExpected = true, preferNoStem = false),
            BuiltInRecipeCatalog.entries,
        ).candidates
        val craftPlans = candidates.filter {
            it.choreography?.craft?.move == CraftMove.MARRIED && it.choreography?.craft?.mask?.keyClash == true
        }
        assertTrue(craftPlans.isNotEmpty(), "no key-clashing married craft plan generated")
        val expectedStems = StemKind.entries.map { DeckStemRequirement(DeckTarget.IN, it) }.toSet()
        for (plan in craftPlans) {
            assertTrue(plan.requiredStems.isEmpty(), "${plan.planId}: ${plan.requiredStems}")
            assertTrue(plan.recipeParams["phraseDrumLead"] != 1.0, plan.planId)
            assertTrue(plan.recipeParams["craftVocalDuck"] != 1.0, plan.planId)
            assertFalse(plan.planId.endsWith("-drumlead"), plan.planId)
            assertFalse(plan.planId.endsWith("-vocduck"), plan.planId)
        }

        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val fixture = CanonicalFixture(release = 16.0)
        val blend = CraftBlend(CraftMove.MARRIED, 4, 4, TeaseMask(keyClash = true))
        val plan = canonicalPlan(
            recipe, fixture, blend,
            params = mapOf("phraseKeyClash" to 1.0, "phraseDrumLead" to 1.0),
            stems = expectedStems,
        )
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val inRegion = fixture.region(DeckTarget.IN, geometry)
        val stems = StemKind.entries.map { kind ->
            StemRegionRef(deck = DeckTarget.IN, stem = kind, trackId = inRegion.trackId,
                startMs = inRegion.startMs, endMs = inRegion.endMs, sampleRateHz = fixture.sr)
        }
        val compiled = RecipeInterpreter.compileFrozen(
            recipe, plan, geometry, fixture.region(DeckTarget.OUT, geometry), inRegion, stems = stems,
        )
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "compile refused: $compiled").value
        val curves = ClubEngineCurves(plan, plan.choreography!!)
        val strike = curves.strike
        val open = minOf(curves.release, strike + curves.beat)
        for (kind in listOf(EnvelopeKind.STEM_VOCALS, EnvelopeKind.STEM_OTHER, EnvelopeKind.STEM_BASS)) {
            val lane = assertNotNull(
                script.envelopes.firstOrNull { it.deck == DeckTarget.IN && it.kind == kind },
                "missing incoming $kind lane",
            )
            assertEquals(0f, at(lane, strike * .5), "B $kind should be muted before the strike")
            assertEquals(1f, at(lane, open + .01), "B $kind should open after the strike")
            assertEquals(1f, at(lane, curves.release), "B $kind should stay open")
        }
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            ScriptExecutionGuard.validateFrozen(script, plan),
            "key-clash craft drum lead must pass ScriptExecutionGuard",
        )
    }

    @Test
    fun craftVocalClashWithPreparedStemsDucksBAndUnmasksWithVocalSplits() {
        val vocal = List(11_000) { .5f }
        val out = track("a", "8A", vocal = vocal)
        val incoming = track("b", "8A", vocal = vocal)
        val candidates = ClubEnginePlanner.generateCandidates(
            request(out, incoming, stemsExpected = true, preferNoStem = false),
            BuiltInRecipeCatalog.entries,
        ).candidates
        val craftPlans = candidates.filter { it.choreography?.craft?.mask?.vocalClash == true }
        assertTrue(craftPlans.isNotEmpty(), "no vocal-clashing craft plan generated")
        val expectedStems = setOf(
            DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS),
            DeckStemRequirement(DeckTarget.IN, StemKind.VOCALS),
        )
        for (plan in craftPlans) {
            assertEquals(expectedStems, plan.requiredStems, plan.planId)
            assertEquals(1.0, plan.recipeParams["craftVocalDuck"], plan.planId)
            assertTrue(plan.planId.endsWith("-vocduck"), plan.planId)
        }

        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val fixture = CanonicalFixture(release = 16.0)
        val blend = CraftBlend(CraftMove.MARRIED, 4, 4, TeaseMask(vocalClash = true))
        val plan = canonicalPlan(
            recipe, fixture, blend,
            params = mapOf("craftVocalDuck" to 1.0),
            stems = expectedStems,
        )
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val outRegion = fixture.region(DeckTarget.OUT, geometry)
        val inRegion = fixture.region(DeckTarget.IN, geometry)
        val stems = listOf(DeckTarget.OUT to outRegion, DeckTarget.IN to inRegion).map { (deck, region) ->
            StemRegionRef(deck = deck, stem = StemKind.VOCALS, trackId = region.trackId,
                startMs = region.startMs, endMs = region.endMs, sampleRateHz = fixture.sr)
        }
        val compiled = RecipeInterpreter.compileFrozen(
            recipe, plan, geometry, outRegion, inRegion, stems = stems,
        )
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "compile refused: $compiled").value
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(.45f, rack.vocalUnmaskAmount)
        val lane = assertNotNull(
            script.envelopes.firstOrNull { it.deck == DeckTarget.IN && it.kind == EnvelopeKind.STEM_VOCALS },
            "missing incoming vocal duck lane",
        )
        val curves = ClubEngineCurves(plan, plan.choreography!!)
        val strike = curves.strike
        assertTrue(at(lane, 0.0) < 1f, "B vocal stem should start ducked")
        assertTrue(at(lane, strike * .5) < 1f, "B vocal stem should stay ducked through the tease")
        assertEquals(1f, at(lane, strike), "B vocal stem should be open on the strike")
        assertEquals(1f, at(lane, geometry.handoverMixSec), "B vocal stem must be neutral at handover")
        assertEquals(0.0, lane.timesSec.first())
        assertTrue(lane.timesSec.zipWithNext().all { (a, b) -> a < b }, "duck lane times must be strictly increasing")
        assertTrue(lane.timesSec.last() <= geometry.handoverMixSec + 1e-6)
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            ScriptExecutionGuard.validateFrozen(script, plan),
            "vocal-clash craft duck lane must pass ScriptExecutionGuard",
        )

        // Without prepared vocal splits the same plan compiles dry: no unmask, no duck lane.
        val dryCompiled = RecipeInterpreter.compileFrozen(
            recipe, plan, geometry, outRegion, inRegion, useNoStemVariant = true,
        )
        val dryScript = assertIs<MixOutcome.Ok<TransitionScriptV1>>(dryCompiled, "dry compile refused: $dryCompiled").value
        assertEquals(0f, assertNotNull(dryScript.vc108Rack).vocalUnmaskAmount)
        assertTrue(dryScript.envelopes.none { it.deck == DeckTarget.IN && it.kind == EnvelopeKind.STEM_VOCALS })
    }

    @Test
    fun dryCraftPlansKeepStemHooksOff() {
        val vocal = List(11_000) { .5f }
        val outVocal = track("a", "8A", vocal = vocal)
        val inVocal = track("b", "8A", vocal = vocal)
        val outChroma = List(beatCount) { if (it % 2 == 0) noteA else noteB }
        val inChroma = List(beatCount) { if (it % 2 == 0) noteB else noteA }
        val outKey = track("a", "8A", chroma = outChroma)
        val inKey = track("b", "10A", chroma = inChroma)
        val catalog = BuiltInRecipeCatalog.entries
        for ((out, incoming) in listOf(outVocal to inVocal, outKey to inKey)) {
            for (req in listOf(
                request(out, incoming, stemsExpected = false, preferNoStem = false),
                request(out, incoming, stemsExpected = true, preferNoStem = true),
            )) {
                val craft = ClubEnginePlanner.generateCandidates(req, catalog).candidates
                    .filter { it.choreography?.craft != null }
                assertTrue(craft.isNotEmpty(), "no craft plans for dry request")
                for (plan in craft) {
                    assertTrue(plan.requiredStems.isEmpty(), "${plan.planId}: ${plan.requiredStems}")
                    assertTrue(plan.recipeParams["craftVocalDuck"] != 1.0, plan.planId)
                    assertTrue(plan.recipeParams["phraseDrumLead"] != 1.0, plan.planId)
                    assertFalse(plan.planId.endsWith("-vocduck"), plan.planId)
                    assertFalse(plan.planId.endsWith("-drumlead"), plan.planId)
                }
            }
        }

        // A dry vocal-clash craft render has no vocal unmask and no incoming vocal stem lane.
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val fixture = CanonicalFixture(release = 16.0)
        val plan = canonicalPlan(
            recipe, fixture,
            CraftBlend(CraftMove.MARRIED, 4, 4, TeaseMask(vocalClash = true)),
            params = emptyMap(),
            stems = emptySet(),
        )
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val compiled = RecipeInterpreter.compileFrozen(
            recipe, plan, geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry),
            useNoStemVariant = true,
        )
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "dry compile refused: $compiled").value
        assertEquals(0f, assertNotNull(script.vc108Rack).vocalUnmaskAmount)
        assertTrue(script.envelopes.none { it.deck == DeckTarget.IN && it.kind == EnvelopeKind.STEM_VOCALS })
    }
}
