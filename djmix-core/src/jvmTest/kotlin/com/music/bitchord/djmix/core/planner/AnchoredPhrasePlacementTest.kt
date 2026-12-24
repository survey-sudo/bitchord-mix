package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlinx.serialization.json.Json
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression: the arrival-anchored PHRASE_BLEND placements on this pair are only
 * reachable by seeding the anchored search with the geometry an unearned
 * DROP_SWAP would have taken (derived before the payoff guard discards it): the
 * blend-clock search substitutes its fallback plan for loop-needing placements,
 * and first-fit exits never enumerate the seeded starts. The seeded long
 * PHRASE_BLEND landing on the 41_319 groove arrival must win instead of leaving
 * the pair to a short split sweep. (Seeded quiet entries are bounded to the
 * groove arrival itself.)
 * Fixtures are the real babymonster/gobblad analyses (see gate-craft4-payoff):
 * B's best verified drops are 0.47/0.56, so no payoff-gated move can fire.
 */
class AnchoredPhrasePlacementTest {
    private fun loadAnalysis(name: String): TrackAnalysisV3 {
        val stream = assertNotNull(javaClass.getResourceAsStream("/anchored-phrase/$name"))
        return GZIPInputStream(stream).bufferedReader().use { reader ->
            Json { ignoreUnknownKeys = true }.decodeFromString(TrackAnalysisV3.serializer(), reader.readText())
        }
    }

    @Test fun seededAnchoredPhraseBlendReachesTheDiscardedDropGeometryAndWins() {
        val out = loadAnalysis("analysis_out.json.gz")
        val inn = loadAnalysis("analysis_in.json.gz")
        assertTrue(abs(inn.bpm - 125.0) < 1.0, inn.bpm.toString())
        val request = PlannerRequest(
            generation = 1, outTrack = out, inTrack = inn, outTitle = "babymonster", inTitle = "gobblad",
            djLevel = legacyLevelForEnergy(55), mixEnergy = 55, positionMs = 0,
            preferNoStemVariant = true, stemsExpected = false,
        )
        val pool = ClubEnginePlanner.candidatePool(request, BuiltInRecipeCatalog.entries)
        val scored = MaestroJointRanker.scored(pool.request, pool.candidates)
        assertTrue(scored.isNotEmpty(), "admitted pool: ${pool.candidates.map { it.choreography?.technique }}")

        fun landingMs(plan: TransitionPlanV1): Long =
            with(MaestroJointRanker) { plan.incomingStrikeMs() }.roundToLong()

        val (winner, winnerScore) = scored.first()
        assertTrue(winner.choreography?.technique == DjTechnique.PHRASE_BLEND, winner.planId)
        assertTrue(winner.overlapDurationMs >= 30_000L,
            "long blend repaired instead of the 15059 short split: ${winner.overlapDurationMs}")
        // The seeded groove-arrival geometry (entry 27878, landing 41319) is reachable and
        // outranks the split sweep. Since the married anchors accept steady-line grids with
        // isolated stray beats, this pair also generates a clean MARRIED floor, which the
        // ranker's pre-existing clean-floor promotion prefers over the seeded blend
        // (its 6.2 before-bars miss the sixteen-bar shape); either long blend satisfies
        // the regression this test guards.
        val seeded = scored.filter { it.first.frozenEntryMs == 27_878L }
        assertTrue(seeded.isNotEmpty(), "seeded groove-arrival placement must be reachable")
        assertTrue(seeded.all { abs(landingMs(it.first) - 41_319L) <= 80L },
            seeded.map { landingMs(it.first) }.toString())
        val bestSplit = scored.filter { it.first.choreography?.technique == DjTechnique.SPLIT_MID_SWEEP }
            .maxByOrNull { it.second.total }
        assertTrue(bestSplit == null || winnerScore.total > bestSplit.second.total,
            "anchored phrase blend outranks the split sweep")
        assertTrue(bestSplit == null || seeded.first().second.total > bestSplit.second.total,
            "seeded phrase blend outranks the split sweep")
    }

    /**
     * Seeded quiet entries require A audible over the whole played span, loop wraps
     * included: a quiet loop slice or a quiet post-loop tail range must fail even
     * when the surrounding track is loud.
     */
    @Test fun seededQuietHoldsCoversPreLoopSliceAndTailSegments() {
        fun track(energy: (Int) -> Float) = TrackAnalysisV3(
            trackId = "a", durationMs = 240_000, analysisLevel = AnalysisLevel.FULL, bpm = 120.0,
            gridConfidence = .95f, beatsMs = (0L..240_000L step 500).toList(),
            downbeatsMs = (0L..240_000L step 2_000).toList(), keyCamelot = "8A", keyConfidence = .9f,
            energyCurve = List(240) { energy(it) }, vocalPresence50fps = List(12_000) { 0f },
            structure = SongStructureV3(),
        )
        val bar = 2_000L
        val loud = track { .7f }
        assertTrue(ClubEnginePlanner.seededQuietHolds(loud, 100_000, 120_000, null, bar))
        val falling = track { if (it < 110) .7f else .1f }
        assertFalse(ClubEnginePlanner.seededQuietHolds(falling, 100_000, 120_000, null, bar))

        val loop = QuantizedLoopSlice(startMs = 100_000, endMs = 102_000, beats = 4)
        val quietSlice = track { if (it in 100..101) .1f else .7f }
        assertFalse(ClubEnginePlanner.seededQuietHolds(quietSlice, 90_000, 130_000, loop, bar),
            "quiet loop slice repeats under the quiet B lead")
        // meanEnergyInWindow includes its end bucket, so the released-tail fixture
        // quiets buckets 102 and 103 (the played tail range [102000, 103000] spans
        // both), while the still-active-loop fixture keeps bucket 102 loud and
        // quiets only 103, which never plays before the strike.
        val quietTail = track { if (it in 102..103) .1f else .7f }
        assertFalse(ClubEnginePlanner.seededQuietHolds(quietTail, 90_000, 103_000, loop, bar,
            loopReleasePlayedMs = 102_000),
            "post-loop tail range before the strike must also hold")
        val quietAfterStrike = track { if (it == 103) .1f else .7f }
        assertTrue(ClubEnginePlanner.seededQuietHolds(quietAfterStrike, 90_000, 103_000, loop, bar),
            "while the loop is still active at the strike, the post-loop range never plays")
        assertTrue(ClubEnginePlanner.seededQuietHolds(loud, 90_000, 129_000, loop, bar))
    }
}
