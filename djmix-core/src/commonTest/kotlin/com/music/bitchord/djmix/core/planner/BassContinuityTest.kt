package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.CraftCurves
import com.music.bitchord.djmix.core.recipes.CraftTiming
import kotlin.test.*

class BassContinuityTest {
    private fun track(id: String, sub: (Int) -> Float) = TrackAnalysisV3(
        trackId = id, durationMs = 180_000, analysisLevel = AnalysisLevel.FULL, bpm = 120.0,
        gridConfidence = .99f, beatsMs = (0L..180_000L step 500).toList(),
        downbeatsMs = (0L..180_000L step 2_000).toList(), energyCurve = List(180) { .8f },
        shortTermLufsCurve = List(178) { -14f }, perBeatSubBassRmsDb = List(361) { sub(it) })

    private fun plan(technique: DjTechnique = DjTechnique.LR4_BASS_SWAP) = TransitionPlanV1(
        planId = "continuity", generation = 4, outTrackId = "a", inTrackId = "b", djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 120_000, frozenEntryMs = 0,
        swapDownbeatMs = 132_000, overlapDurationMs = 20_000, barDurationMs = 2_000,
        recipeId = "S2", recipeName = "Continuity", recipeParams = mapOf("clubEngine" to 1.0),
        choreography = Vc108Choreography(technique, beatMatched = true))

    private fun request(out: TrackAnalysisV3, inn: TrackAnalysisV3) =
        PlannerRequest(4, out, inn, djLevel = DjLevel.CLUB, positionMs = 0)

    private fun withEdge(technique: DjTechnique, edgeMs: Long) = plan(technique).copy(
        choreography = Vc108Choreography(technique, beatMatched = true, bassSwap = true,
            bassEdges = listOf(LinkedBassEdge(edgeMs, DeckTarget.IN))))

    // Non-craft shapes keep their authored skirt exactly, even with both decks audible.
    @Test fun nonCraftShapesGetNoSkirtStampsWhenBothDecksAudible() {
        val req = request(track("a") { -18f }, track("b") { -18f })
        assertEquals(false to false,
            BassContinuity.skirtStamps(req, plan(DjTechnique.PHRASE_BLEND), 12.0))
        assertEquals(false to false,
            BassContinuity.skirtStamps(req, plan(DjTechnique.INSTRUMENTAL_BED), 12.0))
    }

    // A scoped technique whose low lane does not hand over at the centre gets no stamps.
    @Test fun scopedShapeWithoutHandoffLaneGetsNoSkirtStamps() {
        val req = request(track("a") { -18f }, track("b") { -18f })
        assertEquals(false to false,
            BassContinuity.skirtStamps(req, withEdge(DjTechnique.LR4_BASS_SWAP, 19_000), 6.0))
    }

    @Test fun scopedLr4WithHandoffAtCentreStampsBothDecks() {
        val req = request(track("a") { -18f }, track("b") { -18f })
        assertEquals(true to true,
            BassContinuity.skirtStamps(req, withEdge(DjTechnique.LR4_BASS_SWAP, 12_000), 12.0))
    }

    // Skirt decisions read the stamped plan's lanes, not the pre-stamp plan's.
    @Test fun skirtStampsEvaluateTheStampedPlanNotThePreStampPlan() {
        val req = request(track("a") { -18f }, track("b") { -18f })
        val unstamped = withEdge(DjTechnique.LR4_BASS_SWAP, 12_000)
        assertEquals(false to false, BassContinuity.skirtStamps(req, unstamped, 6.0))
        val stamped = withEdge(DjTechnique.LR4_BASS_SWAP, 6_000).copy(
            recipeParams = plan().recipeParams + ("bassExchangeSec" to 6.0))
        assertEquals(true to true, BassContinuity.skirtStamps(req, stamped, 6.0))
    }

    // The OUT SPLIT_MID sweep (420 Hz and rising) attenuates sub by ~28 dB before the
    // incoming low lane opens, so a steady-source SPLIT cue spans far wider than a bed cue
    // with the same sources and exchange edge.
    @Test fun predictedSpanIncludesSplitSweepThinning() {
        val req = request(track("a") { -18f }, track("b") { -18f })
        val split = BassContinuity.predictedSubSpanDb(req, withEdge(DjTechnique.SPLIT_MID_SWEEP, 12_000))
        val bed = BassContinuity.predictedSubSpanDb(req, withEdge(DjTechnique.INSTRUMENTAL_BED, 12_000))
        assertNotNull(split)
        assertNotNull(bed)
        assertTrue(split > 20.0, "split span=$split (sweep thinning missing?)")
        assertTrue(split > bed + 20.0, "split=$split bed=$bed")
    }

    // A stamped exchange below the incoming hold (or non-finite / past release) is
    // rejected in favour of the strike; a centre at/after the hold is honoured.
    @Test fun bassExchangeSecFallsBackToStrikeOutsideHeldWindow() {
        val base = plan(DjTechnique.LR4_BASS_SWAP).copy(
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 3.0),
            choreography = Vc108Choreography(DjTechnique.LR4_BASS_SWAP, approachSeconds = 2.0,
                beatMatched = true))
        val move = requireNotNull(base.choreography)
        fun curves(sec: Double) = ClubEngineCurves(
            base.copy(recipeParams = base.recipeParams + ("bassExchangeSec" to sec)), move)
        val strike = curves(6.0).strike
        assertEquals(12.0, strike)
        assertEquals(6.0, curves(6.0).bassExchangeSec)
        assertEquals(strike, curves(2.5).bassExchangeSec) // after approach, before hold
        assertEquals(strike, curves(1.0).bassExchangeSec)
        assertEquals(strike, curves(Double.NaN).bassExchangeSec)
        assertEquals(strike, curves(25.0).bassExchangeSec) // past the 20 s release
    }

    // With 11 samples and only 5 known (over half unknown), the odd-count rule is null.
    @Test fun predictedSpanIsNullWhenUnknownSamplesExceedHalfOnOddCount() {
        val outShort = track("a") { -18f }.copy(perBeatSubBassRmsDb = List(241) { -18f })
        val innEmpty = track("b") { -18f }.copy(perBeatSubBassRmsDb = emptyList())
        val short = plan(DjTechnique.LR4_BASS_SWAP).copy(overlapDurationMs = 1_000)
        assertNull(BassContinuity.predictedSubSpanDb(request(outShort, innEmpty), short))
    }

    // A corrupt 24 h overlap widens the step under the sample cap instead of looping
    // over ~864k samples. Steady sources (clamped at the track ends) still span ~0 under
    // the widened step, and evidence-free sources stay unknown (null).
    @Test fun predictedSpanStaysBoundedOnCorruptHugeOverlap() {
        val huge = plan(DjTechnique.LR4_BASS_SWAP).copy(overlapDurationMs = 86_400_000)
        val steady = BassContinuity.predictedSubSpanDb(
            request(track("a") { -18f }, track("b") { -18f }), huge)
        assertNotNull(steady)
        assertTrue(steady < 6.0, "steady huge span=$steady")
        val empty = request(
            track("a") { -18f }.copy(perBeatSubBassRmsDb = emptyList()),
            track("b") { -18f }.copy(perBeatSubBassRmsDb = emptyList()))
        assertNull(BassContinuity.predictedSubSpanDb(empty, huge))
    }

    // Strike at mix 12 s. Outgoing source beat = 240 + 2*t(s); incoming source beat = 2*t(s).
    @Test fun noEarlyCentreWhenIncomingHasNoKickBeforeStrike() {
        val out = track("a") { -18f }
        val inn = track("b") { if (it < 24) -40f else -18f }
        val centre = BassContinuity.chooseExchangeCentreSec(request(out, inn), plan(), 12.0)
        assertNull(centre)
    }

    @Test fun earlyCentreWhenOutgoingPocketMeetsMaterialIncoming() {
        val out = track("a") { if (it < 256) -18f else -34f }
        val inn = track("b") { -16f }
        val centre = BassContinuity.chooseExchangeCentreSec(request(out, inn), plan(), 12.0)
        assertNotNull(centre)
        assertTrue(centre < 10.0, "centre=$centre")
    }

    @Test fun splitSweepThinningBlocksIncomingSkirtStamp() {
        val out = track("a") { -18f }
        val inn = track("b") { -18f }
        val stamps = BassContinuity.skirtStamps(
            request(out, inn), plan(DjTechnique.SPLIT_MID_SWEEP), 6.0)
        assertFalse(stamps.second)
    }

    // INSTRUMENTAL_BED keeps ownership intact until the strike (no HPF thinning, no breath
    // gap), so only source pockets move the predicted span.
    @Test fun predictedSpanSeparatesSteadyAndPocketCues() {
        val steadyOut = track("a") { -18f }
        val steadyIn = track("b") { -18f }
        val bed = plan(DjTechnique.INSTRUMENTAL_BED)
        val steady = BassContinuity.predictedSubSpanDb(request(steadyOut, steadyIn), bed)
        assertNotNull(steady)
        assertTrue(steady < 6.0, "steady span=$steady")
        val pocketOut = track("a") { if (it < 256) -18f else -34f }
        val pocket = BassContinuity.predictedSubSpanDb(request(pocketOut, steadyIn), bed)
        assertNotNull(pocket)
        assertTrue(pocket > 10.0, "pocket span=$pocket")
    }

    // The rendered craft low lane (bandCurves, the rack-lane source) must honour the
    // stamped exchange centre, not only ClubEngineCurves.low's early return.
    @Test fun bandCurvesLowLaneHonoursExchangeCentre() {
        val timing = CraftTiming(strike = 12.0, release = 20.0, beat = 0.5, bar = 2.0)
        val craft = CraftBlend(CraftMove.MARRIED, 8, 8)
        val struck = CraftCurves.bandCurves(DeckTarget.IN, timing, craft, emptyList(), false)
        val early = CraftCurves.bandCurves(DeckTarget.IN, timing, craft, emptyList(), false, exchangeSec = 6.0)
        val struckTimes = struck.getValue(Vc109LaneKind.LR4_LOW_GAIN).map { it.first }
        val earlyTimes = early.getValue(Vc109LaneKind.LR4_LOW_GAIN).map { it.first }
        assertTrue(6.0 in earlyTimes, "early low knots=$earlyTimes")
        assertFalse(6.0 in struckTimes, "struck low knots=$struckTimes")
        assertTrue(12.0 in struckTimes, "struck low knots=$struckTimes")
    }
}
