package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.TeaseMask
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.TeaseMaskResolver
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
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
        params: Map<String, Double> = emptyMap(),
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
            overlapDurationMs = (teaseMs + carryMs).roundToLong(),
            barDurationMs = barMs.roundToLong(),
            recipeId = "S2", recipeName = "Phrase Blend",
            recipeParams = mapOf("clubEngine" to 1.0) + params,
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true, craft = craft),
        )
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
    }
}
