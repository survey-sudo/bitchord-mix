package com.music.bitchord.djmix.core.learning

import com.music.bitchord.djmix.core.contracts.MIX_MAX_STRETCH
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import kotlin.math.abs
import kotlin.math.pow

/**
 * Pure six-feature mix-shape learner: skips and playthroughs teach a gentle, bounded ranking nudge.
 *
 * Two derivations share one bounded feature space:
 * - [weights] is the original prior-pulled batch estimator over stored rows.
 * - [stepped] / [onlineWeights] implement the §4.2 online preference vector
 *   `θ ∈ ℝ⁶`: 14-day exponential decay, then a damped step
 *   `θ_k ← clamp(θ_k + 0.06·r·x_k·(1 − 0.5·|θ_k| / 0.35), −0.35, +0.35)`.
 * Both clamp every weight to `±[WEIGHT_CAP]`; [adjustment] further caps the
 * applied ranking shift at `±[ADJUSTMENT_CAP]`, so taste reorders comparable
 * mixes only and never changes legality.
 */
object TasteShape {
    const val FEATURE_COUNT = 6
    const val WEIGHT_CAP = 0.35
    const val HALF_LIFE_DAYS = 14.0
    const val ADJUSTMENT_SCALE = 0.35
    const val ADJUSTMENT_CAP = 0.15

    /** Online step size η for [stepped] (§4.2). */
    const val STEP_SIZE = 0.06

    /**
     * Canonical §4.2 dimension names, aligned index-for-index with [features]
     * and with the θ vector used by [stepped] / [onlineWeights]. The frozen-plan
     * signal currently feeding each dimension is noted in [features].
     */
    val DIMENSION_NAMES: List<String> = listOf(
        "overlapLength",
        "filterSweepDepth",
        "stemSurgeryRate",
        "tempoBendBoldness",
        "echoTailRate",
        "energyJump",
    )
    const val IDX_OVERLAP_LENGTH = 0
    const val IDX_FILTER_SWEEP_DEPTH = 1
    const val IDX_STEM_SURGERY_RATE = 2
    const val IDX_TEMPO_BEND_BOLDNESS = 3
    const val IDX_ECHO_TAIL_RATE = 4
    const val IDX_ENERGY_JUMP = 5

    private const val PRIOR_STRENGTH = 8.0
    private const val DAY_MS = 86_400_000.0

    /**
     * Features from the frozen plan, in [DIMENSION_NAMES] order: overlapLength=
     * overlap bars, filterSweepDepth=loop-carry editorial signal, stemSurgeryRate=
     * wet-return/wash depth, tempoBendBoldness=tempo stretch, echoTailRate=vocal-
     * overlap handling, energyJump=arrival lift. Extraction is unchanged from the
     * batch estimator so stored `mixFeatures` rows stay comparable.
     */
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

    /** Exponential decay factor `0.5^(Δt / [HALF_LIFE_DAYS])`; non-positive/non-finite gaps never decay. */
    fun decayFactor(elapsedDays: Double): Double =
        if (!elapsedDays.isFinite() || elapsedDays <= 0.0) 1.0 else 0.5.pow(elapsedDays / HALF_LIFE_DAYS)

    /** [theta] decayed by [elapsedDays] and clamped to `±[WEIGHT_CAP]`; wrong-size/non-finite input reads as neutral. */
    fun decayed(theta: List<Double>, elapsedDays: Double): List<Double> {
        if (theta.size != FEATURE_COUNT) return List(FEATURE_COUNT) { 0.0 }
        val factor = decayFactor(elapsedDays)
        return List(FEATURE_COUNT) { i ->
            (theta[i].takeIf { it.isFinite() } ?: 0.0).let { (it * factor).coerceIn(-WEIGHT_CAP, WEIGHT_CAP) }
        }
    }

    /**
     * One §4.2 online update: decay [theta] by [elapsedDays], then per dimension
     * `θ_k ← clamp(θ_k + [STEP_SIZE]·r·x_k·(1 − 0.5·|θ_k| / [WEIGHT_CAP]), −[WEIGHT_CAP], +[WEIGHT_CAP])`
     * with reward `r` and features `x ∈ [−1, 1]^6`. A wrong-size feature vector or a
     * non-finite reward applies decay only; non-finite features read as `0.0`.
     */
    fun stepped(theta: List<Double>, reward: Double, features: List<Double>, elapsedDays: Double): List<Double> {
        val decayedTheta = decayed(theta, elapsedDays)
        if (features.size != FEATURE_COUNT || !reward.isFinite()) return decayedTheta
        val r = reward.coerceIn(-1.0, 1.0)
        return List(FEATURE_COUNT) { i ->
            val current = decayedTheta[i]
            val x = (features[i].takeIf { it.isFinite() } ?: 0.0).coerceIn(-1.0, 1.0)
            val damping = 1.0 - 0.5 * abs(current) / WEIGHT_CAP
            (current + STEP_SIZE * r * x * damping).coerceIn(-WEIGHT_CAP, WEIGHT_CAP)
        }
    }

    /**
     * Online θ folded chronologically over compatible stored rows: each row's
     * attributed reward (`ContextOutcome.value`) steps θ after decaying by the gap
     * since the previous attributed row, with a final decay to [nowMs]. Rowless,
     * zero-signal, and featureless histories stay neutral, matching [weights]
     * admission (compatible profile, 90-day retention, finite non-`0.0` signal).
     */
    fun onlineWeights(rows: List<ContextFeedback>, profile: ContextProfile, nowMs: Long): List<Double> {
        val attributed = rows.filter { row ->
            row.compatible(profile, nowMs) && row.mixFeatures.size == FEATURE_COUNT &&
                row.outcome.value.isFinite() && row.outcome.value != 0.0
        }.sortedBy(ContextFeedback::createdAtMs)
        var theta = List(FEATURE_COUNT) { 0.0 }
        var lastMs: Long? = null
        for (row in attributed) {
            val gapDays = lastMs?.let { (row.createdAtMs - it).toDouble() / DAY_MS } ?: 0.0
            theta = stepped(theta, row.outcome.value, row.mixFeatures, gapDays)
            lastMs = row.createdAtMs
        }
        val last = lastMs ?: return theta
        return decayed(theta, (nowMs - last).toDouble() / DAY_MS)
    }
}
