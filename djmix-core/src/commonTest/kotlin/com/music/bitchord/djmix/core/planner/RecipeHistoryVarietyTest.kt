package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.test.Test
import kotlin.test.assertEquals

class RecipeHistoryVarietyTest {
    private fun candidate(
        id: String, fit: Double, phrase: Double = .85, confirmedLongBlend: Boolean = false,
        floor: Boolean = false,
    ): Pair<TransitionPlanV1, MaestroJointRanker.CandidateScore> {
        val p = TransitionPlanV1(
            planId = id, generation = 1, outTrackId = "out", inTrackId = "in", djLevel = DjLevel.CLUB,
            geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 164_000, frozenEntryMs = 0,
            swapDownbeatMs = 172_000, overlapDurationMs = 16_000, barDurationMs = 2_000,
            recipeId = id, recipeName = id, isFloor = floor,
        )
        return p to MaestroJointRanker.CandidateScore(fit, fit, mapOf(
            "phrase" to phrase,
            "defaultLongBlend" to if (confirmedLongBlend) 1.0 else 0.0,
        ))
    }

    @Test
    fun recentRecipeOnlyYieldsToANearFitWhenCreativeDepthAsksForVariety() {
        val repeat = candidate("S2", .937)
        val fresh = candidate("C2", .892)
        val entries = listOf(repeat, fresh)
        assertEquals(listOf(fresh), MaestroJointRanker.avoidRecentRecipes(entries, setOf("S2"), 100))
        assertEquals(entries, MaestroJointRanker.avoidRecentRecipes(entries, setOf("S2"), 50))
        assertEquals(entries, MaestroJointRanker.avoidRecentRecipes(entries, emptySet(), 100))
    }

    @Test
    fun keepsABetterOrConfirmedSustainedBlendEvenAtHighCreativeDepth() {
        val fresh = candidate("C2", .892)
        for (repeat in listOf(candidate("S2", .937, confirmedLongBlend = true), candidate("S2", .971))) {
            val entries = listOf(repeat, fresh)
            assertEquals(entries, MaestroJointRanker.avoidRecentRecipes(entries, setOf("S2"), 100))
        }
    }

    @Test
    fun weakerBoundariesAndFallbackCannotEarnAHistoryPromotion() {
        val repeat = candidate("S2", .937)
        for (fresh in listOf(candidate("C2", .933, phrase = .45), candidate("S5", .936, floor = true))) {
            val entries = listOf(repeat, fresh)
            assertEquals(entries, MaestroJointRanker.avoidRecentRecipes(entries, setOf("S2"), 100))
        }
        val onlyExecutable = listOf(repeat)
        assertEquals(onlyExecutable, MaestroJointRanker.avoidRecentRecipes(onlyExecutable, setOf("S2"), 100))
    }
}
