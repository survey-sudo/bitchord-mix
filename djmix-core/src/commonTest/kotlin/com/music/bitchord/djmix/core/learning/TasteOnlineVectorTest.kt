package com.music.bitchord.djmix.core.learning

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §4.2 online θ: decay-then-damped-step, saturation, 14-day half-life, ±15% cap. */
class TasteOnlineVectorTest {
    private val now = 100L * 86_400_000L
    private val profile = ContextProfile("production", 0, 2)
    private val ones = List(TasteShape.FEATURE_COUNT) { 1.0 }
    private var key = 0

    private fun row(createdAtMs: Long, signal: Double, features: List<Double>) = ContextFeedback(
        profileId = profile.profileId, resetEpoch = profile.resetEpoch, transitionKey = "row-${key++}",
        sessionId = "session", origin = FeedbackOrigin.PRODUCTION, createdAtMs = createdAtMs,
        pairKey = "a->b", planId = "plan", generation = 1, playerEpoch = 1, recipeId = "S1",
        outFingerprint = null, inFingerprint = null, energy = 50, route = "test",
        context = TransitionContext(), frozenPlanJson = "{}", frozenScriptJson = null,
        outcome = when {
            signal == -1.0 -> ContextOutcome(earlySkipAtMs = 1)
            signal == 0.25 -> ContextOutcome(playedThroughAtMs = 1)
            signal == 0.0 -> ContextOutcome()
            else -> ContextOutcome(explicit = signal.toInt())
        },
        mixFeatures = features,
    )

    @Test fun dimensionsAreTheSixSpecNames() {
        assertEquals(6, TasteShape.FEATURE_COUNT)
        assertEquals(
            listOf(
                "overlapLength", "filterSweepDepth", "stemSurgeryRate",
                "tempoBendBoldness", "echoTailRate", "energyJump",
            ),
            TasteShape.DIMENSION_NAMES,
        )
        assertEquals(0.06, TasteShape.STEP_SIZE, 0.0)
        assertEquals(14.0, TasteShape.HALF_LIFE_DAYS, 0.0)
    }

    @Test fun thirtyAdversarialSkipsSaturateAtMinus035AndNeverExceedBounds() {
        var theta = List(TasteShape.FEATURE_COUNT) { 0.0 }
        repeat(30) {
            theta = TasteShape.stepped(theta, -1.0, ones, elapsedDays = 0.0)
            assertTrue(theta.all { it in -TasteShape.WEIGHT_CAP..TasteShape.WEIGHT_CAP }, "unbounded θ: $theta")
        }
        assertEquals(List(TasteShape.FEATURE_COUNT) { -0.35 }, theta)
    }

    @Test fun firstStepsMatchTheSpecEquationExactly() {
        val zeros = List(TasteShape.FEATURE_COUNT) { 0.0 }
        val step1 = TasteShape.stepped(zeros, -1.0, ones, elapsedDays = 0.0)
        assertEquals(-0.06, step1[0], 1e-12)
        // θ₂ = −0.06 + 0.06·(−1)·1·(1 − 0.5·0.06/0.35)
        val step2 = TasteShape.stepped(step1, -1.0, ones, elapsedDays = 0.0)
        assertEquals(-0.11485714285714285, step2[0], 1e-12)
    }

    @Test fun fourteenIdleDaysDecayMinus035ToMinus0175() {
        val saturated = List(TasteShape.FEATURE_COUNT) { -0.35 }
        assertEquals(List(TasteShape.FEATURE_COUNT) { -0.175 }, TasteShape.decayed(saturated, 14.0))
        assertEquals(-0.175, TasteShape.stepped(saturated, 0.0, ones, elapsedDays = 14.0)[0], 1e-12)
        assertEquals(-0.0875, TasteShape.decayed(saturated, 28.0)[0], 1e-12)
        // Decay precedes the step: −0.35 →(14d)→ −0.175 →(+0.25 clean reward)→ −0.175 + 0.06·0.25·(1−0.25)
        val rewarded = TasteShape.stepped(saturated, 0.25, ones, elapsedDays = 14.0)
        assertEquals(-0.16375, rewarded[0], 1e-12)
    }

    @Test fun tasteModelThetaSaturatesDecaysAndResetRestoresNeutral() {
        val model = TasteModel()
        val t0 = 1_000_000L
        repeat(30) { assertTrue(model.applyTransitionReward(-1.0, ones, nowMs = t0)) }
        assertEquals(List(6) { -0.35 }, model.transitionWeights(t0))
        assertEquals(List(6) { -0.175 }, model.transitionWeights(t0 + 14L * 86_400_000L))
        assertEquals(-0.15, model.transitionAdjustment(ones, nowMs = t0), 0.0)

        model.learningEnabled = false
        assertEquals(List(6) { 0.0 }, model.transitionWeights(t0))
        assertEquals(0.0.toBits(), model.transitionAdjustment(ones, nowMs = t0).toBits())
        assertFalse(model.applyTransitionReward(-1.0, ones, nowMs = t0))

        model.learningEnabled = true
        val snapshot = model.snapshot()
        val restored = TasteModel()
        restored.restore(snapshot)
        assertEquals(List(6) { -0.35 }, restored.transitionWeights(t0))

        restored.reset()
        assertEquals(List(6) { 0.0 }, restored.transitionWeights(t0))
        assertEquals(0.0.toBits(), restored.transitionAdjustment(ones, nowMs = t0).toBits())
    }

    @Test fun tasteModelRejectsMalformedTransitionFeatures() {
        val model = TasteModel()
        assertFalse(model.applyTransitionReward(-1.0, List(5) { 1.0 }, nowMs = 0L))
        assertEquals(TasteSnapshot(), model.snapshot())
        assertTrue(model.applyTransitionReward(-1.0, ones, nowMs = 0L))
        assertEquals(-0.06, model.transitionWeights(0L)[0], 1e-12)
    }

    @Test fun onlineWeightsFoldsRowsChronologicallyWithDecayBetweenThem() {
        val day = 86_400_000L
        val older = row(createdAtMs = now - 14 * day, signal = -1.0, features = ones)
        val newer = row(createdAtMs = now, signal = -1.0, features = ones)
        // −0.06 at t−14d → decay to −0.03 → step −0.06·(1 − 0.5·0.03/0.35) ⇒ −0.0874285714…
        val folded = TasteShape.onlineWeights(listOf(newer, older), profile, now)
        assertEquals(-0.08742857142857142, folded[0], 1e-12)
        assertEquals(listOf(folded[0]), folded.distinct())

        assertEquals(-0.06, TasteShape.onlineWeights(listOf(newer), profile, now)[0], 1e-12)
        assertEquals(List(6) { 0.0 }, TasteShape.onlineWeights(emptyList(), profile, now))
        assertEquals(
            List(6) { 0.0 },
            TasteShape.onlineWeights(listOf(row(now, 0.0, ones)), profile, now),
        )
        // A lone 14-day-old skip has decayed to half its fresh step by now.
        assertEquals(-0.03, TasteShape.onlineWeights(listOf(older), profile, now)[0], 1e-12)
    }

    @Test fun adjustmentCapHoldsForEveryExtremeWeightFeatureCombination() {
        val weightValues = listOf(-TasteShape.WEIGHT_CAP, 0.0, TasteShape.WEIGHT_CAP)
        val featureValues = listOf(-1.0, 1.0)
        for (wCode in 0 until 729) {
            var remainder = wCode
            val weights = List(6) {
                val value = weightValues[remainder % 3]
                remainder /= 3
                value
            }
            for (fCode in 0 until 64) {
                val features = List(6) { i -> featureValues[(fCode shr i) and 1] }
                val adjustment = TasteShape.adjustment(weights, features)
                assertTrue(
                    adjustment in -TasteShape.ADJUSTMENT_CAP..TasteShape.ADJUSTMENT_CAP,
                    "cap breached: weights=$weights features=$features adjustment=$adjustment",
                )
            }
        }
    }
}
