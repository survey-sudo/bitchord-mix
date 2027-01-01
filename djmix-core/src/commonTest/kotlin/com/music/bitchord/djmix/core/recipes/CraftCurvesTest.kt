package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TeaseMask
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.VocalForegroundSpan
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import com.music.bitchord.djmix.core.planner.TeaseMaskResolver
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The three-phase craft blend: tease under A, landing, carry; masks thin B only while both play. */
class CraftCurvesTest {
    private fun plan(
        teaseBars: Int, carryBars: Int, bpm: Double, craft: CraftBlend,
        params: Map<String, Double> = emptyMap(), tailMs: Double = 0.0,
    ): TransitionPlanV1 {
        val beatMs = 60_000.0 / bpm
        val barMs = beatMs * 4
        val teaseMs = barMs * teaseBars
        val carryMs = barMs * carryBars
        return TransitionPlanV1(
            planId = "craft", generation = 1, outTrackId = "a", inTrackId = "b",
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.BRIDGE,
            frozenExitMs = 0, frozenEntryMs = 0,
            swapDownbeatMs = teaseMs.roundToLong(),
            overlapDurationMs = (teaseMs + carryMs + tailMs).roundToLong(),
            barDurationMs = barMs.roundToLong(),
            recipeId = "S2", recipeName = "Phrase Blend",
            recipeParams = mapOf("clubEngine" to 1.0) + params,
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true, craft = craft),
        )
    }

    /** M6, BHYT > Break It: A was thinned away at the landing though B's voice waited for A's to finish. */
    @Test fun aCarriesOnWhereTheStemsKeepTheVoicesApart() {
        val dry = plan(8, 4, 149.0, CraftBlend(CraftMove.MARRIED, 8, 4, TeaseMask(vocalClash = true)))
        val finish = dry.swapDownbeatMs + 2_900
        val apart = dry.copy(recipeParams = dry.recipeParams + ("craftVocalDuck" to 1.0),
            requiredStems = DeckTarget.entries.map { DeckStemRequirement(it, StemKind.VOCALS) }.toSet(),
            choreography = dry.choreography!!.copy(vocalFinishOffsetMs = finish, incomingVocalDelayMs = finish))
        val clash = apart.copy(choreography = apart.choreography!!.copy(incomingVocalDelayMs = 0))
        val t = dry.swapDownbeatMs / 1000.0 + 1.0
        fun heard(p: TransitionPlanV1) = bands(ClubEngineCurves(p, p.choreography!!), DeckTarget.OUT).let { lanes ->
            at(lanes.getValue(Vc109LaneKind.LR4_LOW_MID_GAIN), t) to at(lanes.getValue(Vc109LaneKind.LR4_HIGH_MID_GAIN), t)
        }
        assertTrue(heard(apart).first > .7 && heard(apart).second > .7, "${heard(apart)}")
        assertEquals(heard(dry), heard(clash))
        assertTrue(heard(dry).first < .01 && heard(dry).second < .4, "${heard(dry)}")
        val fitted = clash.copy(recipeParams = clash.recipeParams + (VocalTakeoff.FITTED_PARAM to 1.0))
        assertTrue(heard(fitted).first > .7 && heard(fitted).second > .7, "${heard(fitted)}")
    }

    private fun at(lane: Vc109AutomationLane, t: Double): Double {
        val ts = lane.timesSec
        val vs = lane.values
        if (t <= ts.first()) return vs.first().toDouble()
        if (t >= ts.last()) return vs.last().toDouble()
        var lo = 0
        var hi = ts.lastIndex
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (ts[mid] <= t) lo = mid else hi = mid
        }
        val dt = ts[hi] - ts[lo]
        if (dt <= 1e-12) return vs[hi].toDouble()
        val u = ((t - ts[lo]) / dt).coerceIn(0.0, 1.0)
        return vs[lo] + (vs[hi] - vs[lo]) * u
    }

    private fun at(lane: EnvelopeLane, t: Double): Double = ChoreoGuard.evaluateLaneAt(lane, t).toDouble()

    private fun bands(curves: ClubEngineCurves, deck: DeckTarget) =
        curves.rackLanes(deck).associateBy { it.kind }

    private fun shareBelow(hz: Double): Double =
        (ln(hz.coerceAtLeast(40.0) / 40.0) / ln(16_000.0 / 40.0)).coerceIn(0.0, 1.0)

    private val bandEdges = doubleArrayOf(150.0, 650.0, 3500.0)
    private val bandCenters = doubleArrayOf(100.0, 400.0, 1500.0, 6000.0)

    private fun bandWeight(index: Int): Double {
        val lo = if (index == 0) 40.0 else bandEdges[index - 1]
        val hi = if (index == 3) 16_000.0 else bandEdges[index]
        return shareBelow(hi) - shareBelow(lo)
    }

    private fun bandShare(index: Int, filter: EnvelopeLane?, t: Double): Double {
        if (filter == null) return 1.0
        val hz = at(filter, t).coerceAtLeast(20.0)
        val fc = bandCenters[index]
        return when (filter.kind) {
            EnvelopeKind.LOW_PASS_HZ -> 1.0 / sqrt(1.0 + (fc / hz).pow(8))
            EnvelopeKind.HIGH_PASS_HZ -> 1.0 / sqrt(1.0 + (hz / fc).pow(8))
            else -> 1.0
        }
    }

    /** Equal-loudness songs, equal power per band, fader + LR4 bands + one-pole-ish filter power shares. */
    private fun deckPower(curves: ClubEngineCurves, deck: DeckTarget, t: Double): Double {
        val fader = at(curves.fader(deck), t)
        val rack = bands(curves, deck)
        val filter = curves.filterLane(deck)
        val kinds = listOf(Vc109LaneKind.LR4_LOW_GAIN, Vc109LaneKind.LR4_LOW_MID_GAIN,
            Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_AIR_GAIN)
        var power = 0.0
        for ((index, kind) in kinds.withIndex()) {
            val gain = rack[kind]?.let { at(it, t) } ?: 1.0
            power += bandWeight(index) * gain * gain * bandShare(index, filter, t)
        }
        return fader * fader * power
    }

    private fun loudnessSpan(curves: ClubEngineCurves, release: Double): Double {
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        var t = 0.0
        while (t <= release + 1e-9) {
            val power = max(1e-9, deckPower(curves, DeckTarget.OUT, t) + deckPower(curves, DeckTarget.IN, t))
            val db = 10.0 * log10(power)
            lo = min(lo, db)
            hi = max(hi, db)
            t += .020
        }
        return hi - lo
    }

    private val masks = listOf(
        TeaseMask(),
        TeaseMask(keyClash = true),
        TeaseMask(grooveClash = true),
        TeaseMask(keyClash = true, grooveClash = true),
        TeaseMask(vocalClash = true),
        TeaseMask(vocalTrading = true),
    )

    @Test
    fun lowBandsNeverSumAboveOneAndSwapOnTheLandingBeat() {
        for (mask in masks) {
            val p = plan(8, 8, 124.0, CraftBlend(CraftMove.MARRIED, 8, 8, mask))
            val curves = ClubEngineCurves(p, p.choreography!!)
            val lowA = bands(curves, DeckTarget.OUT).getValue(Vc109LaneKind.LR4_LOW_GAIN)
            val lowB = bands(curves, DeckTarget.IN).getValue(Vc109LaneKind.LR4_LOW_GAIN)
            assertEquals(1.0, at(lowB, curves.strike), 1e-4, "$mask B bass full on landing")
            assertEquals(0.0, at(lowA, curves.strike), 1e-4, "$mask A bass gone on landing")
            assertEquals(0.0, at(lowB, curves.strike - curves.beat), 1e-4, "$mask B bass off before swap")
            assertEquals(1.0, at(lowA, curves.strike - curves.beat), 1e-4, "$mask A bass on before swap")
            var t = 0.0
            while (t <= curves.release + 1e-9) {
                val sum = at(lowA, t) + at(lowB, t)
                assertTrue(sum <= 1.000001, "$mask low sum $sum at $t")
                t += .005
            }
        }
    }

    @Test
    fun keyClashThinsBToDrumsAndHatsUntilTheOpeningWindow() {
        val craft = CraftBlend(CraftMove.MARRIED, 8, 8, TeaseMask(keyClash = true))
        val p = plan(8, 8, 120.0, craft)
        val curves = ClubEngineCurves(p, p.choreography!!)
        val a = bands(curves, DeckTarget.OUT)
        val b = bands(curves, DeckTarget.IN)
        val openStart = curves.strike - curves.beat * 2
        var t = .05
        while (t < openStart - .05) {
            for (kind in listOf(Vc109LaneKind.LR4_LOW_MID_GAIN, Vc109LaneKind.LR4_HIGH_MID_GAIN)) {
                val av = at(a.getValue(kind), t)
                val bv = at(b.getValue(kind), t)
                val db = if (bv <= 1e-6) -120.0 else 20.0 * log10(bv / av)
                assertTrue(db <= -12.0, "$kind suppression ${db}dB at $t (A=$av B=$bv)")
            }
            t += .05
        }
        // With a ready drum stem B's bands stay unmasked and the phraseDrumLead stem lanes are emitted.
        val wet = plan(8, 8, 120.0, craft, mapOf("phraseDrumLead" to 1.0))
        val wetCurves = ClubEngineCurves(wet, wet.choreography!!)
        val wetB = bands(wetCurves, DeckTarget.IN)
        assertTrue(at(wetB.getValue(Vc109LaneKind.LR4_HIGH_MID_GAIN), curves.strike * .5) > .45)
        val lead = wetCurves.phraseDrumLead()
        assertEquals(3, lead.size)
        assertTrue(lead.all { it.deck == DeckTarget.IN && it.timesSec.first() == 0.0 && it.values.last() == 1f })
        // Craft 7: drums alone own bars 0..7.5; B's tonal stems open linearly across 7.5..8.25.
        // The ramp spans 3 beats (strike-2b .. strike+b), so its midpoint is strike - 0.5*beat (bar 7.875), not strike - beat.
        val strike = wetCurves.strike
        val beat = wetCurves.beat
        for (lane in lead) {
            assertEquals(listOf(0.0, strike - 2 * beat, strike + beat), lane.timesSec)
            assertEquals(0.0, at(lane, strike - 2 * beat - .001), 1e-6)
            assertEquals(1.0 / 3.0, at(lane, strike - beat), 1e-4)
            assertEquals(.5, at(lane, strike - beat * .5), 1e-4)
            assertEquals(1.0, at(lane, strike + beat), 1e-6)
        }
    }

    @Test
    fun grooveClashKeepsBAboveFourKilohertzOutUntilTheLanding() {
        val craft = CraftBlend(CraftMove.MARRIED, 8, 8, TeaseMask(grooveClash = true))
        val p = plan(8, 8, 120.0, craft)
        val curves = ClubEngineCurves(p, p.choreography!!)
        val filter = assertNotNull(curves.filterLane(DeckTarget.IN))
        assertEquals(EnvelopeKind.LOW_PASS_HZ, filter.kind)
        val air = bands(curves, DeckTarget.IN).getValue(Vc109LaneKind.LR4_AIR_GAIN)
        var t = 0.0
        while (t < curves.strike - .001) {
            assertTrue(at(filter, t) <= 2200.5, "B LPF ${at(filter, t)} at $t")
            assertEquals(0.0, at(air, t), 1e-5, "B air at $t")
            t += .010
        }
        assertTrue(at(filter, curves.strike + curves.beat) >= 19_990.0)
        val aFilter = assertNotNull(curves.filterLane(DeckTarget.OUT))
        assertTrue(at(aFilter, curves.strike * .5) >= 17_900.0)
        assertTrue(at(aFilter, curves.strike) <= 2_810.0, "A LPF at landing ${at(aFilter, curves.strike)}")
    }

    @Test
    fun loudnessStaysWithinTwoPointTwoLuAndNoFastStepsOutsideTheBassSwap() {
        for (move in listOf(CraftMove.MARRIED, CraftMove.CROSSING_FILTERS)) {
            val p = plan(8, 8, 124.0, CraftBlend(move, 8, 8))
            val curves = ClubEngineCurves(p, p.choreography!!)
            val span = loudnessSpan(curves, curves.release)
            assertTrue(span <= 2.2, "$move loudness span $span")
        }
        for (mask in masks) {
            val p = plan(8, 8, 124.0, CraftBlend(CraftMove.MARRIED, 8, 8, mask))
            val curves = ClubEngineCurves(p, p.choreography!!)
            val swapStart = curves.strike - curves.beat
            var prev: Double? = null
            var t = 0.0
            while (t <= curves.release + 1e-9) {
                val power = max(1e-9, deckPower(curves, DeckTarget.OUT, t) + deckPower(curves, DeckTarget.IN, t))
                val db = 10.0 * log10(power)
                prev?.let { before ->
                    val inSwap = t > swapStart - .021 && t <= curves.strike + .021
                    if (!inSwap) assertTrue(abs(db - before) <= 1.5,
                        "$mask step ${db - before}dB at $t")
                }
                prev = db
                t += .020
            }
            assertEquals(0.0, at(curves.fader(DeckTarget.OUT), curves.release), 1e-6)
            assertEquals(0.0, deckPower(curves, DeckTarget.OUT, curves.release), 1e-6)
        }
    }

    @Test
    fun teaseMaskResolverReadsKeyChromaGrooveAndVocalEvidence() {
        val p = plan(4, 4, 120.0, CraftBlend(CraftMove.MARRIED, 4, 4))
        val noteA = List(12) { if (it == 0) 1f else 0f }
        val noteB = List(12) { if (it == 1) 1f else 0f }
        fun analysis(
            key: String? = "8A", keyConfidence: Float = .9f,
            chroma: List<List<Float>> = emptyList(), vocal: List<Float> = emptyList(),
            craft: CraftFeaturesV1? = null,
        ) = TrackAnalysisV3(
            trackId = "t", durationMs = 220_000L, analysisLevel = AnalysisLevel.FULL, bpm = 120.0,
            gridConfidence = .95f, beatsMs = (0 until 440).map { it * 500L },
            downbeatsMs = (0 until 440 step 4).map { it * 500L }, vocalPresence50fps = vocal,
            perBeatChroma = chroma, keyCamelot = key, keyConfidence = keyConfidence, craft = craft,
        )
        val rough = List(440) { if (it % 2 == 0) noteA else noteB }
        val roughB = List(440) { if (it % 2 == 0) noteB else noteA }
        val smooth = List(440) { noteA }
        val roughOut = analysis(key = "8A", chroma = rough)
        val roughIn = analysis(key = "10A", chroma = roughB)
        assertTrue(TeaseMaskResolver.resolve(roughOut, roughIn, p).keyClash)
        assertTrue(!TeaseMaskResolver.resolve(roughOut, roughIn.copy(keyCamelot = "9A"), p).keyClash)
        assertTrue(!TeaseMaskResolver.resolve(analysis(key = "8A", chroma = smooth),
            analysis(key = "10A", chroma = smooth), p).keyClash)
        assertTrue(TeaseMaskResolver.resolve(roughOut.copy(keyConfidence = .1f),
            analysis(key = null, keyConfidence = 0f, chroma = roughB), p).keyClash)

        fun craft(hats: List<Float>, swing: Float) = CraftFeaturesV1(
            barStartMs = List(110) { it * 2_000L }, endMs = 220_000L, phraseOffset = 0, phraseOffset8 = 0,
            phraseConfidence = .8f, subDb = List(110) { -12f }, lowMidDb = List(110) { -14f },
            midDb = List(110) { -14f }, highDb = List(110) { -16f }, rmsDb = List(110) { -12f },
            onsetRate = List(110) { 2f }, vocal = List(110) { 0f }, payoff = List(110) { 0f },
            coreRmsDb = -12f, hats16 = hats, swing = swing,
        )
        val hatsA = List(16) { if (it % 4 == 0) 1f else 0f }
        val hatsB = List(16) { if (it % 4 == 2) 1f else 0f }
        assertTrue(TeaseMaskResolver.resolve(analysis(craft = craft(hatsA, .5f)),
            analysis(craft = craft(hatsB, .7f)), p).grooveClash)
        assertTrue(!TeaseMaskResolver.resolve(analysis(craft = craft(hatsA, .5f)),
            analysis(craft = craft(hatsA, .5f)), p).grooveClash)
        assertTrue(!TeaseMaskResolver.resolve(analysis(), analysis(), p).grooveClash)

        val frames = 11_000
        val both = List(frames) { .5f }
        val silent = List(frames) { 0f }
        assertTrue(TeaseMaskResolver.resolve(analysis(vocal = both), analysis(vocal = both), p).vocalClash)
        val alternatingOut = List(frames) { if (it < 400) .5f else 0f }
        val alternatingIn = List(frames) { if (it >= 400) .5f else 0f }
        assertTrue(!TeaseMaskResolver.resolve(analysis(vocal = alternatingOut),
            analysis(vocal = alternatingIn), p).vocalClash)
        val short = List(frames) { if (it < 50) .5f else 0f }
        assertTrue(!TeaseMaskResolver.resolve(analysis(vocal = short), analysis(vocal = short), p).vocalClash)
        assertTrue(!TeaseMaskResolver.resolve(analysis(vocal = silent), analysis(vocal = silent), p).vocalClash)
        // Voices the detector missed still clash when the lyrics place them.
        val sung = listOf(LyricPhraseSpan(0, 6_000))
        assertTrue(TeaseMaskResolver.resolve(analysis(vocal = silent), analysis(vocal = silent), p, sung, sung).vocalClash)
        assertTrue(!TeaseMaskResolver.resolve(analysis(vocal = silent), analysis(vocal = silent), p, sung, emptyList()).vocalClash)
    }

    @Test
    fun craftScriptsPassTheExistingGuardsWithoutRuleChanges() {
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val blends = listOf(
            CraftBlend(CraftMove.MARRIED, 4, 4),
            CraftBlend(CraftMove.MARRIED, 4, 4, TeaseMask(keyClash = true)),
            CraftBlend(CraftMove.MARRIED, 4, 4, TeaseMask(grooveClash = true)),
            CraftBlend(CraftMove.MARRIED, 4, 4, TeaseMask(vocalClash = true)),
            CraftBlend(CraftMove.CROSSING_FILTERS, 4, 4),
        )
        for (blend in blends) {
            val fixture = CanonicalFixture(release = 16.0)
            val base = fixture.plan(recipe, DjLevel.FESTIVAL)
            val p = base.copy(mixEnergy = 50,
                recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0),
                choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true,
                    craft = blend))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(p, fixture.geometry, fixture.sr)
            val compiled = RecipeInterpreter.compileFrozen(recipe, p, geometry,
                fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry),
                useNoStemVariant = true)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$blend: $compiled").value
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, p), "$blend guard")
            assertTrue(ForbiddenFxGuard.refusal(script) == null, "$blend forbidden fx")
        }
        // Loop moves carry A's loop through the built geometry and keep their fast drop cuts legal.
        val loopBlends = listOf(
            Triple(CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4), 24.0, 16.0),
            Triple(CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4, TeaseMask(vocalClash = true)), 24.0, 16.0),
            Triple(CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0), 16.2, 16.0),
            Triple(CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0, TeaseMask(vocalClash = true)), 16.2, 16.0),
            Triple(CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0), 16.0, 16.0),
        )
        for ((blend, release, strike) in loopBlends) {
            val fixture = CanonicalFixture(release = release)
            val base = fixture.plan(recipe, DjLevel.FESTIVAL)
            val p = base.copy(mixEnergy = 50,
                swapDownbeatMs = base.frozenExitMs + (strike * 1000).roundToLong(),
                recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0),
                choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true,
                    craft = blend))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(p, fixture.geometry, fixture.sr)
            val compiled = RecipeInterpreter.compileFrozen(recipe, p, geometry,
                fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry),
                useNoStemVariant = true)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$blend: $compiled").value
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, p), "$blend guard")
            assertTrue(ForbiddenFxGuard.refusal(script) == null, "$blend forbidden fx")
        }
    }

    @Test
    fun loopMovesBalanceBassKeepAFullUntilStrikeAndSilenceAByRelease() {
        val cases = listOf(
            Triple(CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4), 0.0, 0.0),
            Triple(CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0), 0.0, 0.0),
            Triple(CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0), 0.2, 0.0),
            Triple(CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0), 0.3, 0.0),
        )
        for ((craft, tail, _) in cases) {
            val p = plan(8, craft.carryBars, 124.0, craft, tailMs = tail * 1000)
            val curves = ClubEngineCurves(p, p.choreography!!)
            val lowA = bands(curves, DeckTarget.OUT).getValue(Vc109LaneKind.LR4_LOW_GAIN)
            val lowB = bands(curves, DeckTarget.IN).getValue(Vc109LaneKind.LR4_LOW_GAIN)
            var t = 0.0
            while (t <= curves.release + 1e-9) {
                val sum = at(lowA, t) + at(lowB, t)
                assertTrue(sum <= 1.000001, "$craft tail $tail low sum $sum at $t")
                t += .005
            }
            assertEquals(1.0, at(lowB, curves.strike), 1e-4, "$craft tail $tail B bass full on strike")
            assertEquals(0.0, at(lowA, curves.strike), 1e-4, "$craft tail $tail A bass gone on strike")
            assertEquals(1.0, at(curves.fader(DeckTarget.IN), curves.strike), 1e-4, "$craft tail $tail B full on strike")
            val outFader = curves.fader(DeckTarget.OUT)
            assertEquals(0.0, at(outFader, curves.release), 1e-6, "$craft tail $tail A silent at release")
            assertEquals(0f, outFader.values.last(), "$craft tail $tail A fader ends silent")
            if (craft.move == CraftMove.HOOK_BUILD_DROP) {
                val inFilter = assertNotNull(curves.filterLane(DeckTarget.IN))
                assertTrue(at(inFilter, minOf(curves.strike + .025, curves.release)) >= 19_000.0,
                    "$craft tail $tail B LPF opens within 25 ms")
                assertEquals(0.0, at(lowB, 0.0), 1e-4, "$craft tail $tail B bass off at entry, opens with the loop")
            }
        }
    }

    @Test
    fun phraseLoopCarryPulsesOnTheBeatAndOpensItsFilter() {
        val p = plan(8, 4, 120.0, CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4))
        val curves = ClubEngineCurves(p, p.choreography!!)
        val outFilter = assertNotNull(curves.filterLane(DeckTarget.OUT))
        assertEquals(EnvelopeKind.HIGH_PASS_HZ, outFilter.kind)
        assertEquals(20.0, at(outFilter, 0.0), 1e-3)
        assertTrue(at(outFilter, curves.strike) in 235.0..245.0, "A HPF at strike ${at(outFilter, curves.strike)}")
        assertTrue(at(outFilter, curves.release) in 880.0..920.0, "A HPF at release ${at(outFilter, curves.release)}")
        val outFader = curves.fader(DeckTarget.OUT)
        assertEquals(1.0, at(outFader, curves.strike - .05), .02)
        val carryBeats = ((curves.release - curves.strike) / curves.beat).roundToInt()
        assertEquals(16, carryBeats)
        for (k in 0 until carryBeats) {
            val beatT = curves.strike + k * curves.beat
            val expected = .65 * (1.0 - k.toDouble() / carryBeats)
            assertEquals(expected, at(outFader, beatT), .01, "beat $k peak")
            assertEquals(0.0, at(outFader, beatT + curves.beat * .5), .01, "beat $k trough")
        }
        for (k in 0 until carryBeats) {
            for (frac in listOf(.25, .5, .75)) {
                val pos = k + frac
                if (pos >= carryBeats) continue
                val center = kotlin.math.floor(pos + .5).toInt().coerceIn(0, carryBeats)
                val shape = .5 + .5 * kotlin.math.cos(2 * kotlin.math.PI * (pos - center))
                val expected = .65 * (1.0 - center.toDouble() / carryBeats) * shape
                assertEquals(expected, at(outFader, curves.strike + pos * curves.beat), .01, "pulse shape $k $frac")
            }
        }
        var previous = at(outFader, 0.0)
        var t = .001
        while (t <= curves.release + 1e-9) {
            val value = at(outFader, t)
            assertTrue(abs(value - previous) <= .06, "A fader click ${value - previous} at $t")
            previous = value
            t += .001
        }
        val bHigh = bands(curves, DeckTarget.IN).getValue(Vc109LaneKind.LR4_HIGH_MID_GAIN)
        assertTrue(at(bHigh, curves.strike) < .9)
        assertEquals(1.0, at(bHigh, curves.strike + curves.beat * 4), 1e-3, "B bands open by carry bar 1")
    }

    @Test
    fun hookBuildDropBuildsWithFlangerAndLandsClean() {
        for (tail in listOf(0.0, 0.2, 0.3)) {
            val p = plan(8, 0, 124.0, CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0), tailMs = tail * 1000)
            val curves = ClubEngineCurves(p, p.choreography!!)
            val bar = curves.beat * 4
            val outFilter = assertNotNull(curves.filterLane(DeckTarget.OUT))
            assertEquals(EnvelopeKind.HIGH_PASS_HZ, outFilter.kind)
            assertEquals(20.0, at(outFilter, 0.0), 1.0)
            assertTrue(at(outFilter, bar * 2) in 160.0..175.0, "HPF past bass swap ${at(outFilter, bar * 2)}")
            assertTrue(at(outFilter, bar * 5.75) in 315.0..330.0, "HPF mid sweep ${at(outFilter, bar * 5.75)}")
            assertEquals(420.0, at(outFilter, curves.strike), 1.0)
            val inFilter = assertNotNull(curves.filterLane(DeckTarget.IN))
            assertEquals(EnvelopeKind.LOW_PASS_HZ, inFilter.kind)
            assertEquals(300.0, at(inFilter, 0.0), 5.0)
            assertTrue(at(inFilter, curves.strike - .01) >= 19_000.0,
                "B LPF already open before strike ${at(inFilter, curves.strike - .01)}")
            assertTrue(at(inFilter, minOf(curves.strike + .025, curves.release)) >= 19_000.0)
            val inFader = curves.fader(DeckTarget.IN)
            assertEquals(0.0, at(inFader, 0.0), 1e-6, "B muted at the splice")
            assertTrue(at(inFader, .02) in .05..0.08, "B enters well under A ${at(inFader, .02)}")
            assertEquals(1.0, at(inFader, bar * 4), 1e-4, "B full four bars into the loop, no landing step")
            assertTrue(at(inFader, curves.strike * .25) < at(inFader, curves.strike * .75))
            assertEquals(1.0, at(inFader, curves.strike), 1e-4)
            val outFader = curves.fader(DeckTarget.OUT)
            if (tail > 0.0) assertTrue(at(outFader, curves.strike - .016) > .98, "tail plans keep the full ride to the cut")
            else {
                assertTrue(at(outFader, curves.strike - .016) in .50..0.62, "A cut fade ${at(outFader, curves.strike - .016)}")
                assertTrue(at(outFader, curves.strike - bar) in .80..0.92, "A eased but audible in last bar ${at(outFader, curves.strike - bar)}")
            }
            assertTrue(at(outFader, curves.strike) <= .21)
            if (tail > 0.0) {
                assertEquals(.2, at(outFader, curves.strike), .01)
                assertEquals(0.0, at(outFader, curves.release), 1e-6)
                assertTrue(curves.release - curves.strike <= .301)
            } else {
                assertEquals(0.0, at(outFader, curves.strike), 1e-6)
            }
            var t = 0.0
            while (t <= curves.strike + 1e-9) {
                assertTrue(max(at(outFader, t), at(inFader, t)) >= .35, "silence hole at $t")
                t += .005
            }
            val outBands = bands(curves, DeckTarget.OUT)
            assertEquals(10.0.pow(1.5 / 20.0), at(outBands.getValue(Vc109LaneKind.LR4_HIGH_MID_GAIN), curves.strike), 1e-3)
            val flanger = curves.rackLanes(DeckTarget.OUT)
                .filter { it.kind.name.startsWith("FLANGER_LANE_") }.associateBy { it.kind }
            assertEquals(setOf(Vc109LaneKind.FLANGER_LANE_WET, Vc109LaneKind.FLANGER_LANE_FEEDBACK,
                Vc109LaneKind.FLANGER_LANE_PERIOD), flanger.keys)
            val wet = flanger.getValue(Vc109LaneKind.FLANGER_LANE_WET)
            assertEquals(0f, wet.values.first())
            assertEquals(0f, wet.values.last())
            assertEquals(0.0, at(wet, curves.strike), 1e-4)
            assertTrue(wet.values.max() in .50f..Vc109LaneKind.FLANGER_MAX_WET)
            assertTrue(wet.values.all { it in 0f..Vc109LaneKind.FLANGER_MAX_WET })
            val feedback = flanger.getValue(Vc109LaneKind.FLANGER_LANE_FEEDBACK)
            assertEquals(0.0, feedback.values.first().toDouble(), 1e-3)
            assertEquals(0.0, feedback.values.last().toDouble(), 1e-3)
            assertTrue(feedback.values.all { it in 0f..Vc109LaneKind.FLANGER_MAX_FEEDBACK })
            val period = flanger.getValue(Vc109LaneKind.FLANGER_LANE_PERIOD)
            assertEquals(4 * bar, at(period, 0.0), .01)
            assertEquals(2 * bar, at(period, curves.strike * .5), .01)
            assertTrue(period.values.all {
                it in Vc109LaneKind.FLANGER_MIN_PERIOD_SEC..Vc109LaneKind.FLANGER_MAX_PERIOD_SEC
            })
            assertTrue(curves.rackLanes(DeckTarget.IN).none { it.kind.name.startsWith("FLANGER_LANE_") })
            for (deck in DeckTarget.entries) {
                val lanes = curves.rackLanes(deck)
                assertTrue(lanes.all { it.timesSec.zipWithNext().all { (a, b) -> b > a } }, "$deck rack times")
                assertTrue(lanes.all { it.timesSec.all { time -> time in 0.0..curves.release + 1e-6 } }, "$deck rack range")
            }
        }
    }

    @Test
    fun hookPreRollEntersMuffledOpensOverTheLoopWithoutSteps() {
        // Twelve-bar overlap: four muffled pre-roll bars, then eight loop bars to the landing.
        val bpm = 124.0
        val bar = 4 * 60.0 / bpm
        val loopStart = 4 * bar
        val base = plan(12, 0, bpm, CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0))
        val p = base.copy(choreography = base.choreography!!.copy(outgoingLoopStartMixSec = loopStart))
        val curves = ClubEngineCurves(p, p.choreography!!)
        assertEquals(12 * bar, curves.strike, .01)
        val inFilter = assertNotNull(curves.filterLane(DeckTarget.IN))
        assertEquals(EnvelopeKind.LOW_PASS_HZ, inFilter.kind)
        assertEquals(300.0, at(inFilter, 0.0), 5.0)
        assertEquals(650.0, at(inFilter, loopStart), 10.0)
        assertEquals(1800.0, at(inFilter, loopStart + 2 * bar), 30.0)
        assertTrue(at(inFilter, loopStart + 5 * bar) >= 19_000.0, "B open five loop bars in")
        assertTrue(at(inFilter, curves.strike - .01) >= 19_000.0, "no cutoff step at the landing")
        val inFader = curves.fader(DeckTarget.IN)
        assertEquals(0.0, at(inFader, 0.0), 1e-6, "B muted at the splice")
        assertTrue(at(inFader, .02) in .05..0.08, "B entry gain ${at(inFader, .02)}")
        assertEquals(10.0.pow(-7.0 / 20.0), at(inFader, loopStart - 3 * bar), .02)
        assertEquals(10.0.pow(-5.0 / 20.0), at(inFader, loopStart), .02)
        assertEquals(1.0, at(inFader, loopStart + 4 * bar), 1e-4)
        assertEquals(1.0, at(inFader, curves.strike - curves.beat), 1e-4, "no gain step at the landing")
        val outFilter = assertNotNull(curves.filterLane(DeckTarget.OUT))
        assertEquals(20.0, at(outFilter, loopStart), .5)
        assertEquals(150.0, at(outFilter, loopStart + 1.5 * bar), 3.0)
        assertEquals(420.0, at(outFilter, curves.strike), 1.0)
        val lowA = bands(curves, DeckTarget.OUT).getValue(Vc109LaneKind.LR4_LOW_GAIN)
        val lowB = bands(curves, DeckTarget.IN).getValue(Vc109LaneKind.LR4_LOW_GAIN)
        assertEquals(0.0, at(lowB, loopStart), 1e-4, "B bass still out as the loop starts")
        assertEquals(1.0, at(lowB, loopStart + 1.5 * bar), 1e-3, "B bass in after the swap bars")
        assertEquals(0.0, at(lowA, loopStart + 1.5 * bar), 1e-3, "A bass handed over")
        var t = 0.0
        while (t <= curves.release + 1e-9) {
            assertTrue(at(lowA, t) + at(lowB, t) <= 1.000001, "dual bass at $t")
            t += .01
        }
        val outFader = curves.fader(DeckTarget.OUT)
        assertEquals(10.0.pow(2.0 / 20.0), at(outFader, loopStart + 3 * bar), .01)
        assertEquals(10.0.pow(-3.0 / 20.0), at(outFader, curves.strike - .02), .01)
        assertEquals(0.0, at(outFader, curves.strike), 1e-6)
        val wet = curves.rackLanes(DeckTarget.OUT)
            .filter { it.kind == Vc109LaneKind.FLANGER_LANE_WET }.single()
        assertEquals(0.0, at(wet, loopStart), 1e-4, "tunnel starts with the loop")
        assertTrue(at(wet, loopStart + 4 * bar) >= .50, "tunnel grown by loop bar 4")
        assertEquals(0.0, at(wet, curves.strike), 1e-4)
    }

    @Test
    fun scheduledHookRepeatsCompileAndMalformedSchedulesAreRefused() {
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val fixture = CanonicalFixture(release = 16.0, outLoop = true)
        val g = fixture.geometry
        val loopStartSec = g.out.regionStartSec + g.out.loopStartFrame / fixture.sr.toDouble()
        val loopEndSec = g.out.regionStartSec + g.out.loopEndFrame / fixture.sr.toDouble()
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        val p = base.copy(mixEnergy = 50,
            swapDownbeatMs = base.frozenExitMs + 16_000,
            recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0),
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true,
                craft = CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0),
                outgoingLoopStartSec = loopStartSec, outgoingLoopEndSec = loopEndSec,
                outgoingLoopStartMixSec = 0.0, outgoingLoopReleaseMixSec = 16.0,
                loopRepeatLensSec = listOf(2.0, 2.0, 1.0, .5)))
        val features = CraftFeaturesV1(
            barStartMs = List(110) { it * 2_000L }, endMs = 220_000L, phraseOffset = 0, phraseOffset8 = 0,
            phraseConfidence = .8f, subDb = List(110) { -12f }, lowMidDb = List(110) { -14f },
            midDb = List(110) { -14f }, highDb = List(110) { -16f }, rmsDb = List(110) { -12f },
            onsetRate = List(110) { 0f }, vocal = List(110) { 0f }, payoff = List(110) { 0f },
            coreRmsDb = -12f,
        )
        fun track(id: String) = TrackAnalysisV3(
            trackId = id, durationMs = 220_000L, analysisLevel = AnalysisLevel.FULL, bpm = 120.0,
            gridConfidence = .95f, beatsMs = (0 until 440).map { it * 500L },
            downbeatsMs = (0 until 440 step 4).map { it * 500L }, craft = features,
        )
        // Freeze stamps the strike events (release == strike here): validation must then
        // agree with the scheduled strike position through the frozen geometry.
        val frozen = MusicalEventAlignment.freeze(p, track("out"), track("in"))
        assertNotNull(frozen.recipeParams[MusicalEventAlignment.OUT_SOURCE_MS], "strike event stamped")
        val geometry = RecipeInterpreter.freezeVc108DeckRates(frozen, g, fixture.sr)
        val compiled = RecipeInterpreter.compileFrozen(recipe, frozen, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry),
            useNoStemVariant = true)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$compiled").value
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, frozen), "scheduled guard")
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(listOf(96_000L, 96_000L, 48_000L, 24_000L), rack.outgoing.loopScheduleEnds)
        assertEquals(listOf(0L, 18_000L, 18_000L, 18_000L), rack.outgoing.loopScheduleSeams)
        // A schedule reaching outside the declared loop is refused, never silently played.
        val bad = script.copy(vc108Rack = rack.copy(outgoing = rack.outgoing.copy(
            loopScheduleEnds = listOf(999_999_999L), loopScheduleSeams = listOf(0L))))
        assertTrue(ScriptExecutionGuard.validateFrozen(bad, frozen) is MixOutcome.Refused, "oversized schedule refused")
        // Ordinary short stutters stay refused: beat-offset loops are hook-and-drop only.
        val stutter = com.music.bitchord.djmix.core.contracts.HookLoop(10, 1, 20_500, 22_000, .9f, 1f, .8f, .3f, startBeatInBar = 1)
        assertEquals("forbidden_loop_mid_phrase",
            ForbiddenFxGuard.loopRefusal(stutter, features, null, CraftMove.PHRASE_LOOP_CARRY))
    }

    @Test
    fun oneBeatRepeatSeamSurvivesFrameRoundingDown() {
        // 127 BPM at 48 kHz: beatFrames = 22677.17, so a one-beat repeat rounds
        // DOWN to 22677 frames (prevBeats 0.99999). The seam must still be the
        // half-beat ring, not the sub-beat collapse.
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val fixture = CanonicalFixture(release = 16.0, outLoop = true)
        val g = fixture.geometry
        val beatSec = 60.0 / 127.0
        val beatFrames = beatSec * fixture.sr
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        val loopStartSec = g.out.regionStartSec + g.out.loopStartFrame / fixture.sr.toDouble()
        val loopEndSec = g.out.regionStartSec + g.out.loopEndFrame / fixture.sr.toDouble()
        val p = base.copy(mixEnergy = 50,
            swapDownbeatMs = base.frozenExitMs + 16_000,
            recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0),
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true,
                craft = CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0),
                outgoingLoopStartSec = loopStartSec, outgoingLoopEndSec = loopEndSec,
                outgoingLoopStartMixSec = 0.0, outgoingLoopReleaseMixSec = 16.0,
                loopRepeatLensSec = listOf(4 * beatSec, beatSec, beatSec)))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(p, g, fixture.sr)
        val compiled = RecipeInterpreter.compileFrozen(recipe, p, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry),
            useNoStemVariant = true)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$compiled").value
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(
            listOf((4 * beatFrames).roundToLong(), beatFrames.roundToLong(), beatFrames.roundToLong()),
            rack.outgoing.loopScheduleEnds)
        assertEquals(
            listOf(0L, (0.75 * beatFrames).roundToLong(), (0.5 * beatFrames).roundToLong()),
            rack.outgoing.loopScheduleSeams)
    }

    @Test
    fun outgoingLowMidRetiresWithBassAcrossMasksWhileIncomingKeepsBody() {
        for (move in listOf(CraftMove.MARRIED, CraftMove.CROSSING_FILTERS)) for (mask in masks) {
            val p = plan(4, 4, 120.0, CraftBlend(move, 4, 4, mask))
            val curves = ClubEngineCurves(p, p.choreography!!)
            val outLanes = curves.rackLanes(DeckTarget.OUT)
            val outBass = outLanes.single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
            val outBody = outLanes.single { it.kind == Vc109LaneKind.LR4_LOW_MID_GAIN }
            for (step in 0..1600) {
                val t = step * curves.release / 1600
                assertTrue(at(outBody, t) <= at(outBass, t) + .001, "$move $mask OUT at $t")
            }
            assertEquals(1.0, at(outBody, 0.0), .001)
            val inLanes = curves.rackLanes(DeckTarget.IN)
            val inBody = inLanes.single { it.kind == Vc109LaneKind.LR4_LOW_MID_GAIN }
            assertEquals(1.0, at(inBody, curves.release), .001)
            if (!mask.keyClash) assertTrue(at(inBody, curves.strike * .5) >= .4, "$move $mask IN body kept")
        }
    }

    @Test
    fun allLaneTimesAreStrictlyIncreasingAtEveryPhaseLengthAndTempo() {
        val shapes = listOf(
            CraftBlend(CraftMove.MARRIED, 8, 8),
            CraftBlend(CraftMove.MARRIED, 8, 8, TeaseMask(keyClash = true, grooveClash = true)),
            CraftBlend(CraftMove.MARRIED, 8, 8, TeaseMask(vocalClash = true)),
            CraftBlend(CraftMove.CROSSING_FILTERS, 4, 4),
        )
        for ((tease, carry) in listOf(8 to 8, 8 to 4, 4 to 4)) {
            for (bpm in listOf(70.0, 175.0)) {
                for (shape in shapes) {
                    val craft = shape.copy(teaseBars = tease, carryBars = carry)
                    val p = plan(tease, carry, bpm, craft)
                    val curves = ClubEngineCurves(p, p.choreography!!)
                    fun check(label: String, times: List<Double>) {
                        assertTrue(times.size >= 2, "$label empty")
                        assertTrue(times.zipWithNext().all { (x, y) -> y > x }, "$label not strictly increasing")
                        assertTrue(times.all { it.isFinite() && it in 0.0..curves.release + 1e-6 }, "$label out of range")
                    }
                    for (deck in DeckTarget.entries) {
                        val fader = curves.fader(deck)
                        check("$craft $bpm $deck fader", fader.timesSec)
                        curves.filterLane(deck)?.let { check("$craft $bpm $deck filter", it.timesSec) }
                        curves.rackLanes(deck).forEach { check("$craft $bpm $deck ${it.kind}", it.timesSec) }
                    }
                }
            }
        }
        for ((craft, tailMs) in listOf(
            CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4) to 0.0,
            CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0) to 0.0,
            CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0) to 300.0,
        )) {
            for (bpm in listOf(70.0, 175.0)) {
                val p = plan(craft.teaseBars, craft.carryBars, bpm, craft, tailMs = tailMs)
                val curves = ClubEngineCurves(p, p.choreography!!)
                fun check(label: String, times: List<Double>) {
                    assertTrue(times.size >= 2, "$label empty")
                    assertTrue(times.zipWithNext().all { (x, y) -> y > x }, "$label not strictly increasing")
                    assertTrue(times.all { it.isFinite() && it in 0.0..curves.release + 1e-6 }, "$label out of range")
                }
                for (deck in DeckTarget.entries) {
                    check("$craft $bpm $deck fader", curves.fader(deck).timesSec)
                    curves.filterLane(deck)?.let { check("$craft $bpm $deck filter", it.timesSec) }
                    curves.rackLanes(deck).forEach { check("$craft $bpm $deck ${it.kind}", it.timesSec) }
                }
            }
        }
    }

    @Test
    fun grooveSwingTermUsesTheSpecDivisor() {
        // hats cosine ~0.827 (contribution .7*(1-cos) ~ .121) with a .12 swing difference:
        // spec divisor .15 gives G ~ .361 (no clash); the old .10 divisor gave ~ .421 (clash).
        fun craft(hats: List<Float>, swing: Float) = CraftFeaturesV1(
            barStartMs = List(110) { it * 2_000L }, endMs = 220_000L, phraseOffset = 0, phraseOffset8 = 0,
            phraseConfidence = .8f, subDb = List(110) { -12f }, lowMidDb = List(110) { -14f },
            midDb = List(110) { -14f }, highDb = List(110) { -16f }, rmsDb = List(110) { -12f },
            onsetRate = List(110) { 2f }, vocal = List(110) { 0f }, payoff = List(110) { 0f },
            coreRmsDb = -12f, hats16 = hats, swing = swing,
        )
        fun analysis(craft: CraftFeaturesV1) = TrackAnalysisV3(
            trackId = "t", durationMs = 220_000L, analysisLevel = AnalysisLevel.FULL, bpm = 120.0,
            gridConfidence = .95f, beatsMs = (0 until 440).map { it * 500L },
            downbeatsMs = (0 until 440 step 4).map { it * 500L }, craft = craft,
        )
        val p = plan(4, 4, 120.0, CraftBlend(CraftMove.MARRIED, 4, 4))
        val hatsA = List(16) { if (it % 4 == 0) 1f else 0f }
        val hatsB = List(16) { when { it % 4 == 0 -> 1f; it % 4 == 2 -> .68f; else -> 0f } }
        assertTrue(!TeaseMaskResolver.resolve(analysis(craft(hatsA, .5f)), analysis(craft(hatsB, .62f)), p).grooveClash,
            "swing difference .12 under the spec divisor must not clash at this hats cosine")
        // A full straight-to-triplet swing difference saturates the term and still clashes.
        assertTrue(TeaseMaskResolver.resolve(analysis(craft(hatsA, .5f)), analysis(craft(hatsB, .67f)), p).grooveClash)
    }

    @Test
    fun tradingTierNotchesOnlyTheInactiveDeckByThreeDb() {
        val timing = CraftTiming(strike = 16.0, release = 32.0, beat = .5, bar = 2.0)
        // A alone 2-6 s, B alone 20-24 s; everywhere else both or neither sing.
        val spans = listOf(
            VocalForegroundSpan(DeckTarget.OUT, 2_000L, 6_000L),
            VocalForegroundSpan(DeckTarget.IN, 20_000L, 24_000L),
        )
        fun highMid(mask: TeaseMask, deck: DeckTarget, t: Double): Double {
            val craft = CraftBlend(CraftMove.MARRIED, 8, 8, mask)
            val points = CraftCurves.bandCurves(deck, timing, craft, spans, drumLead = false)
                .getValue(Vc109LaneKind.LR4_HIGH_MID_GAIN)
            val lane = Vc109AutomationLane(
                Vc109LaneKind.LR4_HIGH_MID_GAIN, points.map { it.first }, points.map { it.second },
            )
            return at(lane, t)
        }
        val tradeGain = 10.0.pow(-3.0 / 20.0)
        val trading = TeaseMask(vocalTrading = true)
        // During A's solo phrase B (inactive) takes the -3 dB notch; A is untouched.
        assertEquals(tradeGain, highMid(trading, DeckTarget.IN, 4.0) / highMid(TeaseMask(), DeckTarget.IN, 4.0), .01)
        assertEquals(1.0, highMid(trading, DeckTarget.OUT, 4.0) / highMid(TeaseMask(), DeckTarget.OUT, 4.0), .01)
        // During B's solo carry phrase the notch swaps decks.
        assertEquals(tradeGain, highMid(trading, DeckTarget.OUT, 22.0) / highMid(TeaseMask(), DeckTarget.OUT, 22.0), .01)
        assertEquals(1.0, highMid(trading, DeckTarget.IN, 22.0) / highMid(TeaseMask(), DeckTarget.IN, 22.0), .01)
        // No single-singer span: no notch.
        assertEquals(1.0, highMid(trading, DeckTarget.IN, 10.0) / highMid(TeaseMask(), DeckTarget.IN, 10.0), .01)
        // Tier 2 unchanged: simultaneous singing still takes the full -9 dB dip on B in the tease.
        val submerged = TeaseMask(vocalClash = true)
        assertEquals(10.0.pow(-9.0 / 20.0), highMid(submerged, DeckTarget.IN, 10.0) / highMid(TeaseMask(), DeckTarget.IN, 10.0), .01)
    }
}
