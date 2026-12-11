package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Coverage and source/exchange invariants, not a preference for a winning move. */
class StructuralNativeHandoverTest {
    private fun track(id: String, bpm: Double, opening: Long = 0): TrackAnalysisV3 {
        val beat = 60_000.0 / bpm
        val bar = 4 * beat
        val duration = 270_000L
        val phrases = (0..(duration / (8 * bar)).toInt()).map { (it * 8 * bar).roundToLong() }
        return TrackAnalysisV3(trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = .95f, audibleEndMs = duration, silentIntroEndMs = opening,
            beatsMs = (0..(duration / beat).toInt()).map { (it * beat).roundToLong() },
            downbeatsMs = (0..(duration / bar).toInt()).map { (it * bar).roundToLong() },
            keyCamelot = "8A", keyConfidence = .9f, energyCurve = List(540) { .6f },
            vocalPresence50fps = List(13_500) { .02f },
            structure = SongStructureV3(phraseLenBars = 8,
                phrases = phrases.mapIndexed { i, at -> PhraseBoundaryV3(at, i * 8, .9f) },
                // No instrumental/outro label: an ordinary closing phrase is still usable.
                sections = phrases.zipWithNext { a, b -> StructureSectionV3(a, b, type = SectionType.VERSE, energy = .6f) }))
    }

    @Test
    fun nativePoolPreservesOpeningAndDistinctPhrasePlacementsWithoutLongHolds() {
        for ((aBpm, bBpm) in listOf(112.0 to 90.0, 90.0 to 115.0)) {
            val a = track("a", aBpm)
            val b = track("b", bBpm, 1_150)
            val request = PlannerRequest(1, a, b, djLevel = DjLevel.CLUB, positionMs = 0,
                preferNoStemVariant = true)
            val stats = ClubEnginePlanner.SearchStats()
            val pool = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries, searchStats = stats)
            val structural = pool.candidates.filter { it.recipeParams["structuralPhraseExchange"] == 1.0 }
            assertTrue(structural.size >= 2, pool.refusalDetail)
            assertTrue(structural.any { it.frozenEntryMs == b.silentIntroEndMs }, "the opening is not replaced by a later cue")
            assertTrue(structural.map { it.frozenExitMs to it.frozenEntryMs }.distinct().size >= 2)
            for (plan in structural) {
                val move = assertNotNull(plan.choreography)
                assertTrue(!move.beatMatched && !move.nativeDrop, "do not pretend unmatched native clocks are locked")
                assertEquals(1.0, move.outgoingRate)
                assertEquals(1.0, move.incomingRate)
                val holdMs = plan.recipeParams.getValue("incomingHoldSec") * 1000
                assertTrue(holdMs in 0.0..plan.barDurationMs.toDouble())
                val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
                assertTrue(a.structure.phrases.any { it.timeMs == plan.swapDownbeatMs })
                assertTrue(b.structure.phrases.any { it.timeMs == plan.incomingAt(strike) })
                val curves = ClubEngineCurves(plan, move)
                val outGain = curves.fader(DeckTarget.OUT)
                val inGain = curves.fader(DeckTarget.IN)
                fun gain(lane: EnvelopeLane, at: Double): Float {
                    val hi = lane.timesSec.indexOfFirst { it >= at }.coerceAtLeast(1)
                    val lo = hi - 1
                    val u = ((at - lane.timesSec[lo]) / (lane.timesSec[hi] - lane.timesSec[lo])).toFloat()
                    return lane.values[lo] + u * (lane.values[hi] - lane.values[lo])
                }
                var coexistMs = 0
                for (ms in 0 until plan.overlapDurationMs.toInt() step 10) {
                    if (gain(outGain, ms / 1000.0) > .2f && gain(inGain, ms / 1000.0) > .2f) coexistMs += 10
                }
                assertTrue(coexistMs >= plan.barDurationMs, "a structural phrase is not a one-beat slam: $coexistMs")
                assertEquals(0f, gain(inGain, holdMs / 1000.0), .0001f)
                assertTrue(plan.outgoingAt(plan.overlapDurationMs.toDouble()) < a.durationMs)
                assertTrue(plan.incomingAt(plan.overlapDurationMs.toDouble()) < b.durationMs)
            }
            assertTrue(stats.evaluatedPlacements <= ClubEnginePlanner.MAX_EVALUATED_PLACEMENTS)
        }
    }

    @Test
    fun decodedBoundsStillConstrainStructuralAlternatives() {
        val a = track("a", 112.0)
        val b = track("b", 90.0, 1_150)
        val request = PlannerRequest(1, a, b, djLevel = DjLevel.CLUB, positionMs = 0, preferNoStemVariant = true,
            inDecodeRangeMs = TimeRangeMs(20_000, 100_000), outDecodeRangeMs = TimeRangeMs(190_000, 240_000))
        val structural = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .filter { it.recipeParams["structuralPhraseExchange"] == 1.0 }
        assertTrue(structural.isNotEmpty())
        for (plan in structural) {
            assertTrue(plan.frozenEntryMs >= 20_000)
            assertTrue(plan.frozenExitMs >= 190_000)
            assertTrue(plan.outgoingAt(plan.overlapDurationMs.toDouble()) <= 240_000 - 550)
            assertTrue(plan.incomingAt(plan.overlapDurationMs.toDouble()) <= 100_000 - 550)
        }
    }

    @Test
    fun protectedLyricsAndMatchedClocksKeepTheirExistingPaths() {
        val a = track("a", 112.0)
        val b = track("b", 90.0, 1_150)
        val request = PlannerRequest(1, a, b, djLevel = DjLevel.CLUB, positionMs = 0, preferNoStemVariant = true)
        val protected = ClubEnginePlanner.generateCandidates(request.copy(
            lyricsOut = listOf(LyricSpanMs(0, a.durationMs))), BuiltInRecipeCatalog.entries)
        assertTrue(protected.candidates.none { it.recipeParams["structuralPhraseExchange"] == 1.0 },
            "a section label cannot override an active outgoing line")
        val matched = ClubEnginePlanner.generateCandidates(request.copy(inTrack = track("matched", 114.0)),
            BuiltInRecipeCatalog.entries)
        assertTrue(matched.candidates.isNotEmpty())
        assertTrue(matched.candidates.none { it.recipeParams["structuralPhraseExchange"] == 1.0 },
            "do not add a second native handoff route to a working shared clock")
    }


    @Test
    fun structuralCoverageDoesNotSuppressTheExistingSoftAdmissionPool() {
        val a = track("a", 112.0)
        // All labels say verse and the recommended cue is beyond the opening.
        // It is physically usable but the original structural preference rejects it.
        val b = track("b", 90.0).copy(recommendedCueInMs = 70_000,
            energyCurve = List(540) { .25f })
        val request = PlannerRequest(1, a, b, djLevel = DjLevel.CLUB, positionMs = 0, preferNoStemVariant = true)
        val handoverId = DjTechnique.CLEAN_PHRASE_HANDOVER.trueDjRecipeId
        val original = ClubEnginePlanner.generateCandidates(request,
            BuiltInRecipeCatalog.entries.filterNot { it.id == handoverId }).candidates
        assertTrue(original.isNotEmpty() && original.none { it.isFloor }, "exercise the ordinary soft-admission pool")
        val expanded = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        assertTrue(expanded.any { it.recipeParams["structuralPhraseExchange"] == 1.0 })
        assertTrue(expanded.containsAll(original), "new structural coverage adds choices; it cannot hide existing ones")
    }

}
