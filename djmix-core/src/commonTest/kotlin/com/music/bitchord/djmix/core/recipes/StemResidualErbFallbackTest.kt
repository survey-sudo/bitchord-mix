package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.AudioRegionRef
import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.StemRegionRef
import com.music.bitchord.djmix.core.contracts.TeaseMask
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 8C: degraded stem quality (residualRatio/confidence) drops degraded deck lanes on
 * non-stem-dependent moves and enables the dry ERB vocal unmasker; clean stems are unchanged.
 */
class StemResidualErbFallbackTest {
    private val fixture = CanonicalFixture(release = 16.0)
    private val recipe: RecipeV2 = assertNotNull(RecipeRegistry.builtIn("S2"))
    private val vocalStems = setOf(
        DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS),
        DeckStemRequirement(DeckTarget.IN, StemKind.VOCALS),
    )

    private fun craftVocalClashPlan(): TransitionPlanV1 {
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        return base.copy(
            mixEnergy = 50,
            recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0, "craftVocalDuck" to 1.0),
            choreography = Vc108Choreography(
                DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true,
                craft = CraftBlend(CraftMove.MARRIED, 4, 4, TeaseMask(vocalClash = true)),
            ),
            requiredStems = vocalStems,
        )
    }

    private fun plainPhraseBlendPlan(): TransitionPlanV1 {
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        return base.copy(
            mixEnergy = 50,
            recipeParams = base.recipeParams + ("clubEngine" to 1.0),
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true),
        )
    }

    private fun ref(
        region: AudioRegionRef,
        kind: StemKind,
        residualRatio: Double = 0.0,
        confidence: Float = 1.0f,
    ) = StemRegionRef(
        deck = region.deck,
        stem = kind,
        trackId = region.trackId,
        startMs = region.startMs,
        endMs = region.endMs,
        sampleRateHz = region.sampleRateHz,
        confidence = confidence,
        residualRatio = residualRatio,
    )

    private fun compile(
        plan: TransitionPlanV1,
        stems: List<StemRegionRef>,
    ): MixOutcome<TransitionScriptV1> {
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        return RecipeInterpreter.compileFrozen(
            recipe = recipe,
            plan = plan,
            geometry = geometry,
            outRegion = fixture.region(DeckTarget.OUT, geometry),
            inRegion = fixture.region(DeckTarget.IN, geometry),
            stems = stems,
        )
    }

    @Test
    fun cleanStemsKeepNormalStemLanesAndBehaviorUnchanged() {
        val plan = craftVocalClashPlan()
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val out = fixture.region(DeckTarget.OUT, geometry)
        val inn = fixture.region(DeckTarget.IN, geometry)
        val clean = listOf(
            ref(out, StemKind.VOCALS, residualRatio = 0.05, confidence = 0.9f),
            ref(inn, StemKind.VOCALS, residualRatio = 0.05, confidence = 0.9f),
        )
        assertFalse(hasDegradedStemQuality(clean))

        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            compile(plan, clean),
            "clean stems must compile",
        ).value
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(0.45f, rack.vocalUnmaskAmount)
        assertEquals(2, script.stems.size)
        assertTrue(script.stems.all { it.confidence == 0.9f && it.residualRatio == 0.05 })
        assertNotNull(script.envelopes.firstOrNull { it.deck == DeckTarget.IN && it.kind.name == "STEM_VOCALS" })
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))

        // Legacy defaults (0.0 residual / 1.0 confidence) must produce identical lanes and rack.
        val defaults = listOf(ref(out, StemKind.VOCALS), ref(inn, StemKind.VOCALS))
        val defaultScript = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            compile(plan, defaults),
            "default stems must compile",
        ).value
        assertEquals(defaultScript.envelopes, script.envelopes)
        assertEquals(defaultScript.vc108Rack, script.vc108Rack)
        assertEquals(defaultScript.fxParams, script.fxParams)
        assertEquals(
            defaultScript.stems.map { it.copy(confidence = 1f, residualRatio = 0.0) },
            script.stems.map { it.copy(confidence = 1f, residualRatio = 0.0) },
        )
    }

    @Test
    fun highResidualStemsDropDegradedDeckLanesAndEnableErbUnmask() {
        val plan = craftVocalClashPlan()
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val out = fixture.region(DeckTarget.OUT, geometry)
        val inn = fixture.region(DeckTarget.IN, geometry)
        val stems = listOf(
            ref(out, StemKind.VOCALS, residualRatio = 0.05, confidence = 0.9f),
            ref(inn, StemKind.VOCALS, residualRatio = 0.30, confidence = 0.8f),
        )
        assertTrue(hasDegradedStemQuality(stems))
        assertTrue(hasDegradedStemQuality(stems, DeckTarget.IN))
        assertFalse(hasDegradedStemQuality(stems, DeckTarget.OUT))

        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            compile(plan, stems),
            "high-residual stems must compile to the ERB fallback",
        ).value
        assertEquals(listOf(DeckTarget.OUT), script.stems.map { it.deck }.distinct())
        assertEquals(0.9f, script.stems.single().confidence)
        assertEquals(0.05, script.stems.single().residualRatio)
        assertTrue(
            script.envelopes.none { it.deck == DeckTarget.IN && it.kind.isStem },
            "degraded incoming deck must not carry stem lanes",
        )
        assertEquals(0.45f, assertNotNull(script.vc108Rack).vocalUnmaskAmount)
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))

        // Both decks degraded: no stems attach at all, but the dry ERB unmasker still runs.
        val bothDegraded = listOf(
            ref(out, StemKind.VOCALS, residualRatio = 0.30, confidence = 0.8f),
            ref(inn, StemKind.VOCALS, residualRatio = 0.30, confidence = 0.8f),
        )
        val dry = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            compile(plan, bothDegraded),
            "both degraded decks must compile dry with ERB",
        ).value
        assertTrue(dry.stems.isEmpty())
        assertTrue(dry.envelopes.none { it.kind.isStem })
        assertEquals(0.45f, assertNotNull(dry.vc108Rack).vocalUnmaskAmount)
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(dry, plan))
    }

    @Test
    fun lowConfidenceStemsDropDegradedDeckLanesAndEnableErbUnmask() {
        val plan = craftVocalClashPlan()
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val out = fixture.region(DeckTarget.OUT, geometry)
        val inn = fixture.region(DeckTarget.IN, geometry)
        val stems = listOf(
            ref(out, StemKind.VOCALS, residualRatio = 0.05, confidence = 0.9f),
            ref(inn, StemKind.VOCALS, residualRatio = 0.05, confidence = 0.45f),
        )
        assertTrue(hasDegradedStemQuality(stems, DeckTarget.IN))
        assertFalse(hasDegradedStemQuality(stems, DeckTarget.OUT))

        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            compile(plan, stems),
            "low-confidence stems must compile to the ERB fallback",
        ).value
        assertEquals(listOf(DeckTarget.OUT), script.stems.map { it.deck }.distinct())
        assertTrue(script.envelopes.none { it.deck == DeckTarget.IN && it.kind.isStem })
        assertEquals(0.45f, assertNotNull(script.vc108Rack).vocalUnmaskAmount)
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))
    }

    @Test
    fun degradedNonVocalStemsWithoutVocalTreatmentDropLanesWithoutVocalUnmask() {
        val plan = plainPhraseBlendPlan()
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val out = fixture.region(DeckTarget.OUT, geometry)
        val stems = listOf(ref(out, StemKind.DRUMS, residualRatio = 0.30, confidence = 0.8f))
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            compile(plan, stems),
            "plain phrase blend must compile dry when its only stem is degraded",
        ).value
        assertTrue(script.stems.isEmpty())
        assertTrue(script.envelopes.none { it.kind.isStem })
        assertEquals(0f, assertNotNull(script.vc108Rack).vocalUnmaskAmount)
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))
    }

    @Test
    fun degradedStemQualityBoundariesAndJsonDefaultsMatchSharedContract() {
        assertEquals(0.25, STEM_ERB_FALLBACK_RESIDUAL_THRESHOLD)
        assertEquals(0.55f, STEM_MIN_USABLE_CONFIDENCE)
        fun stem(residual: Double, confidence: Float, deck: DeckTarget = DeckTarget.OUT) =
            StemRegionRef(deck, StemKind.VOCALS, "t", 0L, 1000L, confidence = confidence, residualRatio = residual)

        assertFalse(hasDegradedStemQuality(listOf(stem(0.0, 1.0f))))
        assertFalse(hasDegradedStemQuality(listOf(stem(0.2499, 0.9f))))
        assertFalse(hasDegradedStemQuality(listOf(stem(0.0, 0.55f))))
        assertTrue(hasDegradedStemQuality(listOf(stem(0.25, 1.0f))))
        assertTrue(hasDegradedStemQuality(listOf(stem(0.8, 1.0f))))
        assertTrue(hasDegradedStemQuality(listOf(stem(0.0, 0.5499f))))
        assertTrue(hasDegradedStemQuality(listOf(stem(Double.NaN, 1.0f))))
        assertTrue(hasDegradedStemQuality(listOf(stem(Double.POSITIVE_INFINITY, 1.0f))))
        assertTrue(hasDegradedStemQuality(listOf(stem(0.0, Float.NaN))))
        assertTrue(hasDegradedStemQuality(listOf(stem(0.0, Float.POSITIVE_INFINITY))))
        assertFalse(hasDegradedStemQuality(listOf(stem(0.3, 0.8f, DeckTarget.IN)), DeckTarget.OUT))
        assertTrue(hasDegradedStemQuality(listOf(stem(0.3, 0.8f, DeckTarget.IN)), DeckTarget.IN))

        // Legacy JSON without confidence/residualRatio decodes with clean defaults.
        val legacyJson = """{"deck":"OUT","stem":"VOCALS","trackId":"t","startMs":0,"endMs":1000}"""
        val decoded = Json.decodeFromString(StemRegionRef.serializer(), legacyJson)
        assertEquals(1.0f, decoded.confidence)
        assertEquals(0.0, decoded.residualRatio)
        assertFalse(hasDegradedStemQuality(listOf(decoded)))
    }
}
