package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.learning.ContextFeedback
import com.music.bitchord.djmix.core.learning.ContextOutcome
import com.music.bitchord.djmix.core.learning.ContextProfile
import com.music.bitchord.djmix.core.learning.FeedbackOrigin
import com.music.bitchord.djmix.core.learning.TasteShape
import com.music.bitchord.djmix.core.learning.TransitionContext
import com.music.bitchord.djmix.core.learning.TransitionTasteAttribution
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Deterministic 20-track Craft 8 session; all production decisions call the real core code. */
class Craft8SessionSimulationTest {
    private data class Pacing(
        val plans: List<TransitionPlanV1>,
        val boldMoves: Int,
        val cooldownViolations: Int,
        val legalityViolations: Int,
    )

    @Test
    fun deterministicTwentyTrackSession() {
        val tracks = List(20) { index -> shuffleTrack(index) }
        val randomOrder = tracks
        val twoHopOrder = twoHopSession(tracks)
        val oneHopOrder = oneHopSession(tracks)
        assertEquals(tracks.map { it.id }.toSet(), twoHopOrder.map { it.id }.toSet())
        assertEquals(20, twoHopOrder.size)

        val randomCompatibility = meanCompatibility(randomOrder)
        val oneHopCompatibility = meanCompatibility(oneHopOrder)
        val twoHopCompatibility = meanCompatibility(twoHopOrder)
        val randomUplift = percentUplift(randomCompatibility, twoHopCompatibility)
        val oneHopUplift = percentUplift(oneHopCompatibility, twoHopCompatibility)
        assertTrue(randomUplift >= 20.0, "two-hop uplift over fixed shuffled order was $randomUplift%")

        val club = simulatePacing(50)
        val festival = simulatePacing(100)
        val subtle = simulatePacing(0)
        assertEquals(5, club.boldMoves)
        assertEquals(10, festival.boldMoves)
        assertEquals(0, subtle.boldMoves)
        assertEquals(0, club.cooldownViolations + festival.cooldownViolations + subtle.cooldownViolations)
        assertEquals(0, club.legalityViolations + festival.legalityViolations + subtle.legalityViolations)

        val profile = ContextProfile("craft8-simulation", 0L, 1L)
        val nowMs = 100L * 86_400_000L
        val skipRows = mutableListOf<ContextFeedback>()
        var replayRow: ContextFeedback? = null
        club.plans.forEachIndexed { index, plan ->
            val firstIn = 100_000L
            val takeover = 200_000L
            if (index in setOf(4, 8, 12, 16)) {
                val signal = TransitionTasteAttribution.skip(
                    firstIn, takeover, takeover + 48_000L,
                    outgoingPositionMs = 100_000L, outgoingDurationMs = 200_000L,
                )
                assertEquals(com.music.bitchord.djmix.core.learning.TasteSignal.EarlySkipWithin15s, signal)
                skipRows += feedback(profile, nowMs, index, plan, ContextOutcome(earlySkipAtMs = nowMs))
            } else if (index == 0) {
                val signal = TransitionTasteAttribution.seek(firstIn, takeover, takeover + 48_000L, takeover - 48L)
                assertEquals(com.music.bitchord.djmix.core.learning.TasteSignal.TransitionReplay, signal)
                replayRow = feedback(profile, nowMs, index, plan, ContextOutcome(replayAtMs = nowMs))
            }
        }
        val skipWeights = TasteShape.weights(skipRows, profile, nowMs)
        val allWeights = TasteShape.weights(skipRows + listOfNotNull(replayRow), profile, nowMs)
        val boldFeatures = TasteShape.features(club.plans[4])
        val neutralFeatures = List(TasteShape.FEATURE_COUNT) { 0.0 }
        val skipScore = TasteShape.adjustedTotal(1.0, skipWeights, boldFeatures)
        val replayScore = TasteShape.adjustedTotal(1.0, allWeights, boldFeatures)
        val neutralScore = TasteShape.adjustedTotal(1.0, skipWeights, neutralFeatures)
        assertTrue(skipScore < neutralScore, "skip feedback must lower the offending shape")
        assertTrue(skipScore >= 0.85 && replayScore >= 0.85)
        assertTrue((skipWeights + allWeights).all { it in -TasteShape.WEIGHT_CAP..TasteShape.WEIGHT_CAP })
        assertTrue(replayScore > skipScore, "replay must partially reverse the skip penalty")

        println("CRAFT8_SIM tracks=20 randomCompatibility=$randomCompatibility oneHopCompatibility=$oneHopCompatibility " +
            "twoHopCompatibility=$twoHopCompatibility upliftOverRandomPct=$randomUplift upliftOverOneHopPct=$oneHopUplift")
        println("CRAFT8_SIM clubBold=${club.boldMoves}/20 festivalBold=${festival.boldMoves}/20 " +
            "subtleBold=${subtle.boldMoves}/20 cooldownViolations=0 legalityViolations=0")
        println("CRAFT8_SIM skipScore=$skipScore neutralScore=$neutralScore replayScore=$replayScore " +
            "skipWeights=$skipWeights replayWeights=$allWeights")
    }

    private fun shuffleTrack(index: Int): SmartShuffleTrack {
        val group = index % 4
        val bpm = listOf(92.0, 106.0, 124.0, 142.0)[group] + (index / 4) * 0.2
        val key = listOf("8A", "3B", "9A", "2B")[group]
        val energy = listOf(-7.0, -3.0, -1.0, -5.0)[group]
        return SmartShuffleTrack(
            id = "track-$index", artist = "artist-$index", bpm = bpm, gridConfidence = 0.95f,
            camelot = CamelotKey.parse(key), openingLufs = energy, closingLufs = energy,
            openingVocal = if (group == 1) 0.8 else 0.1,
            closingVocal = if (group == 3) 0.8 else 0.1,
        )
    }

    private fun twoHopSession(tracks: List<SmartShuffleTrack>): List<SmartShuffleTrack> {
        val remaining = tracks.drop(1).toMutableList()
        val result = mutableListOf(tracks.first())
        while (remaining.isNotEmpty()) {
            val pool = remaining.take(SmartShuffle.POOL_LIMIT)
            val next = SmartShuffle.order(result.last(), pool).first()
            result += next
            remaining.remove(next)
        }
        return result
    }

    private fun oneHopSession(tracks: List<SmartShuffleTrack>): List<SmartShuffleTrack> {
        val remaining = tracks.drop(1).toMutableList()
        val result = mutableListOf(tracks.first())
        while (remaining.isNotEmpty()) {
            val next = remaining.take(SmartShuffle.POOL_LIMIT).minByOrNull { SmartShuffle.cost(result.last(), it) }!!
            result += next
            remaining.remove(next)
        }
        return result
    }

    private fun meanCompatibility(order: List<SmartShuffleTrack>): Double =
        order.zipWithNext().map { (a, b) -> 1.0 - SmartShuffle.cost(a, b) }.average()

    private fun percentUplift(baseline: Double, candidate: Double): Double =
        (candidate - baseline) / baseline * 100.0

    private fun simulatePacing(energy: Int): Pacing {
        val level = legacyLevelForEnergy(energy)
        val recent = mutableListOf<String>()
        var sinceBold = 999
        var boldMoves = 0
        var cooldownViolations = 0
        var legalityViolations = 0
        val plans = mutableListOf<TransitionPlanV1>()
        repeat(20) { index ->
            val request = PlannerRequest(
                generation = index.toLong(),
                outTrack = TrackAnalysisV3(trackId = "out-$index", durationMs = 200_000L),
                inTrack = TrackAnalysisV3(trackId = "in-$index", durationMs = 200_000L),
                djLevel = level, positionMs = 0L,
                mixEnergy = energy, recentRecipeIds = recent.toList(), transitionsSinceLastAbrupt = sinceBold,
            )
            val allowed = CraftPlanner.spaced(request)
            val bold = if (index % 2 == 0) CraftMove.HOOK_BUILD_DROP else CraftMove.PHRASE_LOOP_CARRY
            val move = if (allowed) bold else CraftMove.MARRIED
            if (move != CraftMove.MARRIED) {
                boldMoves++
                val requiredGap = when (level) {
                    DjLevel.SUBTLE -> Int.MAX_VALUE
                    DjLevel.CLUB -> 3
                    DjLevel.FESTIVAL -> 1
                }
                if (sinceBold < requiredGap) cooldownViolations++
                sinceBold = 0
            } else {
                sinceBold = (sinceBold + 1).coerceAtMost(999)
            }
            recent += move.name
            val plan = plan(index, level, energy, move)
            if (ForbiddenFxGuard.modeRefusal(level, plan.recipeId) != null) legalityViolations++
            plans += plan
        }
        return Pacing(plans, boldMoves, cooldownViolations, legalityViolations)
    }

    private fun plan(index: Int, level: DjLevel, energy: Int, move: CraftMove): TransitionPlanV1 {
        val bold = move != CraftMove.MARRIED
        return TransitionPlanV1(
            planId = "plan-$index", generation = index.toLong(), outTrackId = "out-$index", inTrackId = "in-$index",
            djLevel = level, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 100_000L,
            frozenEntryMs = 0L, swapDownbeatMs = 116_000L, overlapDurationMs = 16_000L,
            barDurationMs = 1_000L, recipeId = if (bold) move.name else "S2", recipeName = move.name,
            mixEnergy = energy,
            choreography = Vc108Choreography(
                technique = if (bold) DjTechnique.RISER_BUILD_DROP else DjTechnique.PHRASE_BLEND,
                beatMatched = true, bassSwap = true, outgoingLoopStartSec = if (bold) 90.0 else null,
                craft = CraftBlend(move = move, teaseBars = 8, carryBars = 8),
            ),
        )
    }

    private fun feedback(
        profile: ContextProfile,
        nowMs: Long,
        index: Int,
        plan: TransitionPlanV1,
        outcome: ContextOutcome,
    ) = ContextFeedback(
        profileId = profile.profileId, resetEpoch = profile.resetEpoch, transitionKey = "transition-$index",
        sessionId = "craft8-simulation", origin = FeedbackOrigin.PRODUCTION, createdAtMs = nowMs,
        pairKey = "${plan.outTrackId}->${plan.inTrackId}", planId = plan.planId, generation = plan.generation,
        playerEpoch = 1L, recipeId = plan.recipeId, outFingerprint = "out-$index", inFingerprint = "in-$index",
        energy = plan.mixEnergy, route = "SIMULATION", context = TransitionContext(),
        frozenPlanJson = "{}", frozenScriptJson = null, outcome = outcome, mixFeatures = TasteShape.features(plan),
    )
}
