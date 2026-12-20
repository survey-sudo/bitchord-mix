package com.music.bitchord.djmix.core.learning

import com.music.bitchord.djmix.core.contracts.MIX_MAX_STRETCH
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import kotlin.math.abs
import kotlin.math.pow

/** Pure six-feature mix-shape learner: skips and playthroughs teach a gentle, bounded ranking nudge. */
object TasteShape {
    const val FEATURE_COUNT = 6
    const val WEIGHT_CAP = 0.35
    const val HALF_LIFE_DAYS = 14.0
    const val ADJUSTMENT_SCALE = 0.35
    const val ADJUSTMENT_CAP = 0.15
    private const val PRIOR_STRENGTH = 8.0
    private const val DAY_MS = 86_400_000.0

    /** Features from the frozen plan: overlap, loop, wet FX, tempo bend, vocal overlap, arrival lift. */
    fun features(plan: TransitionPlanV1): List<Double> {
        val move = plan.choreography
        val bars = plan.scoreParts["overlapBars"]?.takeIf { it.isFinite() }
            ?: if (plan.barDurationMs > 0) plan.overlapDurationMs.toDouble() / plan.barDurationMs else Double.NaN
        val overlap = if (bars.isFinite()) ((bars - 8.0) / 8.0).coerceIn(-1.0, 1.0) else 0.0
        val loop = if (move == null) 0.0 else if (
            move.outgoingLoopStartSec != null || move.incomingLoopStartSec != null ||
                move.splitTimelineLoopCarry || move.bedCarry != null
        ) 1.0 else -1.0
        val wet = if (move == null) 0.0 else if (move.harmonicWash) 1.0 else {
            val db = move.wetReturnDb
            if (db.isFinite()) (db / -6.0).coerceIn(-1.0, 1.0) else 0.0
        }
        val tempo = if (move == null) 0.0 else {
            val glide = move.tempoGlide
            val stretch = maxOf(
                abs(move.outgoingRate - 1.0), abs(move.incomingRate - 1.0),
                glide?.let { maxOf(abs(it.outgoingRate - 1.0), abs(it.incomingRate - 1.0)) } ?: 0.0,
            )
            if (stretch.isFinite()) ((stretch / MIX_MAX_STRETCH).coerceIn(0.0, 1.0) * 2.0 - 1.0) else 0.0
        }
        val vocal = plan.scoreParts["dualVocalClashSec"]?.takeIf { it.isFinite() }?.let {
            ((it / 2.5).coerceIn(0.0, 1.0) * 2.0 - 1.0)
        } ?: if (move == null) 0.0 else when {
            move.hardVocalCut || move.outgoingVocalMuteMs != null -> -1.0
            move.requiresVocalStem || move.vocalFinishOffsetMs != null -> 1.0
            else -> 0.0
        }
        val lift = plan.recipeParams[MusicalEventAlignment.ARRIVAL_LIFT_DB]
        val arrival = if (lift != null && lift.isFinite()) (lift / 12.0).coerceIn(-1.0, 1.0) else 0.0
        return listOf(overlap, loop, wet, tempo, vocal, arrival)
    }

    /** Decayed, prior-pulled weights from compatible production rows; old rows without features are ignored. */
    fun weights(rows: List<ContextFeedback>, profile: ContextProfile, nowMs: Long): List<Double> {
        val numerator = DoubleArray(FEATURE_COUNT)
        var denominator = PRIOR_STRENGTH
        for (row in rows) {
            if (!row.compatible(profile, nowMs)) continue
            val features = row.mixFeatures
            if (features.size != FEATURE_COUNT) continue
            val signal = row.outcome.value
            if (!signal.isFinite() || signal == 0.0) continue
            val ageDays = (nowMs - row.createdAtMs).toDouble() / DAY_MS
            if (ageDays < 0.0) continue
            val decay = 0.5.pow(ageDays / HALF_LIFE_DAYS)
            if (!decay.isFinite() || decay <= 0.0) continue
            denominator += abs(signal) * decay
            for (i in 0 until FEATURE_COUNT) {
                val feature = features[i].takeIf { it.isFinite() }?.coerceIn(-1.0, 1.0) ?: 0.0
                numerator[i] += signal * feature * decay
            }
        }
        return List(FEATURE_COUNT) { i -> (numerator[i] / denominator).coerceIn(-WEIGHT_CAP, WEIGHT_CAP) }
    }

    fun isNeutral(weights: List<Double>?): Boolean = weights == null || weights.size != FEATURE_COUNT ||
        weights.all { !it.isFinite() || it == 0.0 }

    fun adjustment(weights: List<Double>?, features: List<Double>): Double {
        if (isNeutral(weights) || features.size != FEATURE_COUNT) return 0.0
        var dot = 0.0
        for (i in 0 until FEATURE_COUNT) {
            val w = weights!![i]
            val f = features[i]
            if (!w.isFinite() || !f.isFinite()) return 0.0
            dot += w * f
        }
        return (ADJUSTMENT_SCALE * dot).coerceIn(-ADJUSTMENT_CAP, ADJUSTMENT_CAP)
    }

    fun adjustedTotal(total: Double, weights: List<Double>?, features: List<Double>): Double =
        total * (1.0 + adjustment(weights, features))
}
