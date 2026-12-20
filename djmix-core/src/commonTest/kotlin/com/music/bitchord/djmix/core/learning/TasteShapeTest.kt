package com.music.bitchord.djmix.core.learning

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TasteShapeTest {
    private val now = 100L * 86_400_000L
    private val profile = ContextProfile("production", 0, 2)
    private var key = 0
    private fun row(signal: Double, features: List<Double>, ageDays: Double = 0.0) = ContextFeedback(
        profileId = profile.profileId, resetEpoch = profile.resetEpoch, transitionKey = "row-${key++}",
        sessionId = "session", origin = FeedbackOrigin.PRODUCTION, createdAtMs = now - (ageDays * 86_400_000L).toLong(),
        pairKey = "a->b", planId = "plan", generation = 1, playerEpoch = 1, recipeId = "S1",
        outFingerprint = null, inFingerprint = null, energy = 50, route = "test",
        context = TransitionContext(), frozenPlanJson = "{}", frozenScriptJson = null,
        outcome = when {
            signal == -1.0 -> ContextOutcome(earlySkipAtMs = 1)
            signal == 0.25 -> ContextOutcome(playedThroughAtMs = 1)
            else -> ContextOutcome(explicit = signal.toInt())
        },
        mixFeatures = features,
    )

    @Test fun noRowsAndOldRowsAreNeutral() {
        assertEquals(List(6) { 0.0 }, TasteShape.weights(emptyList(), profile, now))
        val old = row(-1.0, emptyList())
        assertEquals(List(6) { 0.0 }, TasteShape.weights(listOf(old), profile, now))
        assertEquals(0.0, TasteShape.adjustment(null, List(6) { 1.0 }))
        assertEquals(0.0, TasteShape.adjustment(List(6) { 0.0 }, List(6) { 1.0 }))
        assertEquals(2.5, TasteShape.adjustedTotal(2.5, null, List(6) { 1.0 }))
    }

    @Test fun weightsArePriorPulledAndClampedBothWays() {
        val single = TasteShape.weights(listOf(row(-1.0, List(6) { 1.0 })), profile, now)
        assertEquals(-1.0 / 9.0, single[0], 1e-12)
        val negatives = List(1000) { row(-1.0, List(6) { 1.0 }) }
        assertEquals(-TasteShape.WEIGHT_CAP, TasteShape.weights(negatives, profile, now)[0], 0.0)
        val positive = List(100) { row(0.25, List(6) { 1.0 }) }
        assertEquals(TasteShape.WEIGHT_CAP, TasteShape.weights(positive, profile, now)[0], 0.0)
    }

    @Test fun decayHalvesEveryFourteenDays() {
        val f = listOf(1.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val fresh = TasteShape.weights(listOf(row(1.0, f, ageDays = 0.0)), profile, now)[0]
        val half = TasteShape.weights(listOf(row(1.0, f, ageDays = 14.0)), profile, now)[0]
        val quarter = TasteShape.weights(listOf(row(1.0, f, ageDays = 28.0)), profile, now)[0]
        assertEquals(1.0 / 9.0, fresh, 1e-12)
        assertEquals(0.5 / 8.5, half, 1e-12)
        assertEquals(0.25 / 8.25, quarter, 1e-12)
        assertTrue(fresh > half && half > quarter)
    }

    @Test fun adjustmentIsCappedAtFifteenPercent() {
        assertEquals(0.15, TasteShape.adjustment(List(6) { 0.35 }, List(6) { 1.0 }), 0.0)
        assertEquals(-0.15, TasteShape.adjustment(List(6) { -0.35 }, List(6) { 1.0 }), 0.0)
        assertEquals(0.021, TasteShape.adjustment(List(6) { 0.01 }, List(6) { 1.0 }), 1e-12)
        assertEquals(0.0, TasteShape.adjustment(List(6) { 0.35 }, List(6) { i -> if (i % 2 == 0) 1.0 else -1.0 }), 0.0)
    }

    @Test fun adjustmentOnlyReordersAndKeepsStableTies() {
        val weights = listOf(0.0, 0.3, 0.0, 0.0, 0.0, 0.0)
        val featuresA = List(6) { 0.0 }
        val featuresB = listOf(0.0, 1.0, 0.0, 0.0, 0.0, 0.0)
        val entries = listOf(Triple("a", 1.0, featuresA), Triple("b", 0.95, featuresB))
        val adjusted = entries.map { (id, total, f) -> Triple(id, TasteShape.adjustedTotal(total, weights, f), f) }
        val ordered = adjusted.sortedWith(compareByDescending { it.second })
        assertEquals(entries.map { it.first }.toSet(), ordered.map { it.first }.toSet())
        assertEquals(listOf("b", "a"), ordered.map { it.first })
        assertEquals(1.0, adjusted[0].second, 0.0)
        assertEquals(0.95 * 1.105, adjusted[1].second, 1e-12)
        val tied = listOf("x" to 1.0, "y" to 1.0).sortedWith(compareByDescending { it.second })
        assertEquals(listOf("x", "y"), tied.map { it.first })
    }
}
