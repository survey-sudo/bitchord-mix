package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The loudness step an arrival lands with is measured at freeze time and priced by the ranker. */
class ArrivalLiftTest {
    private fun track(id: String, shortTermLufs: Float? = null): TrackAnalysisV3 {
        val duration = 128_000L
        val beatMs = 60_000.0 / 120.0
        val beats = (0 until (duration / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL, bpm = 120.0,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((duration / 20).toInt()) { 0f },
            energyCurve = List(128) { .7f },
            shortTermLufsCurve = if (shortTermLufs != null) List(200) { shortTermLufs } else emptyList(),
            structure = SongStructureV3(
                sections = listOf(StructureSectionV3(0, duration, type = SectionType.INSTRUMENTAL, energy = .7f, loopable = true)),
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) },
            ),
            keyCamelot = "8A", keyConfidence = .9f,
        )
    }

    private fun pairRequest(out: TrackAnalysisV3 = track("lift-out"), incoming: TrackAnalysisV3 = track("lift-in")) =
        PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true)

    private val passed = AcousticVerificationReport(gates = emptyMap(), metrics = emptyMap(),
        source = AcousticProbeSource.ENVELOPE_SIMULATION, verdict = AcousticVerdict.PASSED)

    /** [base] re-dressed as [technique] with a clean verification, so only the lift (and strike source) differ. */
    private fun candidate(base: TransitionPlanV1, technique: DjTechnique, recipeId: String, lift: Double?,
        outStrikeSourceMs: Double? = null): TransitionPlanV1 {
        val facts: List<Pair<String, Double>> = listOfNotNull(
            lift?.let { MusicalEventAlignment.ARRIVAL_LIFT_DB to it },
            outStrikeSourceMs?.let { MusicalEventAlignment.OUT_SOURCE_MS to it },
        )
        return base.copy(recipeId = recipeId, tasteAdjustment = 0.0, acousticVerification = passed,
            choreography = assertNotNull(base.choreography).copy(technique = technique),
            recipeParams = (base.recipeParams - MusicalEventAlignment.ARRIVAL_LIFT_DB) + facts)
    }

    private fun scoreOf(request: PlannerRequest, plan: TransitionPlanV1): MaestroJointRanker.CandidateScore {
        val trace = PlanTrace()
        val rows = MaestroJointRanker.scored(request, listOf(plan), trace)
        assertEquals(1, rows.size, "${plan.choreography?.technique} was not admitted: ${trace.detail(request)}")
        return rows.single().second
    }

    private fun liftCost(score: MaestroJointRanker.CandidateScore) = -score.parts.getValue("liftCost")

    @Test
    fun freezeRecordsTheLoudnessStepBAddsOverALastBarWithItsTrimApplied() {
        val base = assertNotNull(PairPlanner.planPortfolio(pairRequest(), maxCandidates = 1).winner)
        val trimmed = base.copy(choreography = assertNotNull(base.choreography).copy(deckBAutoTrimDb = -3f))
        val mellow = track("lift-out", shortTermLufs = -20f)
        val loud = track("lift-in", shortTermLufs = -8f)

        val frozen = MusicalEventAlignment.freeze(trimmed, mellow, loud)
        // B at -8 LUFS trimmed by 3 dB over A at -20 LUFS: 9 dB.
        assertEquals(9.0, frozen.recipeParams.getValue(MusicalEventAlignment.ARRIVAL_LIFT_DB), 1e-9)
        assertNotNull(frozen.recipeParams[MusicalEventAlignment.OUT_SOURCE_MS])
        assertNotNull(frozen.recipeParams[MusicalEventAlignment.IN_SOURCE_MS])

        // A louder A is a negative lift: nothing to build.
        val reversed = MusicalEventAlignment.freeze(trimmed, loud, mellow)
        assertEquals(-20.0 - 3.0 + 8.0, reversed.recipeParams.getValue(MusicalEventAlignment.ARRIVAL_LIFT_DB), 1e-9)

        // Without loudness curves on both sides nothing is claimed, and the event identity is unchanged.
        for ((out, incoming) in listOf(track("flat") to loud, mellow to track("flat"))) {
            val unknown = MusicalEventAlignment.freeze(trimmed, out, incoming)
            assertNull(unknown.recipeParams[MusicalEventAlignment.ARRIVAL_LIFT_DB])
            assertNotNull(unknown.recipeParams[MusicalEventAlignment.OUT_SOURCE_MS])
        }
    }

    @Test
    fun anArrivalThatLandsFarAboveALastBarCostsFitAndALevelOneDoesNot() {
        val planned = pairRequest()
        val base = assertNotNull(PairPlanner.planPortfolio(planned, maxCandidates = 1).winner)
        // The re-dressed DROP_SWAP must land on a real B drop to be scored at all:
        // earn the base landing with a measured structure drop there (strength 1.0,
        // so the payoff factor is exactly 1 and totals stay unscaled).
        val landing = with(MaestroJointRanker) { base.incomingStrikeMs() }.roundToLong()
        val request = planned.copy(inTrack = planned.inTrack.copy(
            structure = planned.inTrack.structure.copy(drops = listOf(DropEventV3(landing)))))
        val dropSwap = DjTechnique.DROP_SWAP
        val id = dropSwap.trueDjRecipeId
        val loud = scoreOf(request, candidate(base, dropSwap, id, 12.0))
        val level = scoreOf(request, candidate(base, dropSwap, id, 2.0))
        val absent = scoreOf(request, candidate(base, dropSwap, id, null))

        assertTrue(loud.total < level.total, "loud ${loud.total} vs level ${level.total}")
        assertTrue(loud.fit < level.fit)
        // Everything else about the two candidates is identical: only the priced lift differs.
        assertEquals(liftCost(loud), level.fit - loud.fit, 1e-9)
        assertTrue(liftCost(loud) > 0.0)
        assertEquals(0.0, liftCost(level), 1e-12)
        assertEquals(level.fit, absent.fit, 1e-12)
        assertEquals(0.0, liftCost(absent), 1e-12)

        // The cost is bounded: the move stays rankable however large the step.
        assertTrue(liftCost(scoreOf(request, candidate(base, dropSwap, id, 60.0))) <= .20 + 1e-12)

        // The energy dial changes the weight, never legality: a bolder setting tolerates more lift.
        val calm = liftCost(scoreOf(request.copy(mixEnergy = 0), candidate(base, dropSwap, id, 12.0)))
        val bold = liftCost(scoreOf(request.copy(mixEnergy = 100), candidate(base, dropSwap, id, 12.0)))
        assertTrue(bold in 1e-9..<calm, "bold $bold vs calm $calm")
    }

    @Test
    fun theLiftOnlyPricesArrivalMovesNotTheRestOfThePortfolio() {
        val request = pairRequest()
        val base = assertNotNull(PairPlanner.planPortfolio(request, maxCandidates = 1).winner)
        val loudRide = scoreOf(request, candidate(base, DjTechnique.LOOP_EXTEND_RIDE, "C5", 12.0))
        val levelRide = scoreOf(request, candidate(base, DjTechnique.LOOP_EXTEND_RIDE, "C5", 2.0))
        assertEquals(0.0, liftCost(loudRide), 1e-12)
        assertEquals(levelRide.fit, loudRide.fit, 1e-12)
    }
}
