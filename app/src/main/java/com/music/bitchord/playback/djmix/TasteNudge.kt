package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.learning.TasteModel
import com.music.bitchord.djmix.core.learning.TasteShape
import com.music.bitchord.djmix.core.learning.TasteSignal
import com.music.bitchord.playback.smart.AutomixRankingNudge

/**
 * Explicit receipt-sheet nudges are stored in [TasteModel]'s existing bounded weight map under
 * dedicated keys, so the core model stays unchanged until B1's ranking upgrade. They only bias
 * the post-firewall ranker's [TasteShape] weights; they never enter recipe selection, catalog
 * filtering, recipe compilation or [com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard].
 */
internal fun AutomixRankingNudge.tasteKey(): String = when (this) {
    AutomixRankingNudge.SHORTER_BLENDS -> "nudge_shorter_blends"
    AutomixRankingNudge.MORE_SUBTLE -> "nudge_more_subtle"
}

private fun AutomixRankingNudge.direction(): DoubleArray = when (this) {
    // Feature order follows TasteShape.DIMENSION_NAMES (overlapLength first).
    AutomixRankingNudge.SHORTER_BLENDS -> doubleArrayOf(-1.0, 0.0, 0.0, 0.0, 0.0, 0.0)
    AutomixRankingNudge.MORE_SUBTLE -> doubleArrayOf(-0.5, -0.5, -1.0, 0.0, 0.0, -0.75)
}

fun TasteModel.rankingNudgeStrength(nudge: AutomixRankingNudge): Double =
    (-(recipeWeights()[nudge.tasteKey()] ?: 0.0)).coerceIn(0.0, -TasteModel.MIN_WEIGHT)

fun TasteModel.applyRankingNudge(nudge: AutomixRankingNudge): Double {
    applySignal(TasteSignal.ExplicitThumbsDown, nudge.tasteKey())
    return rankingNudgeStrength(nudge)
}

fun TasteModel.rankingNudgeShape(): List<Double>? {
    val strengths = AutomixRankingNudge.entries.associateWith { rankingNudgeStrength(it) }
    if (strengths.values.all { it <= 0.0 }) return null
    val out = DoubleArray(TasteShape.FEATURE_COUNT)
    for ((nudge, strength) in strengths) {
        if (strength <= 0.0) continue
        val direction = nudge.direction()
        for (i in 0 until TasteShape.FEATURE_COUNT) out[i] += direction[i] * strength
    }
    return out.map { it.coerceIn(-TasteShape.WEIGHT_CAP, TasteShape.WEIGHT_CAP) }
}

internal object RankingNudgeShape {
    fun combined(base: List<Double>?, nudge: List<Double>?): List<Double>? = when {
        base == null -> nudge?.takeUnless { TasteShape.isNeutral(it) }
        nudge == null -> base
        base.size != TasteShape.FEATURE_COUNT || nudge.size != TasteShape.FEATURE_COUNT -> base
        else -> List(TasteShape.FEATURE_COUNT) { i ->
            (base[i] + nudge[i]).coerceIn(-TasteShape.WEIGHT_CAP, TasteShape.WEIGHT_CAP)
        }
    }
}
