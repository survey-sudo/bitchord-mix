package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.HookLoop
import com.music.bitchord.djmix.core.contracts.PayoffBar
import com.music.bitchord.djmix.core.contracts.PayoffKind
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.recipes.CanonicalFixture
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** B teased under A, landing on its phrase, A carried under B: placed in time, on both songs' beats. */
class MarriedBlendTest {
    @Test fun eightPlusEightLandsBothDownbeatsAtEveryTempoGap() {
        for ((outBpm, inBpm) in listOf(100.0 to 100.0, 100.0 to 110.0, 100.0 to 125.0)) {
            val out = track("a", outBpm)
            val incoming = track("b", inBpm)
            val plans = married(out, incoming)
            assertTrue(plans.isNotEmpty(), "$outBpm → $inBpm: no married plan")
            for (plan in plans) {
                val craft = assertNotNull(plan.choreography?.craft)
                assertEquals(CraftMove.MARRIED, craft.move)
                assertEquals(8 to 8, craft.teaseBars to craft.carryBars, plan.planId)
                val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
                val a = plan.outgoingAt(strike)
                val b = plan.incomingAt(strike)
                assertTrue(out.downbeatsMs.minOf { abs(it - a) } <= 5, "$outBpm → $inBpm: A off its downbeat")
                assertTrue(incoming.downbeatsMs.minOf { abs(it - b) } <= 5, "$outBpm → $inBpm: B off its downbeat")
                // Both land on a four-bar phrase start of their own song.
                assertEquals(0, out.downbeatsMs.indexOfFirst { abs(it - a) <= 5 } % 4)
                assertEquals(0, incoming.downbeatsMs.indexOfFirst { abs(it - b) <= 5 } % 4)
                // Sixteen A bars from the start to the end of the blend, the landing after eight of them.
                val end = plan.outgoingAt(plan.overlapDurationMs.toDouble())
                assertEquals(16 * 240_000.0 / outBpm, (end - plan.frozenExitMs).toDouble(), 6.0)
                assertEquals(8 * 240_000.0 / outBpm, (a - plan.frozenExitMs).toDouble(), 6.0)
                // B starts with A (no solo lead), at A's speed, and ends at its own.
                assertEquals(0.0, plan.recipeParams.getValue("incomingHoldSec"))
                assertEquals(16.0, plan.recipeParams.getValue("overlapBars"))
                assertTrue(plan.choreography?.longSweep == false && plan.choreography?.beatMatched == true)
                assertTrue(plan.choreography?.outgoingLoopStartSec == null && plan.choreography?.incomingLoopStartSec == null)
            }
        }
    }

    @Test fun theMarriedPlanCompilesWhereTheLongSweepDoes() {
        val plan = married(track("a", 100.0), track("b", 110.0)).first()
        val move = assertNotNull(plan.choreography)
        val curves = ClubEngineCurves(plan, move)
        assertEquals(0.0, curves.hold)
        assertTrue(curves.strike > 0.0 && curves.strike < curves.release)
        assertNotNull(curves.compiledLanes())
        val fixture = CanonicalFixture()
        val recipe = assertNotNull(RecipeRegistry.builtIn("S2"))
        val base = fixture.plan(recipe, DjLevel.CLUB)
        val compiled = base.copy(recipeParams = base.recipeParams + ("clubEngine" to 1.0), choreography = Vc108Choreography(
            DjTechnique.PHRASE_BLEND, beatMatched = true, craft = move.craft))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(compiled, fixture.geometry, fixture.sr)
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, compiled, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry)))
    }

    @Test fun aShortRunwayGivesEightPlusFourThenFourPlusFourAndNeverALoop() {
        val incoming = track("b", 100.0)
        val seen = mutableSetOf<Pair<Int, Int>>()
        // A song that ends earlier and earlier leaves less and less after the landing.
        for (endMs in 214_000L downTo 150_000L step 2_000L) {
            val out = track("a", 100.0).copy(audibleEndMs = endMs)
            for (plan in married(out, incoming)) {
                val craft = assertNotNull(plan.choreography?.craft)
                seen += craft.teaseBars to craft.carryBars
                assertTrue(plan.choreography?.outgoingLoopStartSec == null, plan.planId)
                assertTrue(plan.frozenExitMs + plan.overlapDurationMs <= TrackSignalOps.safeOutEndMs(out), plan.planId)
            }
        }
        assertTrue(8 to 8 in seen && (8 to 4 in seen || 4 to 4 in seen), "$seen")
    }

    /**
     * Wide-tier second pass geometry (164.04 -> 130.03 BPM): grids on one steady line with
     * isolated stray beats (+55 ms on ~2% of beats, spaced so every 16-bar window holds one).
     * Strict evidence yields no
     * MARRIED candidate at all (peak stray veto), so a sub-two-bar unearned winner may be
     * stood in for by a relaxed-evidence MARRIED — and only then.
     */
    @Test fun relaxedStandInFiresOnlyForUnearnedShortWideSwap() {
        fun strayed(id: String, bpm: Double): TrackAnalysisV3 {
            val t = track(id, bpm)
            val beats = t.beatsMs.mapIndexed { i, ms -> if (i % 41 == 3) ms + 55 else ms }
            return t.copy(beatsMs = beats)
        }
        val request = PlannerRequest(1, strayed("a", 164.04), strayed("b", 130.03),
            djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val strict = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        assertTrue(strict.none { it.choreography?.craft?.move == CraftMove.MARRIED },
            "strict evidence must yield no MARRIED on this geometry")
        val winner = shortWinner()
        val standIn = PairPlanner.relaxedMarriedStandIn(request, BuiltInRecipeCatalog.entries,
            strict, winner, mapOf("bothAudibleBars" to 0.41))
        assertTrue(!standIn.isNullOrEmpty(), "relaxed stand-in must fire for the unearned short wide swap")
        assertTrue(standIn!!.all {
            val craft = assertNotNull(it.choreography?.craft)
            craft.move == CraftMove.MARRIED && craft.teaseBars == 8 && craft.carryBars == 8
        })

        // Never displaces a blend heard together for two or more bars.
        assertEquals(null, PairPlanner.relaxedMarriedStandIn(request, BuiltInRecipeCatalog.entries,
            strict, winner, mapOf("bothAudibleBars" to 3.0)))
        // Never displaces an earned short move (measured natural fade here).
        val faded = winner.copy(recipeParams = winner.recipeParams + ("naturalFadeOut" to 1.0))
        assertEquals(null, PairPlanner.relaxedMarriedStandIn(request, BuiltInRecipeCatalog.entries,
            strict, faded, mapOf("bothAudibleBars" to 0.41)))
        // Never fires when strict evidence already generated a MARRIED candidate.
        val tightRequest = PlannerRequest(1, track("a", 100.0), track("b", 110.0),
            djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val withMarried = ClubEnginePlanner.generateCandidates(tightRequest, BuiltInRecipeCatalog.entries).candidates
        assertTrue(withMarried.any { it.choreography?.craft?.move == CraftMove.MARRIED })
        assertEquals(null, PairPlanner.relaxedMarriedStandIn(
            // Wide request, but the strict pool already carries a MARRIED candidate.
            request, BuiltInRecipeCatalog.entries, withMarried, winner, mapOf("bothAudibleBars" to 0.41)))
    }

    /** M6, love nwantiti > Mamma Mia (93 > 107 BPM): off-beats heard as extra beats in A's break cost the pair its blend. */
    @Test fun doubledBeatsDoNotCostAMarriedBlend() {
        val out = track("a", 93.0)
        val from = out.beatsMs.size * 3 / 4
        val doubled = out.copy(beatsMs = out.beatsMs.flatMapIndexed { i, ms ->
            if (i in from..from + 10 && i < out.beatsMs.lastIndex) listOf(ms, (ms + out.beatsMs[i + 1]) / 2) else listOf(ms)
        })
        fun married(a: TrackAnalysisV3) = ClubEnginePlanner.generateCandidates(PlannerRequest(1, a, track("b", 107.0),
            djLevel = DjLevel.CLUB, positionMs = 20_000), BuiltInRecipeCatalog.entries).candidates
            .filter { it.choreography?.craft?.move == CraftMove.MARRIED }.map { it.frozenExitMs to it.frozenEntryMs }
        assertTrue(married(out).isNotEmpty())
        assertEquals(married(out), married(doubled))
    }

    /**
     * Same steady line, but strays in runs of five beats (about a bar) every 32 beats:
     * percentile evidence alone passes, yet the relaxed evidence must still refuse —
     * the kicks would drift apart for a bar at a time.
     */
    @Test fun relaxedStandInRefusesConsecutiveStrayRuns() {
        fun runStrayed(id: String, bpm: Double): TrackAnalysisV3 {
            val t = track(id, bpm)
            val beats = t.beatsMs.mapIndexed { i, ms -> if (i % 32 in 10..14) ms + 55 else ms }
            return t.copy(beatsMs = beats)
        }
        val request = PlannerRequest(1, runStrayed("a", 164.04), runStrayed("b", 130.03),
            djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val strict = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        assertEquals(null, PairPlanner.relaxedMarriedStandIn(request, BuiltInRecipeCatalog.entries,
            strict, shortWinner(), mapOf("bothAudibleBars" to 0.41)))
    }

    /** M6, the same pair: in A's break the grid was filled with beats sliding off the line and back; the song never slowed. */
    @Test fun aBreakTheDetectorLostDoesNotCostTheStandIn() {
        val a = track("a", 93.0)
        val from = a.beatsMs.size * 3 / 4
        val slide = listOf(8, 15, 22, 28, 27, 40, 53, 45, 23)
        val lost = a.copy(beatsMs = a.beatsMs.mapIndexed { i, ms -> ms - (slide.getOrNull(i - from) ?: 0) })
        val line = SongPulse(lost.beatsMs, 93.0).throughBreaks()
        assertEquals(a.beatsMs.size, line.size)
        // A beat within 10 ms still counts as found and is kept; the slide past it is replaced.
        assertTrue(line.zip(a.beatsMs).all { (x, y) -> kotlin.math.abs(x - y) <= 10 })
        // Coming back off the line is a real change and stays as found.
        val moved = a.beatsMs.mapIndexed { i, ms -> if (i >= a.beatsMs.size - 20) ms + 200 else ms }
        assertEquals(moved, SongPulse(moved, 93.0).throughBreaks())
        val request = PlannerRequest(1, lost, track("b", 107.0), djLevel = DjLevel.CLUB, positionMs = 20_000)
        assertTrue(ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries, relaxedMarried = true)
            .candidates.any { it.choreography?.craft?.move == CraftMove.MARRIED })
    }

    private fun shortWinner(): TransitionPlanV1 = TransitionPlanV1(
        planId = "short-swap", generation = 1, outTrackId = "a", inTrackId = "b",
        djLevel = DjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 170_000, frozenEntryMs = 25_000, swapDownbeatMs = 176_000,
        overlapDurationMs = 6_000, barDurationMs = 1_463, recipeId = "S2", recipeName = "swap",
        choreography = Vc108Choreography(DjTechnique.MUFFLE_FILTER_OPEN),
    )

    @Test fun wideGapsOnlyGetTheLongestBlend() {
        assertEquals(listOf(8 to 8), MarriedTiming.lengths(.25))
        assertEquals(listOf(8 to 8, 8 to 4), MarriedTiming.lengths(.12))
        assertEquals(listOf(8 to 8, 8 to 4, 4 to 4), MarriedTiming.lengths(.03))
        assertEquals(null, MarriedTiming.of(100.0, 140.0, 8, 8))
        assertEquals(null, MarriedTiming.of(100.0, 125.0, 4, 4))
    }

    @Test fun landingsFollowThePhraseGridOfTheSong() {
        val craft = craft(bars = 90, phraseOffset = 2)
        val withCraft = track("b", 100.0).copy(craft = craft)
        val landings = CraftAnchors.incoming(withCraft, 8)
        assertTrue(landings.isNotEmpty())
        assertTrue(landings.all { (it.bar - 2) % 4 == 0 && it.bar in 8..36 && it.startMs == craft.barStartMs[it.bar] })
        // Eight-bar starts rank above the other phrase starts, a payoff above both.
        assertTrue(craft.isEightBarStart(landings.first().bar))
        val payoff = craft.copy(payoff = craft.payoff.mapIndexed { i, _ -> if (i == 22) .8f else 0f })
        assertEquals(22, CraftAnchors.incoming(withCraft.copy(craft = payoff), 8).first().bar)
    }

    @Test fun sparsePocketTextureCannotCarryTheLanding() {
        val dense = track("b", 100.0).copy(craft = craft(bars = 90, phraseOffset = 2))
        assertTrue(CraftAnchors.incoming(dense, 8).isNotEmpty())
        // Identical loud, steady per-bar levels, but the mid-band sits in a breath pocket most of
        // the time: sparse staccato hits average loud per bar yet leave gaps the moment A leaves.
        val barMs = 2_400L
        val pockets = (0L until 90 * barMs step 300L).map { TimeRangeMs(it, it + 220) }
        assertTrue(CraftAnchors.incoming(dense.copy(breathPocketsMs = pockets), 8).isEmpty())
        // Pocket time around one phrase closes only the landings whose carry bars it fills.
        val local = dense.copy(breathPocketsMs = pockets.filter { it.startMs in 18 * barMs until 26 * barMs })
        val bars = CraftAnchors.incoming(local, 8).map { it.bar }
        assertTrue(18 !in bars && 14 in bars && 22 in bars, "$bars")
    }

    @Test fun takeOffNeedsALoudSteadyAAndRoomToCarry() {
        val craft = craft(bars = 90, phraseOffset = 0)
        val a = track("a", 100.0).copy(craft = craft)
        val all = CraftAnchors.outgoing(a, 8, 8, activeEndMs = Long.MAX_VALUE)
        assertTrue(all.isNotEmpty() && all.all { it.bar - 8 >= .55 * 90 && it.bar % 4 == 0 && it.bar + 8 < 90 })
        // A fading away over its last bars is no place to take off from.
        val fading = craft.copy(rmsDb = craft.rmsDb.mapIndexed { i, db -> if (i >= 60) db - 3f * (i - 59) else db })
        assertTrue(CraftAnchors.outgoing(a.copy(craft = fading), 8, 8, Long.MAX_VALUE).none { it.bar >= 64 })
        // A bar that ends before the carry can play out is not offered.
        assertTrue(CraftAnchors.outgoing(a, 8, 8, activeEndMs = craft.barStartMs[70]).all { it.bar + 8 <= 70 })
    }

    @Test fun anOldRowWithoutCraftPlansFromItsPhrasesAndDownbeats() {
        val old = track("b", 120.0)
        assertEquals(null, old.craft)
        val landings = CraftAnchors.incoming(old, 8)
        assertTrue(landings.isNotEmpty() && landings.all { old.downbeatsMs.indexOf(it.startMs) % 4 == 0 })
        // The analysed eight-bar phrases lead.
        assertTrue(old.structure.phrases.any { abs(it.timeMs - landings.first().startMs) <= 5 })
        assertTrue(CraftAnchors.outgoing(old, 8, 8, TrackSignalOps.safeOutEndMs(old)).isNotEmpty())
    }

    @Test fun hookCyclesUseTheSharedClockAndNeedAClosedPhraseAndBuild() {
        val hook = HookLoop(76, 2, 182400, 187200, .9f, .95f, .8f, .5f)
        val bars = craft(90, 0).copy(percussive = .8f)
        val drop = PayoffBar(16, 38400, PayoffKind.DROP, .85f, 8f, .8f)
        val out = track("a", 100.0).copy(craft = bars.copy(loops = listOf(hook)))
        val incoming = track("b", 100.0).copy(craft = bars.copy(payoffs = listOf(drop)))
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.FESTIVAL, positionMs = 20000)
        val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        val plan = candidates.first { it.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP }
        val clock = assertNotNull(BlendTempoClock.from(plan))
        // Eight loop bars plus the four-bar muffled pre-roll: twelve bars of source advance.
        assertEquals(6.0, clock.advance(DeckTarget.OUT, clock.releaseSeconds) / 4.8, .00001)
        assertEquals(drop.timeMs, plan.incomingAt((plan.swapDownbeatMs - plan.frozenExitMs).toDouble()))
        assertTrue(candidates.any { it.choreography?.craft?.move == CraftMove.MARRIED })
        // Verified rising build: the hook plan carries the riser-chop schedule (2-bar loop,
        // 0.6 s beats: first repeat four beats, repeats covering thirty-one of thirty-two).
        val lens = assertNotNull(plan.choreography?.loopRepeatLensSec, "riser chop stamped: ${plan.choreography}")
        assertEquals(18, lens.size)
        assertEquals(2.4, lens.first(), 1e-9)
        assertEquals(31 * .6, lens.sum(), 1e-9)
        assertTrue(CraftPlanner.hooks(out.copy(craft = bars.copy(loops = listOf(hook.copy(vocalClosure = 0f)))),
            CraftMove.HOOK_BUILD_DROP).isEmpty())
        assertTrue(!CraftPlanner.landing(incoming.copy(craft = bars.copy(payoffs = listOf(drop.copy(buildTension = 0f)))),
            CraftAnchors.Anchor(16, 38400, 1.0), CraftMove.HOOK_BUILD_DROP))
        assertTrue(!CraftPlanner.spaced(request.copy(recentRecipeIds = listOf("HOOK_BUILD_DROP"))))
    }

    @Test fun riserChopScheduleShortensOverTheBuildAndLeavesTheLastBeatOpen() {
        assertEquals(
            listOf(4.0, 4.0, 4.0, 4.0, 2.0, 2.0, 2.0, 2.0, 1.0, 1.0, 1.0, 1.0, .5, .5, .5, .5, .5, .5),
            MarriedTiming.riserChopLensBeats(32))
        assertEquals(31.0, MarriedTiming.riserChopLensBeats(32).sum())
        assertEquals(listOf(4.0, 4.0, 2.0, 2.0, 1.0, 1.0, .5, .5), MarriedTiming.riserChopLensBeats(16))
        assertTrue(MarriedTiming.riserChopLensBeats(4).isEmpty())
        // Rhythm mapping: every repeat restarts at the loop attack; past the scheduled
        // repeats the source continues naturally through the open final beat.
        val plan = TransitionPlanV1(
            planId = "chop", generation = 1, outTrackId = "a", inTrackId = "b",
            djLevel = DjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 10_000, frozenEntryMs = 0, swapDownbeatMs = 18_000,
            overlapDurationMs = 8_000, barDurationMs = 2_000, recipeId = "S2", recipeName = "Hook",
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true,
                outgoingLoopStartSec = 10.0, outgoingLoopEndSec = 12.0,
                outgoingLoopStartMixSec = 0.0, outgoingLoopReleaseMixSec = 8.0,
                loopRepeatLensSec = listOf(.5, .5, .25)),
        )
        assertEquals(10_000L, plan.outgoingRhythmAt(0.0))
        assertEquals(10_250L, plan.outgoingRhythmAt(250.0))
        assertEquals(10_000L, plan.outgoingRhythmAt(500.0), "second repeat restarts at the attack")
        assertEquals(10_100L, plan.outgoingRhythmAt(600.0))
        assertEquals(10_000L, plan.outgoingRhythmAt(1_000.0), "third repeat restarts at the attack")
        assertEquals(10_200L, plan.outgoingRhythmAt(1_200.0))
        assertEquals(10_450L, plan.outgoingRhythmAt(1_450.0), "open beat continues from the last repeat's end")
    }

    @Test fun vocalMaskedPhraseLoopCarryIsGeneratedButCrossingFiltersIsNot() {
        // A loops its late hook (vocal .8 there); B is instrumental through the run-up and
        // sings the chorus landing and carry (vocal .8 from bar 8). Both decks sing through
        // the carry, so Tier 2 resolves vocalClash on every loop plan: PHRASE_LOOP_CARRY
        // must still be generated (its curves dip the secondary vocal), while
        // CROSSING_FILTERS_8 (spec gate bothVocalSec <= 0.8s) stays excluded.
        val hook = HookLoop(76, 2, 182400, 187200, .9f, .95f, .8f, .5f)
        val barsA = craft(90, 0).copy(percussive = .8f,
            vocal = List(90) { if (it >= 64) .8f else 0f },
            loops = listOf(hook))
        val chorus = PayoffBar(8, 19200, PayoffKind.CHORUS_PAYOFF, .9f, 0f, 0f)
        val barsB = craft(90, 0).copy(percussive = .8f,
            vocal = List(90) { if (it >= 8) .8f else 0f },
            payoffs = listOf(chorus))
        val out = track("a", 100.0).copy(craft = barsA,
            vocalPresence50fps = List(11_000) { i -> if (i * 20L >= 153_600L) .8f else 0f })
        val incoming = track("b", 100.0).copy(craft = barsB,
            vocalPresence50fps = List(11_000) { i -> if (i * 20L >= 19_200L) .8f else 0f })
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        val carry = candidates.filter { it.choreography?.craft?.move == CraftMove.PHRASE_LOOP_CARRY }
        assertTrue(carry.isNotEmpty(), "vocal-masked PHRASE_LOOP_CARRY must be generated: " +
            candidates.mapNotNull { it.choreography?.craft?.move }.distinct())
        assertTrue(carry.all { assertNotNull(it.choreography?.craft).mask.vocalClash }, "carry rides the vocal mask")
        // The looped outgoing voice is present during the tease: spans must show OUT as the
        // sole singer there (and therefore both-singing, dip-eligible, during the carry).
        val spans = assertNotNull(carry.first().choreography).vocalForeground
        assertTrue(spans.any { it.deck == DeckTarget.OUT && it.startMs == 0L }, "looped OUT voice spans the tease: $spans")
        assertTrue(candidates.none { it.choreography?.craft?.move == CraftMove.CROSSING_FILTERS },
            "CROSSING_FILTERS_8 keeps its bothVocalSec gate")
    }

    private fun married(out: TrackAnalysisV3, incoming: TrackAnalysisV3): List<TransitionPlanV1> {
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000)
        return ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .filter { it.choreography?.craft?.move == CraftMove.MARRIED }
    }

    private fun craft(bars: Int, phraseOffset: Int): CraftFeaturesV1 {
        val barMs = 2_400L
        return CraftFeaturesV1(
            barStartMs = List(bars) { it * barMs }, endMs = bars * barMs, phraseOffset = phraseOffset,
            phraseOffset8 = phraseOffset, phraseConfidence = 1f,
            subDb = List(bars) { -20f }, lowMidDb = List(bars) { -22f }, midDb = List(bars) { -24f }, highDb = List(bars) { -30f },
            rmsDb = List(bars) { -14f }, onsetRate = List(bars) { 4f }, vocal = List(bars) { 0f }, payoff = List(bars) { 0f },
            coreRmsDb = -14f)
    }

    private fun track(id: String, bpm: Double): TrackAnalysisV3 {
        val duration = 220_000L
        val beatMs = 60_000.0 / bpm
        val beats = (0 until (duration / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((duration / 20).toInt()) { 0f },
            energyCurve = List(128) { .7f },
            structure = SongStructureV3(
                sections = listOf(StructureSectionV3(0, duration, type = SectionType.INSTRUMENTAL, energy = .7f, loopable = true)),
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) },
            ),
            keyCamelot = "8A", keyConfidence = .9f,
        )
    }
}
