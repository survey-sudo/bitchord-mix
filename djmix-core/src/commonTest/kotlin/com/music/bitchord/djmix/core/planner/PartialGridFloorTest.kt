package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.*

/** M6 luther -> 150.34 BPM: a good head grid is usable even without late measured phrases. */
class PartialGridFloorTest {
    private fun outgoing() = TrackAnalysisV3(
        trackId = "luther-head", durationMs = 177_598, analysisLevel = AnalysisLevel.HEAD_TAIL,
        bpm = 69.36416184971083, gridConfidence = .94592583f,
        beatsMs = List(27) { (440 + it * 60_000.0 / 69.36416184971083).roundToLong() },
        downbeatsMs = List(7) { (440 + it * 240_000.0 / 69.36416184971083).roundToLong() },
        structure = SongStructureV3(sections = listOf(
            StructureSectionV3(0, 8_000, type = SectionType.INTRO),
            StructureSectionV3(8_000, 24_000, type = SectionType.VERSE),
            StructureSectionV3(153_000, 177_598, type = SectionType.OUTRO),
        )),
    )

    private fun incoming() = TrackAnalysisV3(
        trackId = "incoming-150", durationMs = 152_683, analysisLevel = AnalysisLevel.FULL,
        bpm = 150.34090909090847, gridConfidence = .9336314f,
        beatsMs = List(338) { (9_400 + it * 60_000.0 / 150.34090909090847).roundToLong() },
        downbeatsMs = List(85) { (9_400 + it * 240_000.0 / 150.34090909090847).roundToLong() },
        silentIntroEndMs = 9_400,
        structure = SongStructureV3(
            sections = List(24) { i -> StructureSectionV3(i * 6_000L, minOf(152_683, (i + 1) * 6_000L),
                type = if (i < 3) SectionType.INTRO else SectionType.VERSE) },
            phrases = List(30) { PhraseBoundaryV3((9_400 + it * 2 * 240_000.0 / 150.34090909090847).roundToLong(), it * 2) },
        ),
    )

    private fun request(energy: Int = 32) = PlannerRequest(14, outgoing(), incoming(),
        djLevel = legacyLevelForEnergy(energy), mixEnergy = energy, positionMs = 33_550,
        preferNoStemVariant = false, stemsExpected = true)

    @Test fun headOnlyGridGetsPreparedHalfTimeFloorWithoutMeasuredLatePhrases() {
        for (energy in listOf(32, 55, 85)) {
            val req = request(energy)
            val (portfolio, trace) = PairPlanner.planPortfolioWithTrace(req)
            val floor = assertNotNull(portfolio.winner, trace)
            assertTrue(floor.isFloor, "partial-grid rescue must be the dry floor, not a guessed creative cue")
            assertFalse(floor.isLastResort)
            assertTrue(floor.requiredStems.isEmpty())
            assertTrue(floor.frozenExitMs > req.outTrack.beatsMs.last())
            assertTrue(floor.frozenExitMs >= req.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS)
            val move = assertNotNull(floor.choreography)
            assertTrue(move.beatMatched)
            assertNotNull(move.blendTempoClock)
            // Beat lock is on B's half-time pulse, not an octave of pitch shift.
            assertEquals(req.inTrack.bpm / 2 / req.outTrack.bpm, move.outgoingRate, 1e-9)
            assertEquals(1.0 / move.outgoingRate, move.incomingRate, 1e-9)
            assertEquals(0, floor.outgoingPitchSemitones)
            assertEquals(0, floor.incomingPitchSemitones)
            assertTrue(floor.outgoingAt(floor.overlapDurationMs.toDouble()) <= TrackSignalOps.safeOutEndMs(req.outTrack) - 550)
            assertTrue(floor.incomingAt(floor.overlapDurationMs.toDouble()) < TrackSignalOps.safeInEndMs(req.inTrack) - 550)
            val period = 240_000.0 / req.outTrack.bpm
            val bars = (floor.frozenExitMs - req.outTrack.downbeatsMs.first()) / period
            assertTrue(abs(bars - bars.roundToLong()) * period <= 1.0, "continued grid lost its measured phase")
            assertNull(PlanSurvey.explain(req).refusal)
        }
    }

    @Test fun existingFloorEntryAlsoContinuesPartialIncomingGridAndHonorsDecodedBounds() {
        val req = request().copy(inTrack = incoming().copy(
            beatsMs = incoming().beatsMs.take(12), downbeatsMs = incoming().downbeatsMs.take(3),
            silentIntroEndMs = 30_000, structure = SongStructureV3()),
            outDecodeRangeMs = TimeRangeMs(120_000, 175_000), inDecodeRangeMs = TimeRangeMs(30_000, 100_000))
        val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(req)).value
        assertTrue(floor.isFloor)
        assertTrue(floor.frozenExitMs >= 120_000)
        assertTrue(floor.frozenEntryMs >= 30_000)
        assertTrue(floor.outgoingAt(floor.overlapDurationMs.toDouble()) <= 174_450)
        assertTrue(floor.incomingAt(floor.overlapDurationMs.toDouble()) <= 99_450)
    }

    @Test fun continuationUsesTheNearestMeasuredBarNotAnIrregularOpeningBeat() {
        val out = outgoing()
        val req = request().copy(outTrack = out.copy(downbeatsMs = out.downbeatsMs.mapIndexed { index, at ->
            if (index == 0) at - 400 else at
        }))
        val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(req)).value
        val bar = 240_000.0 / out.bpm
        val bars = (floor.frozenExitMs - out.downbeatsMs.last()) / bar
        assertTrue(abs(bars - bars.roundToLong()) * bar <= 1.0)
    }

    @Test fun partialGridWideGapDegradesToPreparedNativeHandoverNotClassic() {
        val req = request().copy(inTrack = incoming().copy(bpm = 110.0))
        val floor = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(req)).value
        assertTrue(floor.isFloor)
        assertFalse(assertNotNull(floor.choreography).beatMatched)
        assertTrue(floor.overlapDurationMs > 0)
        assertTrue(floor.requiredStems.isEmpty())
    }
}
