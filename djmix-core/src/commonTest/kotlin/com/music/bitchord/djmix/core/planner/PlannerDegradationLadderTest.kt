package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The planner never hard-cuts while a lower level can place (FESTIVAL -> CLUB -> SUBTLE), says so in the plan,
 * and explains itself when every rung refuses. Also pins the root cause behind the owner's Festival failures:
 * a radio edit whose `minSafeExitMs` equals its audible end.
 */
class PlannerDegradationLadderTest {

    // ---- the ladder ---------------------------------------------------------------------------

    @Test
    fun aFestivalRungThatMeasuresAnAcousticDefectDegradesToClubWithItsActualLevelAndANote() {
        val request = PlannerRequest(1, track("a", 124.0), track("b", 126.0), djLevel = DjLevel.FESTIVAL,
            positionMs = 20_000, acousticProbeProvider = clipping { it.djLevel == DjLevel.FESTIVAL })
        val portfolio = PairPlanner.planPortfolio(request)
        val winner = assertNotNull(portfolio.winner, portfolio.refusalDetail)
        assertEquals(DjLevel.CLUB, winner.djLevel)
        // Club's everyday blend leads once Festival has nothing it may play.
        assertEquals(DjTechnique.PHRASE_BLEND, winner.choreography?.technique)
        assertTrue("Degraded from Festival to Club" in winner.placementReasons, "${winner.placementReasons}")
        for (plan in portfolio.candidates) assertDegraded(plan, DjLevel.FESTIVAL, "${plan.choreography?.technique}")
        // plan() is the same ladder.
        val single = assertNotNull((PairPlanner.plan(request) as? MixOutcome.Ok<TransitionPlanV1>)?.value)
        assertEquals(DjLevel.CLUB, single.djLevel)
        assertTrue(single.placementReasons.any { it.startsWith("Degraded from Festival") })
    }

    @Test
    fun theLadderReachesSubtleAndLabelsEveryRungWithItsOwnLevel() {
        val clipFestivalAndClub = clipping { it.djLevel != DjLevel.SUBTLE }
        val festival = PlannerRequest(1, track("a", 124.0), track("b", 126.0), djLevel = DjLevel.FESTIVAL,
            positionMs = 20_000, acousticProbeProvider = clipFestivalAndClub)
        val fromFestival = PairPlanner.planPortfolio(festival)
        assertTrue(fromFestival.candidates.isNotEmpty(), "${fromFestival.refusalDetail}")
        for (plan in fromFestival.candidates) {
            assertEquals(DjLevel.SUBTLE, plan.djLevel)
            assertTrue("Degraded from Festival to Subtle" in plan.placementReasons, "${plan.placementReasons}")
            assertDegraded(plan, DjLevel.FESTIVAL, "${plan.choreography?.technique}")
        }
        val fromClub = PairPlanner.planPortfolio(festival.copy(djLevel = DjLevel.CLUB))
        assertTrue(fromClub.candidates.isNotEmpty())
        assertTrue(fromClub.candidates.all { it.djLevel == DjLevel.SUBTLE &&
            "Degraded from Club to Subtle" in it.placementReasons })
        // SUBTLE has nowhere lower to go and never claims a degradation.
        val subtle = PairPlanner.planPortfolio(festival.copy(djLevel = DjLevel.SUBTLE))
        assertTrue(subtle.candidates.all { it.djLevel == DjLevel.SUBTLE && it.placementReasons.none { r -> r.startsWith("Degraded") } })
    }

    @Test
    fun anEasyFestivalPairStillPlansAtFestivalWithNoDegradationNote() {
        val request = PlannerRequest(1, track("a", 124.0), track("b", 126.0), djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val portfolio = PairPlanner.planPortfolio(request)
        assertTrue(portfolio.candidates.isNotEmpty(), "${portfolio.refusalDetail}")
        for (plan in portfolio.candidates) {
            assertEquals(DjLevel.FESTIVAL, plan.djLevel)
            assertTrue(plan.placementReasons.none { it.startsWith("Degraded") }, "${plan.placementReasons}")
            assertEquals(null, ForbiddenFxGuard.modeRefusal(DjLevel.FESTIVAL, plan.recipeId, plan.choreography?.technique))
        }
        // Festival may blend between its peak moves, but only as the beat-matched S2 phrase blend, and the
        // portfolio still offers a peak/layered move beside it.
        for (plan in portfolio.candidates.filter { it.choreography?.technique == DjTechnique.PHRASE_BLEND }) {
            assertEquals("S2", plan.recipeId)
            assertTrue(plan.choreography?.beatMatched == true, "${plan.choreography}")
        }
        assertTrue(portfolio.candidates.any { it.choreography?.technique != DjTechnique.PHRASE_BLEND })
    }

    @Test
    fun theLastResortUsesTheLadderAndThenTheSubtleMusicalExit() {
        val clipEverything = clipping { true }
        val request = PlannerRequest(1, track("a", 124.0, durationMs = 120_000), track("b", 124.0, durationMs = 120_000),
            djLevel = DjLevel.FESTIVAL, positionMs = 20_000, acousticProbeProvider = clipEverything)
        // The verifier measures a defect in every planned move at every level: plan() refuses, with its reasons...
        val refused = assertRefused(PairPlanner.plan(request))
        assertTrue("verifier:clipping" in refused.detail, refused.detail)
        // ...and the last resort no longer replays that same refusal: it ends with the Subtle musical exit.
        val lastResort = (PairPlanner.planLastResortMusicalExit(request) as? MixOutcome.Ok<TransitionPlanV1>)?.value
        val exit = assertNotNull(lastResort, "last resort must not re-run the refused planner")
        assertTrue(exit.isLastResort)
        assertDegraded(exit, DjLevel.FESTIVAL, "last resort")
        // With the verifier happy, the last resort is simply plan().
        val happy = request.copy(acousticProbeProvider = null)
        assertEquals(PairPlanner.plan(happy), PairPlanner.planLastResortMusicalExit(happy))
    }

    // ---- self-explaining refusal --------------------------------------------------------------

    @Test
    fun aPairRefusedAtEveryRungNamesEachRungAndTechniqueAndCarriesTheAnalysisSnapshot() {
        // The song is nearly over: no rung can start a blend.
        val out = track("a", 100.0, durationMs = 185_000, minSafeExitMs = 120_000)
        val inn = track("b", 108.0, durationMs = 185_000)
        val request = PlannerRequest(1, out, inn, djLevel = DjLevel.FESTIVAL, positionMs = 181_000)
        val portfolio = PairPlanner.planPortfolio(request)
        assertTrue(portfolio.candidates.isEmpty())
        assertEquals(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, portfolio.refusalReason)
        val detail = assertNotNull(portfolio.refusalDetail)
        // Telemetry greps on the old text keep working.
        assertTrue(detail.startsWith("No mode-compatible placement"), detail)
        assertTrue(detail.length <= 800, "${detail.length}: $detail")
        for (rung in listOf("FESTIVAL[", "CLUB[", "SUBTLE[")) assertTrue(rung in detail, "$rung in $detail")
        // Per technique, with the cause.
        assertTrue("place-null:" in detail, detail)
        for (technique in listOf("DROP_SWAP", "DOUBLE_DROP", "LOOP_ROLL_DROP_SLAM", "MUFFLE_FILTER_OPEN", "VELVET_BLEND")) {
            assertTrue(technique in detail, "$technique in $detail")
        }
        // Analysis snapshot, including the floors and the per-gate counts.
        for (field in listOf("out=100.0bpm", "in=108.0bpm", "grid=0.95", "dur=185000", "pos=181000", "minSafe=120000",
            "exitFloor=120000", "safeEnd=184940", "struct=1s", "gates ")) {
            assertTrue(field in detail, "$field in $detail")
        }
        assertEquals(detail, assertRefused(PairPlanner.plan(request)).detail)

        // Phrase Blend is not even tried across a 30% tempo gap, and the detail says why.
        val wide = PairPlanner.planPortfolio(request.copy(inTrack = track("far", 130.0, durationMs = 185_000), djLevel = DjLevel.CLUB))
        assertTrue("no-glide=PHRASE_BLEND" in assertNotNull(wide.refusalDetail), "${wide.refusalDetail}")
    }

    @Test
    fun theRefusalNamesAMeasuredAcousticDefectAndAMissingRecipe() {
        val request = PlannerRequest(1, track("a", 124.0), track("b", 126.0), djLevel = DjLevel.CLUB, positionMs = 20_000,
            acousticProbeProvider = clipping { true })
        val verifier = assertNotNull(PairPlanner.planPortfolio(request).refusalDetail)
        assertTrue("verifier:clipping@" in verifier, verifier)
        assertTrue("PHRASE_BLEND" in verifier && "VELVET_BLEND" in verifier, verifier)

        // A catalog without the recipes a technique plays: "no-recipe", per technique.
        val lateRequest = request.copy(acousticProbeProvider = null, positionMs = 216_000)
        val catalog = BuiltInRecipeCatalog.entries.filter { it.id == "S2" }
        val missing = assertNotNull(PairPlanner.planPortfolio(lateRequest, catalog).refusalDetail)
        assertTrue("no-recipe=" in missing && "LOOP_EXTEND_RIDE" in missing, missing)
    }

    // ---- root cause: minSafeExitMs equal to the audible end -----------------------------------

    @Test
    fun aRadioEditWhoseMinSafeExitEqualsItsAudibleEndPlansAtEveryLevelWithoutDegrading() {
        // "De 100 a 0": ~3:05, the final chorus runs to the end, so the stored floor is the end of the song.
        for ((outBpm, inBpm) in listOf(100.0 to 102.0, 128.0 to 126.0, 100.0 to 116.0)) for (level in DjLevel.entries) {
            val out = track("de-100-a-0", outBpm, durationMs = 184_810, audibleEndMs = 184_750, minSafeExitMs = 184_750)
            val request = PlannerRequest(1, out, track("b", inBpm), djLevel = level, positionMs = 20_000)
            val portfolio = PairPlanner.planPortfolio(request)
            val label = "$outBpm->$inBpm at $level: ${portfolio.refusalDetail}"
            val winner = assertNotNull(portfolio.winner, label)
            // Fixed where the field is consumed, not papered over by the ladder.
            assertEquals(level, winner.djLevel, label)
            assertTrue(winner.placementReasons.none { it.startsWith("Degraded") }, label)
            // The exit is inside the final chorus, a blend's runway before the end, never at or past the end.
            assertTrue(winner.frozenExitMs < out.minSafeExitMs, "$label exit ${winner.frozenExitMs}")
            assertTrue(winner.frozenExitMs + winner.approachMs >= TrackSignalOps.exitFloorMs(out) - 1,
                "$label exit ${winner.frozenExitMs}")
            assertTrue(winner.frozenExitMs >= (out.durationMs * .7).roundToLong(), "$label exit ${winner.frozenExitMs}")
        }
    }

    @Test
    fun theLegacySubtlePathReadsTheClampedFloorToo() {
        // Only S3 in the catalog: the native planner has nothing to play, so this is the organic rank() +
        // ArchetypeChoreographer path, which filters on the same floor.
        val out = track("de-100-a-0", 100.0, durationMs = 185_000, audibleEndMs = 184_750, minSafeExitMs = 184_750)
        val request = PlannerRequest(1, out, track("b", 102.0), djLevel = DjLevel.SUBTLE, positionMs = 20_000)
        val portfolio = PairPlanner.planPortfolio(request, BuiltInRecipeCatalog.entries.filter { it.id == "S3" })
        val winner = assertNotNull(portfolio.winner, portfolio.refusalDetail)
        assertEquals("S3", winner.recipeId)
        assertEquals(DjLevel.SUBTLE, winner.djLevel)
        assertTrue(winner.frozenExitMs in TrackSignalOps.exitFloorMs(out) until out.minSafeExitMs, "${winner.frozenExitMs}")
    }

    @Test
    fun aNormalMidSongFloorIsReadBackUnchanged() {
        val out = track("normal", 100.0, durationMs = 185_000, minSafeExitMs = 120_000)
        assertEquals(120_000L, TrackSignalOps.exitFloorMs(out))
        assertEquals(0L, TrackSignalOps.exitFloorMs(out.copy(minSafeExitMs = 0)))
        // A short clip keeps (all but a hair of) its late-exit floor: the relaxation is at most a fifth of the song.
        val clip = track("clip", 120.0, durationMs = 34_000, minSafeExitMs = 24_000)
        assertTrue(TrackSignalOps.exitFloorMs(clip) in 23_900..24_000, "${TrackSignalOps.exitFloorMs(clip)}")
        // The solo tempo approach is subtracted from the room, never added.
        val end = out.copy(minSafeExitMs = 184_750)
        assertEquals(TrackSignalOps.exitFloorMs(end) - 5_000, TrackSignalOps.exitFloorMs(end, leadMs = 5_000))
        // Same exit as with no floor at all when the floor was never the binding constraint.
        for (level in DjLevel.entries) {
            val inn = track("b", 102.0)
            val withFloor = assertNotNull(PairPlanner.planPortfolio(PlannerRequest(1, out, inn, djLevel = level, positionMs = 20_000)).winner)
            val without = assertNotNull(PairPlanner.planPortfolio(
                PlannerRequest(1, out.copy(minSafeExitMs = 0), inn, djLevel = level, positionMs = 20_000)).winner)
            assertEquals(without.frozenExitMs, withFloor.frozenExitMs, "$level")
            assertTrue(withFloor.frozenExitMs >= 120_000, "$level")
        }
    }

    // ---- the ladder as a property -------------------------------------------------------------

    @Test
    fun noRungRefusesWhileALowerRungHasAPlan() {
        var degraded = 0
        for ((outBpm, inBpm) in listOf(100.0 to 104.0, 128.0 to 126.0, 100.0 to 140.0, 90.0 to 150.0))
            for ((durationMs, positionMs) in listOf(45_000L to 30_000L, 185_000L to 20_000L, 185_000L to 170_000L, 120_000L to 60_000L))
                for (minSafe in listOf(0L, durationMs - 60)) {
                    val out = track("out", outBpm, durationMs, audibleEndMs = durationMs - 60, minSafeExitMs = minSafe)
                    val inn = track("in", inBpm, durationMs)
                    fun at(level: DjLevel) = PairPlanner.planPortfolio(
                        PlannerRequest(1, out, inn, djLevel = level, positionMs = positionMs))
                    val subtle = at(DjLevel.SUBTLE)
                    val club = at(DjLevel.CLUB)
                    val festival = at(DjLevel.FESTIVAL)
                    val label = "$outBpm->$inBpm ${durationMs}ms @${positionMs} floor $minSafe"

                    // SUBTLE is the bottom rung: its own result, never degraded.
                    assertTrue(subtle.candidates.all { it.djLevel == DjLevel.SUBTLE }, label)
                    // CLUB is CLUB's own plan, or exactly the SUBTLE plan with the note.
                    if (club.candidates.isEmpty()) assertTrue(subtle.candidates.isEmpty(), "club refused, subtle plans: $label")
                    else if (club.winner!!.djLevel == DjLevel.CLUB) assertTrue(club.candidates.none { it.degraded() }, label)
                    else {
                        degraded++
                        assertEquals(subtle.candidates, club.candidates.map { it.withoutDegradationNote() }, label)
                    }
                    // FESTIVAL is Festival's own plan, or exactly CLUB's, or exactly SUBTLE's, each with the note.
                    if (festival.candidates.isEmpty()) {
                        assertTrue(club.candidates.isEmpty() && subtle.candidates.isEmpty(), "festival refused: $label")
                        assertEquals(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, festival.refusalReason, label)
                        assertTrue(festival.refusalDetail!!.startsWith("No mode-compatible placement"), label)
                    } else when (festival.winner!!.djLevel) {
                        DjLevel.FESTIVAL -> assertTrue(festival.candidates.none { it.degraded() }, label)
                        DjLevel.CLUB -> {
                            degraded++
                            assertEquals(DjLevel.CLUB, club.winner?.djLevel, label)
                            assertEquals(club.candidates.map { it.withoutDegradationNote() },
                                festival.candidates.map { it.withoutDegradationNote() }, label)
                        }
                        DjLevel.SUBTLE -> {
                            degraded++
                            assertEquals(subtle.candidates, festival.candidates.map { it.withoutDegradationNote() }, label)
                        }
                    }
                    // Whatever level a plan ends up at, it is legal there and honest about it.
                    for ((requested, result) in listOf(DjLevel.FESTIVAL to festival, DjLevel.CLUB to club)) {
                        for (plan in result.candidates) {
                            assertEquals(null, ForbiddenFxGuard.modeRefusal(plan.djLevel, plan.recipeId,
                                plan.choreography?.technique), label)
                            assertEquals(plan.djLevel != requested, plan.degraded(), label)
                            assertTrue(plan.djLevel.ordinal <= requested.ordinal, label)
                        }
                    }
                }
        assertTrue(degraded > 0, "the spread must exercise at least one degradation")
    }

    // ---- fixtures -----------------------------------------------------------------------------

    private fun TransitionPlanV1.degraded() = placementReasons.any { it.startsWith("Degraded from") }

    private fun TransitionPlanV1.withoutDegradationNote() =
        copy(placementReasons = placementReasons.filterNot { it.startsWith("Degraded from") })

    private fun assertRefused(outcome: MixOutcome<TransitionPlanV1>): MixOutcome.Refused =
        assertNotNull(outcome as? MixOutcome.Refused, "expected a refusal, got $outcome")

    /** A probe that measures peak clipping across the overlap of every plan [clip] selects. */
    private fun clipping(clip: (TransitionPlanV1) -> Boolean) = AcousticProbeProvider { request, plan ->
        val probe = EnvelopeAcousticProbeProvider.probe(request, plan)
        if (!clip(plan)) probe else probe.copy(windows = probe.windows.map { window ->
            if (window.startFrame in 0 until plan.overlapDurationMs) window.copy(truePeakDbtp = 0.0) else window
        }, source = AcousticProbeSource.CUSTOM)
    }

    private fun track(
        id: String,
        bpm: Double,
        durationMs: Long = 220_000L,
        audibleEndMs: Long = durationMs,
        minSafeExitMs: Long = 0L,
    ): TrackAnalysisV3 {
        val beatMs = 60_000.0 / bpm
        val beats = (0 until (durationMs / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((durationMs / 20).toInt()) { 0f },
            energyCurve = List(128) { .7f },
            structure = SongStructureV3(
                sections = listOf(StructureSectionV3(0, durationMs, type = SectionType.INSTRUMENTAL, energy = .7f, loopable = true)),
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) },
            ),
            keyCamelot = "8A", keyConfidence = .9f, audibleEndMs = audibleEndMs, minSafeExitMs = minSafeExitMs,
        )
    }
}
