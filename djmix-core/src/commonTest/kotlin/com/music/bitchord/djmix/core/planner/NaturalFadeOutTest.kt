package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc108FilterMode
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.recipes.CanonicalFixture
import com.music.bitchord.djmix.core.recipes.ChoreoGuard
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import kotlin.math.PI
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A song that really fades out is handed over under its own fade; every other song is left exactly as it was.
 * Tracks are 220 s long; the loudness curve has one entry per second (entry i is the 3 s window centred at 1.5 s + i s).
 */
class NaturalFadeOutTest {
    @Test fun flatOrDippingSongsAreNeverFades() {
        // A hard end or a one-second dip is not a fade.
        val flat = List(CURVE) { -14f }
        assertNull(ClubEnginePlanner.naturalFade(track("flat", 120.0, flat)))
        val lateDip = List(CURVE) { if (it >= CURVE - 1) -30f else -14f }
        assertNull(ClubEnginePlanner.naturalFade(track("dip", 120.0, lateDip)))
        // A mid-song break that recovers is not a fade either.
        val midBreak = List(CURVE) { if (it in 100..112) -28f - (it - 100) % 3 else -14f }
        assertNull(ClubEnginePlanner.naturalFade(track("break", 120.0, midBreak)))
        // A quiet outro that does not fall (4 dB under the body) is not a fade.
        val quiet = List(CURVE) { if (it >= 195) -18f else -14f }
        assertNull(ClubEnginePlanner.naturalFade(track("quiet", 120.0, quiet)))
        // Labels alone never make a fade.
        val labelled = track("label", 120.0, flat).copy(structure = structure(extra = listOf(
            StructureSectionV3(206_000, 220_000, type = SectionType.FADE_OUT, energy = .2f))))
        assertNull(ClubEnginePlanner.naturalFade(labelled))
    }

    @Test fun aFlatSongKeepsItsOrdinaryBlendAndGainsNoNaturalFade() {
        val flat = List(CURVE) { -14f }
        for ((outBpm, inBpm) in listOf(120.0 to 122.0, 100.0 to 136.0)) {
            val candidates = ClubEnginePlanner.generateCandidates(
                request(track("a", outBpm, flat), track("b", inBpm, flat)), BuiltInRecipeCatalog.entries).candidates
            assertTrue(candidates.none { it.recipeParams["naturalFadeOut"] == 1.0 }, "$outBpm → $inBpm")
            assertTrue(candidates.any { it.choreography?.technique == DjTechnique.PHRASE_BLEND }, "$outBpm → $inBpm")
        }
        // The vc165 sweeps are still offered for a wide tempo gap.
        val wide = ClubEnginePlanner.generateCandidates(
            request(track("a", 100.0, flat), track("b", 136.0, flat)), BuiltInRecipeCatalog.entries).candidates
        assertTrue(wide.any { it.choreography?.longSweep == true })
    }

    @Test fun theFadeStartsInsideTheAudibleEndAndLeavesAtLeastTwoSeconds() {
        // The audible part ends at 217 s, before the curve has finished falling.
        val early = track("early", 120.0, shortFade()).copy(audibleEndMs = 217_000)
        val safeEnd = TrackSignalOps.safeOutEndMs(early)
        val fade = ClubEnginePlanner.naturalFade(early)
        assertTrue(fade == null || (fade.startMs < safeEnd && safeEnd - fade.startMs >= 2_000L), "$fade")
        val whole = assertNotNull(ClubEnginePlanner.naturalFade(track("whole", 120.0, shortFade())))
        assertTrue(whole.startMs < TrackSignalOps.safeOutEndMs(track("whole", 120.0, shortFade())))
    }

    @Test fun aShortFadeIsHandedOverUntouchedWithAReverbSend() {
        val out = track("a", 120.0, shortFade())
        val fade = assertNotNull(ClubEnginePlanner.naturalFade(out))
        assertTrue(fade.audibleTailMs in 2_000L..4_999L, "${fade.audibleTailMs}")
        val plan = naturalPlan(out, track("b", 122.0, FLAT))
        assertEquals(1.0, plan.recipeParams["naturalFadeShortTail"])
        assertEquals(1.0, plan.recipeParams["naturalFadeInB"])
        val move = assertNotNull(plan.choreography)
        assertTrue(!move.beatMatched && !move.longSweep && move.outgoingRate == 1.0 && move.incomingRate == 1.0)
        assertNull(move.outgoingLoopStartSec)
        assertNull(move.outgoingLoopEndSec)
        assertTrue(plan.overlapDurationMs >= 2_000L)
        assertTrue(plan.frozenExitMs + plan.overlapDurationMs <= TrackSignalOps.safeOutEndMs(out))
        val curves = ClubEngineCurves(plan, move)
        assertAUntouchedAndFiltersOpen(curves)
        val reverb = curves.landingSend(EnvelopeKind.REVERB_SEND)
        assertEquals(0f, ChoreoGuard.evaluateLaneAt(reverb, 0.0))
        assertEquals(.75f, ChoreoGuard.evaluateLaneAt(reverb, 2.0), 1e-4f)
        assertTrue(ChoreoGuard.evaluateLaneAt(reverb, 1.0) in .2f..0.6f)
        assertTrue(reverb.values.all { it in 0f..0.75f })
        assertEquals(0f, reverb.values.last())
        assertAllZero(curves.landingSend(EnvelopeKind.ECHO_SEND))
        assertTrue(curves.incomingLandingSend(plan.overlapDurationMs / 1000.0) == null)
    }

    @Test fun aFastShortTailFadeLikeFailureIsDetectedAndLeadsThePortfolio() {
        val out = failureTrack()
        val fade = assertNotNull(ClubEnginePlanner.naturalFade(out))
        // The fall starts at the centre of the last plateau window, with no extra one-second lag.
        assertEquals(342_500L, fade.startMs)
        assertTrue(fade.audibleTailMs in 2_000L..4_999L, "${fade.audibleTailMs}")
        // naturalFadeOuts() ends 550 ms before the safe end: the fade must survive that reserve.
        assertTrue(TrackSignalOps.safeOutEndMs(out) - 550L - fade.startMs >= 2_000L)

        val incoming = track("b", 122.0, FLAT)
        val plan = naturalPlan(out, incoming)
        assertEquals(1.0, plan.recipeParams["naturalFadeShortTail"])
        val move = assertNotNull(plan.choreography)
        assertNull(move.outgoingLoopStartSec)
        assertNull(move.outgoingLoopEndSec)
        assertTrue(plan.overlapDurationMs >= 2_000L)
        assertTrue(plan.frozenExitMs + plan.overlapDurationMs <= TrackSignalOps.safeOutEndMs(out))
        val curves = ClubEngineCurves(plan, move)
        assertAUntouchedAndFiltersOpen(curves)
        val reverb = curves.landingSend(EnvelopeKind.REVERB_SEND)
        assertEquals(0f, ChoreoGuard.evaluateLaneAt(reverb, 0.0))
        assertEquals(.75f, ChoreoGuard.evaluateLaneAt(reverb, 2.0), 1e-4f)
        assertEquals(0f, reverb.values.last())
        assertAllZero(curves.landingSend(EnvelopeKind.ECHO_SEND))

        // The planner's own parameters compile cleanly with open filters and an A-only reverb.
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val base = fixture.plan(recipe, DjLevel.CLUB)
        val compiled = base.copy(recipeParams = base.recipeParams + plan.recipeParams.filterKeys {
            it == "clubEngine" || it.startsWith("naturalFade") }, choreography = plan.choreography)
        val geometry = RecipeInterpreter.freezeVc108DeckRates(compiled, fixture.geometry, fixture.sr)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, compiled, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(Vc108FilterMode.BYPASS, rack.outgoing.filterMode)
        assertTrue(rack.outgoing.hallReturn > 0f)
        assertTrue(script.envelopes.none { it.kind == EnvelopeKind.ECHO_SEND })

        val portfolio = PairPlanner.planPortfolio(request(out, incoming))
        val winner = assertNotNull(portfolio.winner, portfolio.refusalDetail)
        assertEquals(1.0, winner.recipeParams["naturalFadeOut"])
        assertEquals(1.0, winner.recipeParams["naturalFadeShortTail"])
        assertNull(winner.choreography?.outgoingLoopStartSec)
    }

    @Test fun mildThreeSecondChordDecaysAreNotNaturalFades() {
        val cases = listOf(
            // tromonia: -16.0 body, -19.6 -> -27.1 over 3 s
            Triple("tromonia", fadeTrack("tromonia", 340_000L, -16f, 335, listOf(-19.6f, -22.0f, -24.5f, -27.1f), -19.5f), 7.5),
            // chainreaktion: -17.7 body, -22.7 -> -29.9
            Triple("chainreaktion", fadeTrack("chainreaktion", 336_000L, -17.7f, 331, listOf(-22.7f, -25.1f, -27.5f, -29.9f), -22.6f), 7.2),
            // translate: -14.3 body, -15.0 -> -22.4
            Triple("translate", fadeTrack("translate", 194_000L, -14.3f, 189, listOf(-15.0f, -17.2f, -19.8f, -22.4f), -14.9f), 7.4),
        )
        for ((name, out, expectedDrop) in cases) {
            val curve = out.shortTermLufsCurve
            val first = curve.lastIndex - 3
            assertEquals(expectedDrop, (curve[first] - curve.last()).toDouble(), .05, name)
            // Without the short-tail guard these would pass the 6 dB thresholds with room for the PCM reserve.
            val start = 1_500L + 1_000L * first
            assertTrue(TrackSignalOps.safeOutEndMs(out) - 550L - start >= 2_000L, "$name must clear the reserve")
            assertNull(ClubEnginePlanner.naturalFade(out), name)
            val candidates = ClubEnginePlanner.generateCandidates(
                request(out, track("b", 122.0, FLAT)), BuiltInRecipeCatalog.entries).candidates
            assertTrue(candidates.none { it.recipeParams["naturalFadeOut"] == 1.0 }, name)
            val portfolio = PairPlanner.planPortfolio(request(out, track("b", 122.0, FLAT)))
            assertTrue(portfolio.candidates.none { it.recipeParams["naturalFadeOut"] == 1.0 }, name)
        }
    }

    @Test fun aLongFadeNeedsNoReverbAndNoEcho() {
        val out = track("a", 120.0, longFade())
        val fade = assertNotNull(ClubEnginePlanner.naturalFade(out))
        assertTrue(fade.audibleTailMs >= 10_000L, "${fade.audibleTailMs}")
        val plan = naturalPlan(out, track("b", 122.0, FLAT))
        assertEquals(0.0, plan.recipeParams["naturalFadeShortTail"])
        val move = assertNotNull(plan.choreography)
        assertNull(move.outgoingLoopStartSec)
        assertTrue(plan.overlapDurationMs <= 16_000L)
        val curves = ClubEngineCurves(plan, move)
        assertAUntouchedAndFiltersOpen(curves)
        assertAllZero(curves.landingSend(EnvelopeKind.REVERB_SEND))
        assertAllZero(curves.landingSend(EnvelopeKind.ECHO_SEND))
    }

    @Test fun aSongThatDoesNotRiseGetsATwoSecondEqualPowerFadeInAndOneThatDoesStaysAtFullLevel() {
        val out = track("a", 120.0, longFade())
        val flatIn = naturalPlan(out, track("b", 122.0, FLAT))
        assertEquals(1.0, flatIn.recipeParams["naturalFadeInB"])
        val fadeIn = ClubEngineCurves(flatIn, assertNotNull(flatIn.choreography)).fader(DeckTarget.IN)
        assertEquals(0f, ChoreoGuard.evaluateLaneAt(fadeIn, 0.0), 1e-5f)
        for (t in listOf(.5, 1.0, 1.5)) {
            assertEquals(sin(t / 2.0 * PI / 2).toFloat(), ChoreoGuard.evaluateLaneAt(fadeIn, t), 5e-3f, "t=$t")
        }
        assertEquals(1f, ChoreoGuard.evaluateLaneAt(fadeIn, 2.0), 1e-5f)
        assertEquals(1f, fadeIn.values.last())

        // B's first section edge lifts it by 16 dB at 8 s: it enters at full level.
        val rising = FLAT.mapIndexed { i, _ -> if (i < 7) -30f else -14f }
        val risingIn = naturalPlan(out, track("b", 122.0, rising))
        assertEquals(0.0, risingIn.recipeParams["naturalFadeInB"])
        val full = ClubEngineCurves(risingIn, assertNotNull(risingIn.choreography)).fader(DeckTarget.IN)
        assertEquals(0f, ChoreoGuard.evaluateLaneAt(full, 0.0), 1e-5f)
        assertEquals(1f, ChoreoGuard.evaluateLaneAt(full, .05), 1e-5f)
        assertEquals(1f, full.values.last())
        // B's opening lands as A finishes: its first section edge is the end of the overlap.
        assertEquals(8_000L, risingIn.overlapDurationMs)
    }

    @Test fun aVerifiedNaturalFadeLeadsTheRankingOverFilteredBlends() {
        val portfolio = PairPlanner.planPortfolio(request(track("a", 120.0, longFade()), track("b", 122.0, FLAT)))
        val winner = assertNotNull(portfolio.winner, portfolio.refusalDetail)
        assertEquals(1.0, winner.recipeParams["naturalFadeOut"])
        assertNull(winner.choreography?.outgoingLoopStartSec)
        assertTrue(portfolio.candidates.any { it.recipeParams["naturalFadeOut"] != 1.0 },
            "Portfolio should keep a non-natural fallback candidate")

        val rising = FLAT.mapIndexed { i, _ -> if (i < 7) -30f else -14f }
        val risingPortfolio = PairPlanner.planPortfolio(request(track("a", 120.0, longFade()), track("b", 122.0, rising)))
        val risingWinner = assertNotNull(risingPortfolio.winner, risingPortfolio.refusalDetail)
        assertEquals(1.0, risingWinner.recipeParams["naturalFadeOut"])
        assertEquals(0.0, risingWinner.recipeParams["naturalFadeInB"])
    }

    @Test fun naturalFadeCompilesWithOpenFiltersAndReverbOnlyUnderAShortTail() {
        for (short in listOf(true, false)) for (fadeInB in listOf(true, false)) {
            val fixture = CanonicalFixture()
            val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
            val base = fixture.plan(recipe, DjLevel.CLUB)
            val plan = base.copy(
                recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0, "naturalFadeOut" to 1.0,
                    "naturalFadeShortTail" to (if (short) 1.0 else 0.0),
                    "naturalFadeInB" to (if (fadeInB) 1.0 else 0.0)),
                choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
                fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry)), "short=$short fadeInB=$fadeInB").value
            val rack = assertNotNull(script.vc108Rack)
            assertEquals(Vc108FilterMode.BYPASS, rack.outgoing.filterMode)
            assertEquals(Vc108FilterMode.BYPASS, rack.incoming.filterMode)
            assertEquals(0f, rack.outgoing.echoReturn)
            assertEquals(0f, rack.incoming.hallReturn)
            assertTrue(script.envelopes.none { it.kind == EnvelopeKind.HIGH_PASS_HZ || it.kind == EnvelopeKind.LOW_PASS_HZ })
            assertTrue(script.envelopes.none { it.kind == EnvelopeKind.ECHO_SEND })
            val reverb = script.envelopes.firstOrNull { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.REVERB_SEND }
            if (short) {
                assertTrue(rack.outgoing.hallReturn > 0f)
                assertTrue(assertNotNull(reverb).values.max() > .7f)
                assertEquals(0f, reverb.values.last())
            } else {
                assertEquals(0f, rack.outgoing.hallReturn)
                assertNull(reverb)
            }
        }
    }

    @Test fun longSweepLowPassKeepsNoWarmthAndPhraseBlendKeepsItsPlainResonance() {
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        fun compile(move: Vc108Choreography): TransitionScriptV1 {
            val base = fixture.plan(recipe, DjLevel.CLUB)
            val plan = base.copy(recipeParams = base.recipeParams + ("clubEngine" to 1.0), choreography = move)
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
            return assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
                fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry)), "$move").value
        }
        val sweep = assertNotNull(compile(Vc108Choreography(DjTechnique.PHRASE_BLEND, longSweep = true)).vc108Rack)
        assertEquals(Vc108FilterMode.LPF24, sweep.outgoing.filterMode)
        assertEquals(0f, sweep.outgoing.muffleWarmth)
        assertEquals(0f, sweep.incoming.muffleWarmth)
        // melodySwap must not lend an ordinary phrase blend the split sweep's resonance.
        for (melodySwap in listOf(false, true)) {
            val blend = assertNotNull(compile(Vc108Choreography(DjTechnique.PHRASE_BLEND, melodySwap = melodySwap)).vc108Rack)
            assertEquals(Vc108FilterMode.HPF, blend.outgoing.filterMode)
            assertEquals(.707f, blend.outgoing.filterResonance, "melodySwap=$melodySwap")
        }
    }

    private fun assertAUntouchedAndFiltersOpen(curves: ClubEngineCurves) {
        val release = curves.release
        val a = curves.fader(DeckTarget.OUT)
        // A is exactly as recorded until the last 50 ms, then closes.
        for (i in a.timesSec.indices) if (a.timesSec[i] <= release - .0501) assertEquals(1f, a.values[i], "t=${a.timesSec[i]}")
        assertEquals(0f, a.values.last())
        assertNull(curves.filterLane(DeckTarget.OUT))
        assertNull(curves.filterLane(DeckTarget.IN))
        // A is never coloured: every band stays at unity from t=0 to the release.
        for (lane in curves.rackLanes(DeckTarget.OUT)) assertTrue(lane.values.all { it == 1f }, "OUT ${lane.kind}")
        // B keeps every band but the sub-bass open; its sub-bass eases in so un-beatmatched basses do not collide
        // under the loud start of A's fade, and is at unity by the handover.
        val inLanes = curves.rackLanes(DeckTarget.IN)
        for (lane in inLanes.filter { it.kind != Vc109LaneKind.LR4_LOW_GAIN }) {
            assertTrue(lane.values.all { it == 1f }, "IN ${lane.kind}")
        }
        val low = inLanes.single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertEquals(1f, low.values.last(), "IN low band must be neutral at the handover")
        assertTrue(low.timesSec.last() <= release + 1e-9, "IN low band must not extend past the handover")
        assertTrue(low.values.all { it in .15f..1f }, "IN low band ${low.values}")
        assertTrue(low.values.zipWithNext().all { (a, b) -> b >= a - 1e-6f }, "IN low band eases up monotonically")
        if (release - curves.hold > .1) assertEquals(.15f, low.values.min(), 1e-5f)
        assertTrue(!curves.landingTail)
    }

    private fun assertAllZero(lane: EnvelopeLane) = assertTrue(lane.values.all { it == 0f }, "${lane.kind} ${lane.values}")

    private fun naturalPlan(out: TrackAnalysisV3, incoming: TrackAnalysisV3): TransitionPlanV1 {
        val candidates = ClubEnginePlanner.generateCandidates(request(out, incoming), BuiltInRecipeCatalog.entries).candidates
        return assertNotNull(candidates.firstOrNull { it.recipeParams["naturalFadeOut"] == 1.0 },
            candidates.joinToString { it.planId })
    }

    private fun request(out: TrackAnalysisV3, incoming: TrackAnalysisV3) =
        PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000)

    /** Falls from 214 s over about three seconds, ending 31 dB down. */
    private fun shortFade(): List<Float> = List(CURVE) { i ->
        when {
            i <= 214 -> -14f
            i == 215 -> -17f
            i == 216 -> -28f
            else -> -45f
        }
    }

    /** Falls 3.5 dB a second from 205 s to the end. */
    private fun longFade(): List<Float> = List(CURVE) { i -> if (i <= 205) -14f else (-14f - 3.5f * (i - 205)) }

    /** failure: dur 349.9 s, audible end 345.75 s, p90 -13.2; falls 341 s -> 346 s and ends 44 dB under the body. */
    private fun failureTrack(): TrackAnalysisV3 {
        val tail = listOf(-16.6f, -17.2f, -20.5f, -29.9f, -43.5f, -57.6f)
        return track("failure", 120.0, List(341) { -16.5f } + tail, durationMs = 349_900L, audibleEndMs = 345_750L, p90 = -13.2f)
    }

    /** A flat plateau, then [fall] starting at curve index [firstIndex]; the curve ends with the fall. */
    private fun fadeTrack(id: String, durationMs: Long, p90: Float, firstIndex: Int, fall: List<Float>, plateau: Float) =
        track(id, 120.0, List(firstIndex) { plateau } + fall, durationMs = durationMs, p90 = p90)

    private fun structure(extra: List<StructureSectionV3> = emptyList(), durationMs: Long = DURATION) = SongStructureV3(
        sections = listOf(
            StructureSectionV3(0, 8_000, type = SectionType.INTRO, energy = .4f, confidence = .8f),
            StructureSectionV3(8_000, durationMs, type = SectionType.VERSE, energy = .7f, confidence = .8f),
        ) + extra,
    )

    private fun track(id: String, bpm: Double, curve: List<Float>, durationMs: Long = DURATION,
        audibleEndMs: Long = durationMs, p90: Float = -14f): TrackAnalysisV3 {
        val beatMs = 60_000.0 / bpm
        val beats = (0 until (durationMs / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, audibleEndMs = audibleEndMs, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((durationMs / 20).toInt()) { 0f },
            energyCurve = List(128) { .7f },
            shortTermLufsCurve = curve, integratedLufs = -14f, loudSectionP90Lufs = p90,
            structure = structure(durationMs = durationMs).copy(phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) }),
            keyCamelot = "8A", keyConfidence = .9f,
        )
    }

    private companion object {
        const val DURATION = 220_000L
        const val CURVE = 218
        val FLAT = List(CURVE) { -14f }
    }
}
