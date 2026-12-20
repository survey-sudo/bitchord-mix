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
        for (deck in DeckTarget.entries) for (lane in curves.rackLanes(deck)) {
            assertTrue(lane.values.all { it == 1f }, "$deck ${lane.kind}")
        }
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

    private fun structure(extra: List<StructureSectionV3> = emptyList()) = SongStructureV3(
        sections = listOf(
            StructureSectionV3(0, 8_000, type = SectionType.INTRO, energy = .4f, confidence = .8f),
            StructureSectionV3(8_000, DURATION, type = SectionType.VERSE, energy = .7f, confidence = .8f),
        ) + extra,
    )

    private fun track(id: String, bpm: Double, curve: List<Float>): TrackAnalysisV3 {
        val beatMs = 60_000.0 / bpm
        val beats = (0 until (DURATION / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = DURATION, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((DURATION / 20).toInt()) { 0f },
            energyCurve = List(128) { .7f },
            shortTermLufsCurve = curve, integratedLufs = -14f, loudSectionP90Lufs = -14f,
            structure = structure().copy(phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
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
