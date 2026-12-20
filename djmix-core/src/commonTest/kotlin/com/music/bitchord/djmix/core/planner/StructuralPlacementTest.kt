package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Source/timing invariants only: never pin the winning recipe or technique. */
class StructuralPlacementTest {
    private fun track(id: String, bpm: Double = 120.0): TrackAnalysisV3 {
        val beat = (60_000 / bpm).toLong()
        val duration = 240_000L
        val beats = (0L..duration step beat).toList()
        return TrackAnalysisV3(trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = .95f, beatsMs = beats, downbeatsMs = beats.filterIndexed { i, _ -> i % 4 == 0 },
            keyCamelot = "8A", keyConfidence = .9f, energyCurve = List(480) { .6f },
            vocalPresence50fps = List(12_000) { .02f }, audibleEndMs = duration,
            structure = SongStructureV3(phraseLenBars = 8,
                phrases = (0L..duration step 16_000L).mapIndexed { i, ms -> PhraseBoundaryV3(ms, i * 8, .95f) },
                sections = listOf(
                    StructureSectionV3(0, 16_000, type = SectionType.INTRO, energy = .6f, loopable = true),
                    StructureSectionV3(16_000, 208_000, type = SectionType.CHORUS, energy = .6f),
                    StructureSectionV3(208_000, duration, type = SectionType.OUTRO, energy = .6f, loopable = true),
                )))
    }

    @Test
    fun sourceBoundsSurvivePlacementAndLiveFloor() {
        val out = track("out")
        val incoming = track("in")
        for (position in listOf(30_000L, 202_000L, 216_000L)) {
            val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = position,
                minExitMs = position + 6_000, preferNoStemVariant = true)
            val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            assertTrue(candidates.isNotEmpty(), "position=$position")
            for (plan in candidates) {
                assertTrue(plan.frozenExitMs >= position + 6_000)
                val end = if (plan.choreography?.nativeDrop == true)
                    plan.outgoingRhythmAt((plan.swapDownbeatMs - plan.frozenExitMs).toDouble()) else
                    plan.outgoingRhythmAt(plan.overlapDurationMs.toDouble())
                assertTrue(end in 0 until out.durationMs, "${plan.planId}: finish=$end")
                assertTrue(out.downbeatsMs.any { abs(it - end) <= 40 }, "${plan.planId}: finish=$end")
                assertTrue(plan.incomingAt(plan.overlapDurationMs.toDouble()) < incoming.durationMs)
            }
        }
    }

    @Test
    fun localMellowExitDoesNotLoseCalmIntroBecauseOfEarlierPeak() {
        val out = track("out").copy(energyCurve = List(480) { if (it < 300) .95f else .25f })
        val incoming = track("in").copy(energyCurve = List(480) { if (it < 32) .25f else .95f })
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.FESTIVAL, positionMs = 30_000,
            preferNoStemVariant = true)
        val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        assertTrue(candidates.any { it.frozenEntryMs < 16_000 }, "the calm intro remains a usable source cue")
        fun probePlan(exitMs: Long, entryMs: Long) = TransitionPlanV1(
            planId = "probe-$exitMs-$entryMs", generation = 1, outTrackId = out.trackId, inTrackId = incoming.trackId,
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = exitMs,
            frozenEntryMs = entryMs, swapDownbeatMs = exitMs + 8_000, overlapDurationMs = 16_000,
            barDurationMs = 2_000, recipeId = "S2", recipeName = "probe",
            acousticVerification = AcousticVerificationReport(emptyMap(), emptyMap(),
                source = AcousticProbeSource.ENVELOPE_SIMULATION, verdict = AcousticVerdict.PASSED, qualityScore = .8),
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true),
        )
        fun rankTotal(exitMs: Long, entryMs: Long) = MaestroJointRanker.scored(
            request, listOf(probePlan(exitMs, entryMs)),
        ).single().second.total
        assertTrue(rankTotal(208_000, 0) > rankTotal(208_000, 16_000),
            "mellow local exit favors calm intro even after an earlier peak")
        assertTrue(rankTotal(64_000, 16_000) > rankTotal(64_000, 0),
            "energetic local exit favors energetic entry over calm intro")
    }

    @Test
    fun extendedLoopsRetainExactSourceCyclesAndSafeBounds() {
        val out = track("out")
        val incoming = track("in")
        // Short radio edits should offer extension without first exhausting ordinary cues.
        val shortOut = out.copy(durationMs = 160_000, audibleEndMs = 160_000,
            beatsMs = out.beatsMs.filter { it <= 160_000 }, downbeatsMs = out.downbeatsMs.filter { it <= 160_000 },
            structure = out.structure.copy(phrases = out.structure.phrases.filter { it.timeMs <= 160_000 },
                sections = listOf(
                    StructureSectionV3(0, 16_000, type = SectionType.INTRO, energy = .6f, loopable = true),
                    StructureSectionV3(16_000, 128_000, type = SectionType.CHORUS, energy = .6f),
                    StructureSectionV3(128_000, 160_000, type = SectionType.OUTRO, energy = .6f, loopable = true),
                )))
        val request = PlannerRequest(1, shortOut, incoming, djLevel = DjLevel.CLUB, positionMs = 30_000,
            preferNoStemVariant = true)
        val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        assertTrue(candidates.any { it.choreography?.let { move ->
            move.outgoingLoopStartSec == null && move.incomingLoopStartSec == null
        } == true }, "ordinary geometry remains available beside extensions")
        val extended = candidates.filter { it.choreography?.let { move ->
            move.outgoingLoopStartSec != null || move.incomingLoopStartSec != null
        } == true }
        assertTrue(extended.isNotEmpty(), "clean end/head loops can extend a long blend")
        for (plan in extended) {
            val move = assertNotNull(plan.choreography)
            fun checkCycle(start: Double?, end: Double?, from: Double?, until: Double?, rate: Double) {
                if (start == null) return
                val stop = assertNotNull(end)
                val first = assertNotNull(from)
                val last = assertNotNull(until)
                assertTrue(stop > start && first >= 0 && last <= plan.overlapDurationMs / 1000.0)
                val cycles = (last - first) * rate / (stop - start)
                assertTrue(cycles >= 1 && abs(cycles - kotlin.math.round(cycles)) < .001, "cycles=$cycles")
            }
            checkCycle(move.outgoingLoopStartSec, move.outgoingLoopEndSec, move.outgoingLoopStartMixSec,
                move.outgoingLoopReleaseMixSec, move.outgoingRate)
            move.incomingLoopStartSec?.let {
                assertEquals(plan.frozenEntryMs, kotlin.math.round(it * 1000).toLong(),
                    "The frozen cue must be the captured downbeat even when capture advanced it")
            }
            checkCycle(move.incomingLoopStartSec, move.incomingLoopEndSec, move.incomingLoopStartMixSec,
                move.incomingLoopReleaseMixSec, move.incomingRate)
        }
    }

    @Test
    fun outroPhraseExitsAfterNinetyPercentRemainReachableWhenRunwayFits() {
        val out = track("late-outro")
        val incoming = track("in")
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 212_000,
            preferNoStemVariant = true)
        val stats = ClubEnginePlanner.SearchStats()
        val generated = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries, searchStats = stats)
        assertTrue(generated.candidates.isNotEmpty(), generated.refusalDetail)
        assertTrue(generated.candidates.any { it.frozenExitMs >= 216_000 },
            "outro phrase at >=90% remains usable when runway fits")
        assertTrue(stats.evaluatedPlacements in 1..ClubEnginePlanner.MAX_EVALUATED_PLACEMENTS)
    }

    @Test
    fun denseAnalysisCannotMultiplyThePlacementBudget() {
        val base = track("dense-out")
        val dense = base.copy(structure = base.structure.copy(phrases = base.downbeatsMs.flatMap { at ->
            List(3) { PhraseBoundaryV3(at, (at / 2_000).toInt(), .95f) }
        }))
        val stats = ClubEnginePlanner.SearchStats()
        val request = PlannerRequest(1, dense, track("dense-in"), djLevel = DjLevel.FESTIVAL,
            positionMs = 30_000, stemsExpected = true)
        val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries,
            searchStats = stats).candidates
        assertTrue(candidates.isNotEmpty())
        assertTrue(stats.evaluatedPlacements in 1..ClubEnginePlanner.MAX_EVALUATED_PLACEMENTS,
            "placements=${stats.evaluatedPlacements}")
        assertTrue(candidates.size <= 120, "at most three straight and two loop variants per technique")
    }

    @Test
    fun uncoveredVocalsCannotBePromotedToCleanLoops() {
        val track = track("missing-vocals").copy(vocalPresence50fps = emptyList())
        assertEquals(null, AutoOutroExtender.capture(track, 208_000, 238_000))
        assertEquals(null, AutoIntroTeaser.capture(track, 0, 16_000))
    }
}
