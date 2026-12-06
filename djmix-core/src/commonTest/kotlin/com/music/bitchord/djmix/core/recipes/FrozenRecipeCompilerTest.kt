package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.*
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Frozen compiler behavior, exact recipe identity, S3 reference curves and snapshot ownership. */
class FrozenRecipeCompilerTest {
    @AfterTest
    fun resetOverrides() = RecipeRegistry.resetOverrides()

    @Test
    fun frozenCatalogIdsEnforceRecipeBansAndDoNotExecuteLegacyFilters() {
        val ids = (1..6).map { "S$it" } + (1..9).map { "C$it" } + (1..12).map { "F$it" } + listOf("F_LOOP_CARRY")
        assertEquals(ids, RecipeRegistry.all().map { it.id })
        for (id in ids) {
            val recipe = requireNotNull(RecipeRegistry.builtIn(id))
            val loop = recipe.requirements.requiresOutLoop || recipe.steps.any {
                it is RecipeStepV2.ConfigureFx && it.fx in setOf(RecipeFxType.LOOP, RecipeFxType.ROLL, RecipeFxType.LOOP_ROLL)
            }
            val f = CanonicalFixture(release = recipe.lengthOptionsBars.first() * 2.0, outLoop = loop)
            val base = f.plan(recipe)
            val plan = if (id == "C8") base.copy(choreography = null) else base
            val stems = fullStems(f)
            for (noStem in listOf(false, true)) {
                val result = RecipeInterpreter.compileFrozen(recipe, plan, f.geometry,
                    f.region(DeckTarget.OUT), f.region(DeckTarget.IN), stems, noStem)
                val modeRefusal = ForbiddenFxGuard.modeRefusal(plan.djLevel, id, plan.choreography?.technique)
                if (modeRefusal != null || !recipe.enabled) {
                    // 1.10-mix+1 / PR-5: banned or disabled recipes are refused at compilation.
                    val refused = assertIs<MixOutcome.Refused>(result, "$id/noStem=$noStem must refuse: $result")
                    assertEquals(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, refused.reason)
                    if (id in ForbiddenFxGuard.bannedRecipeIds) {
                        assertTrue(refused.detail.startsWith("forbidden_effect_family"), refused.detail)
                    } else if (recipe.enabled) {
                        assertEquals(modeRefusal, refused.detail)
                    }
                    continue
                }
                if (id == "C8") {
                    assertEquals("hook_tease_requires_qualified_incoming_loop", assertIs<MixOutcome.Refused>(result).detail)
                    continue
                }
                if (result is MixOutcome.Refused) {
                    assertEquals("forbidden_legacy_filter", result.detail, "$id/noStem=$noStem")
                    continue
                }
                val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(result, "$id/noStem=$noStem: $result").value
                assertEquals(id, plan.recipeId)
                assertEquals("frozen-$id", script.planId)
                assertEquals(plan.generation, script.generation)
                assertEquals(f.geometry, script.renderGeometry)
                assertTrue(script.knots.isEmpty())
                assertNull(script.loopBounds)
                assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))
                if (noStem) {
                    assertTrue(script.stems.isEmpty())
                    assertFalse(script.envelopes.any { it.kind.isStem })
                }
            }
        }
    }

    @Test
    fun sameRecipeNoStemRetainsFrozenIdentitySelectedLevelAndGeometry() {
        val recipe = requireNotNull(RecipeRegistry.builtIn("S2"))
        val f = CanonicalFixture()
        val plan = f.plan(recipe, DjLevel.CLUB).copy(recipeParams = mapOf("clubEngine" to 1.0),
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true))
        val normal = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, f.geometry,
            f.region(DeckTarget.OUT), f.region(DeckTarget.IN), fullStems(f))).value
        val noStem = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, f.geometry,
            f.region(DeckTarget.OUT), f.region(DeckTarget.IN), useNoStemVariant = true)).value
        assertEquals(normal.planId, noStem.planId)
        assertEquals(normal.generation, noStem.generation)
        assertEquals(normal.renderGeometry, noStem.renderGeometry)
        assertEquals("S2", plan.recipeId)
        assertEquals(DjLevel.CLUB, plan.djLevel)
        assertEquals(DjTechnique.PHRASE_BLEND, normal.archetypeTechnique)
        assertEquals(normal.vc108Rack, noStem.vc108Rack)
        assertTrue(noStem.stems.isEmpty())
        assertFalse(noStem.envelopes.any { it.kind.isStem || it.kind == EnvelopeKind.LOW_DB })

        val s4 = requireNotNull(RecipeRegistry.builtIn("S4"))
        val selected = f.plan(s4, DjLevel.CLUB)
        val elevated = assertIs<MixOutcome.Refused>(RecipeInterpreter.compileFrozen(s4, selected, f.geometry,
            f.region(DeckTarget.OUT), f.region(DeckTarget.IN), useNoStemVariant = true))
        assertEquals("forbidden_hard_echo_out:S4", elevated.detail)
    }

    @Test
    fun frozenRackUsesHostKeysAndActualTimingWhileLegacyScriptsNeedNoRack() {
        val fixture = CanonicalFixture()
        val recipe = requireNotNull(RecipeRegistry.builtIn("C2"))
        val plan = fixture.plan(recipe, DjLevel.SUBTLE).copy(recipeParams = mapOf("clubEngine" to 1.0),
            choreography = Vc108Choreography(DjTechnique.DUB_ECHO_FREEZE, harmonicWash = true),
            incomingKeyCamelot = "8B", outgoingPitchSemitones = -2,
        )
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(
            recipe, plan, fixture.geometry, fixture.region(DeckTarget.OUT), fixture.region(DeckTarget.IN),
            useNoStemVariant = true,
        )).value
        val rack = requireNotNull(script.vc108Rack)
        assertEquals(plan.barDurationMs / 4000.0, rack.beatSec)
        assertEquals(plan.overlapDurationMs * fixture.sr / 1000, rack.dryReleaseFrame)
        assertTrue(rack.unified)
        assertTrue(rack.outgoing.echoReturn > 0)
        val encoded = kotlinx.serialization.json.Json.encodeToString(TransitionScriptV1.serializer(), script)
        assertTrue("\"beatSec\":" in encoded)
        assertTrue("echoWet" !in encoded)
        val legacy = script.copy(vc108Rack = null)
        val legacyJson = kotlinx.serialization.json.Json.encodeToString(TransitionScriptV1.serializer(), legacy)
        assertNull(kotlinx.serialization.json.Json.decodeFromString(TransitionScriptV1.serializer(), legacyJson).vc108Rack)
    }

    @Test
    fun acapellaRideExecutesWithOnlyTwoOutgoingStemsAndNativeVocalRelease() {
        val fixture = CanonicalFixture()
        val recipe = requireNotNull(RecipeRegistry.builtIn("C3"))
        val stems = fullStems(fixture).filter { it.deck == DeckTarget.OUT && it.stem in setOf(StemKind.VOCALS, StemKind.OTHER) }
        val plan = fixture.plan(recipe).copy(recipeParams = mapOf("clubEngine" to 1.0), choreography =
            Vc108Choreography(DjTechnique.ACAPELLA_RIDE, requiresVocalStem = true, vocalFinishOffsetMs = 7_100))
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(
            recipe, plan, fixture.geometry, fixture.region(DeckTarget.OUT), fixture.region(DeckTarget.IN), stems,
        )).value
        assertEquals(stems, script.stems)
        assertEquals(7_100L * fixture.sr / 1000, script.vc108Rack?.vocalReleaseEndFrame)
        assertTrue(script.envelopes.none { it.kind == EnvelopeKind.STEM_DRUMS })
    }

    @Test
    fun compilerRefusesWrongRecipeDisabledIneligibleAssetsAndMissingFxWithoutFallback() {
        val s3 = requireNotNull(RecipeRegistry.builtIn("S3"))
        val f = CanonicalFixture()
        val plan = f.plan(s3)
        fun attempt(recipe: RecipeV2 = s3, p: TransitionPlanV1 = plan,
            caps: Set<FxCapability> = FxCapability.entries.toSet(), out: AudioRegionRef = f.region(DeckTarget.OUT)) =
            RecipeInterpreter.compileFrozen(recipe, p, f.geometry, out, f.region(DeckTarget.IN),
                useNoStemVariant = true, availableCapabilities = caps)
        assertEquals("frozen_recipe_id_mismatch", assertIs<MixOutcome.Refused>(attempt(p = plan.copy(recipeId = "s3"))).detail)
        assertIs<MixOutcome.Refused>(attempt(recipe = s3.copy(enabled = false)))
        val c6 = requireNotNull(RecipeRegistry.builtIn("C6")).copy(enabled = true)
        assertEquals("recipe_level_ineligible", assertIs<MixOutcome.Refused>(attempt(c6, f.plan(c6, DjLevel.SUBTLE))).detail)
        assertIs<MixOutcome.Refused>(attempt(out = f.region(DeckTarget.OUT).copy(trackId = "not-out")))
        assertIs<MixOutcome.Refused>(attempt(out = f.region(DeckTarget.OUT).copy(sampleRateHz = 44_100)))
        val missing = attempt(c6, f.plan(c6), FxCapability.entries.toSet() - FxCapability.PHASER)
        assertEquals("capability_missing:PHASER", assertIs<MixOutcome.Refused>(missing).detail)
        val missingStem = RecipeInterpreter.compileFrozen(requireNotNull(RecipeRegistry.builtIn("S2")),
            f.plan(requireNotNull(RecipeRegistry.builtIn("S2"))), f.geometry, f.region(DeckTarget.OUT), f.region(DeckTarget.IN))
        assertEquals(RefusalReason.STEM_DUCK_UNAVAILABLE, assertIs<MixOutcome.Refused>(missingStem).reason)
    }

    @Test
    fun canonicalCompilationNeverExtendsStopOrManufacturesLoopBounds() {
        val f = CanonicalFixture()
        val s3 = requireNotNull(RecipeRegistry.builtIn("S2"))
        val plan = f.plan(s3).copy(swapDownbeatMs = 76_000, recipeParams = mapOf("clubEngine" to 1.0),
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true))
        val short = f.geometry.copy(out = f.geometry.out.copy(stopAtMixSec = 16.05))
        val compiled = RecipeInterpreter.compileFrozen(s3, plan, short, f.region(DeckTarget.OUT, short),
            f.region(DeckTarget.IN, short), useNoStemVariant = true)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled).value
        assertEquals(short, script.renderGeometry)
        assertEquals(16.05, short.out.stopAtMixSec)
        val echo = requireNotNull(RecipeRegistry.builtIn("S4"))
        val rejected = RecipeInterpreter.compileFrozen(echo, f.plan(echo).copy(swapDownbeatMs = 76_000),
            short, f.region(DeckTarget.OUT, short), f.region(DeckTarget.IN, short), useNoStemVariant = true)
        assertEquals("forbidden_hard_echo_out:S4", assertIs<MixOutcome.Refused>(rejected).detail)
        val c5 = requireNotNull(RecipeRegistry.builtIn("C5"))
        val noLoop = RecipeInterpreter.compileFrozen(c5, f.plan(c5), f.geometry,
            f.region(DeckTarget.OUT), f.region(DeckTarget.IN), useNoStemVariant = true)
        assertEquals("frozen_recipe_requires_out_loop", assertIs<MixOutcome.Refused>(noLoop).detail)
    }

    @Test
    fun s3RetainsLegacyExactGainFilterAndBassLanesWithBaseQPointNine() {
        val recipe = requireNotNull(RecipeRegistry.builtIn("S3"))
        val f = CanonicalFixture()
        val frozen = RecipeInterpreter.compileFrozen(recipe, f.plan(recipe), f.geometry,
            f.region(DeckTarget.OUT), f.region(DeckTarget.IN), useNoStemVariant = true)
        assertEquals("forbidden_legacy_filter", assertIs<MixOutcome.Refused>(frozen).detail)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.interpret(recipe, f.plan(recipe),
            f.region(DeckTarget.OUT), f.region(DeckTarget.IN), useNoStemVariant = true)).value
        fun lane(deck: DeckTarget, kind: EnvelopeKind) = script.envelopes.single { it.deck == deck && it.kind == kind }
        val lp = lane(DeckTarget.IN, EnvelopeKind.LOW_PASS_HZ)
        val hp = lane(DeckTarget.OUT, EnvelopeKind.HIGH_PASS_HZ)
        assertEquals(listOf(0.0, 8.0), lp.timesSec)
        assertEquals(listOf(300f, 20000f), lp.values)
        assertEquals(listOf(0.0, 8.0), hp.timesSec)
        assertEquals(listOf(20f, 400f), hp.values)
        assertTrue(lp.exponential && hp.exponential)
        assertEquals(0.9f, script.fxParams.outSvfQ)
        assertEquals(0.9f, script.fxParams.inSvfQ)
        assertTrue(script.fxParams.sweep?.enabled == true)
        assertTrue(script.fxParams.incomingSweep?.enabled == true)
        val out = lane(DeckTarget.OUT, EnvelopeKind.GAIN)
        assertEquals(listOf(-f.region(DeckTarget.OUT).prerollMs / 1000.0, 0.0, 8.0) +
            (1..12).map { 8.0 + 4.0 * it / 12.0 }, out.timesSec)
        val expectedOut = listOf(0f, 1f, 1f) + (1..12).map { cos(it / 12.0 * PI * 0.5).toFloat() }
        expectedOut.zip(out.values).forEach { (expected, actual) -> assertEquals(expected, actual, 1e-6f) }
        // B rises from silence to 0.9 across the whole run-up to the swap (it used to pop to 0.9
        // within 1 ms when "7 bars before the swap" clamped onto B's first audible moment).
        val incoming = lane(DeckTarget.IN, EnvelopeKind.GAIN)
        assertEquals(0.0, incoming.timesSec.first())
        assertEquals(0f, incoming.values.first())
        val atSwap = incoming.timesSec.indexOfFirst { it >= 8.0 - 1e-9 }
        assertEquals(8.0, incoming.timesSec[atSwap], 1e-9)
        assertEquals(0.9f, incoming.values[atSwap], 1e-6f)
        assertEquals(1f, incoming.values.last(), 1e-6f)
        assertEquals(8.5, incoming.timesSec.last(), 1e-9)
        for (i in 1 until incoming.timesSec.size) {
            assertTrue(incoming.values[i] >= incoming.values[i - 1] - 1e-6f, "B gain falls at ${incoming.timesSec[i]}")
            val dt = incoming.timesSec[i] - incoming.timesSec[i - 1]
            assertTrue(dt <= 0.0 || (incoming.values[i] - incoming.values[i - 1]) / dt <= 25.0, "B gain step at ${incoming.timesSec[i]}")
        }
        for ((deck, values) in listOf(DeckTarget.OUT to listOf(0f, 0f, -10f), DeckTarget.IN to listOf(-10f, -10f, 0f))) {
            val low = lane(deck, EnvelopeKind.LOW_DB)
            assertEquals(listOf(0.0, 7.875, 8.125), low.timesSec)
            assertEquals(values, low.values)
        }
    }

    @Test
    fun unguardedSweepsAndInvalidRecipeNumbersAreRefused() {
        val base = requireNotNull(RecipeRegistry.builtIn("S1"))
        val sweep = RecipeStepV2.ConfigureFx(DeckTarget.OUT, RecipeFxType.SWEEP,
            startTime = StepTimeV2(RecipeAnchor.SWAP_BACK_ZERO, param = 2.0), endTime = StepTimeV2(RecipeAnchor.SWAP))
        val recipe = base.copy(steps = base.steps + sweep, noStemSteps = base.noStemSteps + sweep)
        val f = CanonicalFixture()
        val result = RecipeInterpreter.compileFrozen(recipe, f.plan(recipe), f.geometry, f.region(DeckTarget.OUT),
            f.region(DeckTarget.IN), useNoStemVariant = true)
        assertEquals("forbidden_legacy_filter", assertIs<MixOutcome.Refused>(result).detail)
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.4, 8.0)) {
            val bad = base.copy(noStemSteps = base.noStemSteps + RecipeStepV2.ConfigureFx(DeckTarget.OUT,
                RecipeFxType.SVF_Q, params = mapOf("q" to value)))
            assertIs<MixOutcome.Refused>(RecipeInterpreter.compileFrozen(bad, f.plan(bad), f.geometry,
                f.region(DeckTarget.OUT), f.region(DeckTarget.IN), useNoStemVariant = true))
        }
    }

    @Test
    fun generationNIsDetachedFromNestedSourceMutationAndRegistryReload() {
        val base = requireNotNull(RecipeRegistry.builtIn("S3"))
        val q = mutableMapOf("q" to 0.9)
        val hpPoints = (base.steps.filterIsInstance<RecipeStepV2.LaneCurve>().single { it.kind == EnvelopeKind.HIGH_PASS_HZ }).points.toMutableList()
        fun mutableSteps(steps: List<RecipeStepV2>) = steps.map { step -> when (step) {
            is RecipeStepV2.ConfigureFx -> step.copy(params = q)
            is RecipeStepV2.LaneCurve -> if (step.kind == EnvelopeKind.HIGH_PASS_HZ) step.copy(points = hpPoints) else step
            else -> step
        } }.toMutableList()
        val genre = base.requirements.genreAffinity.toMutableMap()
        val lengths = base.lengthOptionsBars.toMutableList()
        val source = base.copy(requirements = base.requirements.copy(genreAffinity = genre),
            lengthOptionsBars = lengths, steps = mutableSteps(base.steps), noStemSteps = mutableSteps(base.noStemSteps))
        val frozen = source.frozenCopy()
        val f = CanonicalFixture()
        val planN = f.plan(frozen).copy(generation = 100)
        fun compile(r: RecipeV2, p: TransitionPlanV1) = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            RecipeInterpreter.interpret(r, p, f.region(DeckTarget.OUT), f.region(DeckTarget.IN), useNoStemVariant = true)).value
        val original = compile(frozen, planN)
        q["q"] = 1.1
        hpPoints[hpPoints.lastIndex] = hpPoints.last().copy(value = 800f)
        genre["POP"] = 0.99
        lengths += 16
        assertEquals(0.16, frozen.requirements.genreAffinity["POP"])
        assertEquals(listOf(8), frozen.lengthOptionsBars)
        assertEquals(original, compile(frozen, planN))
        val reload = RecipeRegistry.overrideFromJson("S3", RecipeRegistry.json.encodeToString(RecipeV2.serializer(), source))
        assertIs<MixOutcome.Ok<RecipeV2>>(reload)
        val next = requireNotNull(RecipeRegistry.byId("S3"))
        assertEquals(1.1f, compile(next, planN.copy(generation = 101)).fxParams.outSvfQ)
        assertEquals(original, compile(frozen, planN))
        assertEquals(0.9f, original.fxParams.outSvfQ)
        val escaped = (next.steps.first() as RecipeStepV2.LaneCurve).points as? MutableList<WaypointV2>
        escaped?.clear()
        // Egress copies do not let clients mutate the registry's private generation source.
        assertTrue((requireNotNull(RecipeRegistry.byId("S3")).steps.first() as RecipeStepV2.LaneCurve).points.isNotEmpty())
    }

    private fun fullStems(f: CanonicalFixture): List<StemRegionRef> = DeckTarget.entries.flatMap { deck ->
        val region = f.region(deck)
        StemKind.entries.map { StemRegionRef(deck, it, region.trackId, region.startMs, region.endMs, sampleRateHz = f.sr) }
    }
}
