package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlinx.serialization.json.Json
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression: the arrival-anchored PHRASE_BLEND placement landing on gobblad's
 * 48_045 measured jump needs the legacy clock (the blend-clock search reaches the
 * same cue but substitutes its fallback plan, and its strike advance rarely lines
 * up with the arrival). The bounded legacy-clock anchored attempts must recover a
 * long PHRASE_BLEND there instead of leaving the pair to a short split sweep.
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

    @Test fun legacyClockAnchoredPhraseBlendReachesTheMeasuredArrivalAndWins() {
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

        val anchored = scored.filter { (plan, _) ->
            plan.choreography?.technique == DjTechnique.PHRASE_BLEND && abs(landingMs(plan) - 48_045L) <= 80L
        }
        assertTrue(anchored.isNotEmpty(),
            "legacy-clock anchored PHRASE_BLEND lands on the 48045 arrival: " +
                scored.take(6).map { "${it.first.choreography?.technique}@${landingMs(it.first)}" })

        val (winner, winnerScore) = scored.first()
        assertTrue(winner.choreography?.technique == DjTechnique.PHRASE_BLEND, winner.planId)
        assertTrue(winner.overlapDurationMs >= 30_000L,
            "long blend repaired instead of the 15059 short split: ${winner.overlapDurationMs}")
        assertTrue(abs(landingMs(winner) - 48_045L) <= 80L, landingMs(winner).toString())
        val bestSplit = scored.filter { it.first.choreography?.technique == DjTechnique.SPLIT_MID_SWEEP }
            .maxByOrNull { it.second.total }
        assertTrue(bestSplit == null || winnerScore.total > bestSplit.second.total,
            "anchored phrase blend outranks the split sweep")
    }
}
