package com.music.bitchord.djmix.core.learning

import kotlin.math.abs
import kotlin.math.sqrt

/** Dormant pure stage: caller supplies the FULL neutral executable list, after existing variety policy. */
object ContextPersonalizer {
    const val BAND = .010
    const val CAP = .005
    data class Candidate(
        val id: String, val musical: Double, val context: TransitionContext,
        val outPhraseBeat: Double, val inLandmarkBeat: Double,
        val sourceClass: String, val failedAdvisories: Set<String> = emptySet(),
        val executable: Boolean = true, val readinessKnown: Boolean = true, val floor: Boolean = false,
    )
    data class Support(val weight: Double, val effectiveCount: Double, val explicitCount: Int,
        val pairs: Int, val sessions: Int, val low: Double, val high: Double, val mean: Double)
    data class Result(val ranking: List<Candidate>, val taste: Map<String, Double>, val reason: String,
        val neutralWinnerId: String?, val bandIds: List<String>, val support: Map<String, Support> = emptyMap())

    fun personalize(neutral: List<Candidate>, feedback: List<ContextFeedback>, profile: ContextProfile, nowMs: Long,
        enabled: Boolean = false): Result {
        val b = neutral.firstOrNull()
        fun abstain(reason: String, band: List<String> = emptyList()) = Result(neutral,
            neutral.associate { it.id to 0.0 }, reason, b?.id, band)
        if (!enabled) return abstain("disabled")
        if (b == null || !b.musical.isFinite() || b.floor || !b.executable || !b.readinessKnown) return abstain("unknown_context")
        val band = neutral.filter { c ->
            val margin = b.musical - c.musical
            c.musical.isFinite() && margin >= 0 && margin <= BAND && !c.floor && c.executable && c.readinessKnown &&
                c.sourceClass == b.sourceClass && c.sourceClass.isNotBlank() &&
                abs(c.outPhraseBeat - b.outPhraseBeat) <= 1 && abs(c.inLandmarkBeat - b.inLandmarkBeat) <= 1 &&
                c.failedAdvisories.all { it in b.failedAdvisories }
        }
        val ids = band.map { it.id }
        if (band.size < 2) return abstain("outside_band", ids)
        if (band.any { !it.context.complete() }) return abstain("unknown_context", ids)
        val records = feedback.filter { it.rankable(profile, nowMs) }.distinctBy { it.transitionKey }
            .distinctBy { listOf(it.sessionId, it.playerEpoch.toString(), it.generation.toString(), it.planId) }
        val support = linkedMapOf<String, Support>()
        for (c in band) {
            val neighbors = records.filter { it.outcome.weight > 0 && it.context.matches(c.context) }
            val w = neighbors.sumOf { it.outcome.weight }
            val squares = neighbors.sumOf { it.outcome.weight * it.outcome.weight }
            val effective = if (squares > 0) w * w / squares else 0.0
            val explicit = neighbors.count { it.outcome.explicit != null && it.outcome.explicit != 0 }
            val pairs = neighbors.map { it.pairKey }.distinct().size
            val sessions = neighbors.map { it.sessionId }.distinct().size
            if (w < 12 || effective < 12 || explicit < 6 || pairs < 4 || sessions < 3 ||
                neighbors.groupBy { it.pairKey }.values.any { group -> group.sumOf { it.outcome.weight } > .25 * w })
                return abstain("sparse", ids)
            val positive = neighbors.filter { it.outcome.value > 0 }.sumOf { it.outcome.weight }
            val p = positive / w
            if (maxOf(p, 1 - p) < .8) return abstain("contradictory", ids)
            val z2 = 1.96 * 1.96
            val center = (p + z2 / (2 * effective)) / (1 + z2 / effective)
            val radius = 1.96 * sqrt(p * (1 - p) / effective + z2 / (4 * effective * effective)) / (1 + z2 / effective)
            val low = center - radius; val high = center + radius
            if (low <= .5 && high >= .5) return abstain("contradictory", ids)
            support[c.id] = Support(w, effective, explicit, pairs, sessions, low, high, 2 * p - 1)
        }
        val base = support[b.id] ?: return abstain("unknown_context", ids)
        val tastes = band.associate { it.id to (CAP * support.getValue(it.id).mean).coerceIn(-CAP, CAP) }
        // Require an independently supported challenger that can actually beat the neutral winner.
        val challenger = band.drop(1).any { c ->
            val s = support.getValue(c.id)
            s.low > base.high && c.musical + tastes.getValue(c.id) > b.musical + tastes.getValue(b.id)
        }
        if (!challenger) return abstain("uncertain", ids)
        // Every comparison that changes order must have disjoint outcome intervals.
        val ordered = band.sortedByDescending { it.musical + tastes.getValue(it.id) }
        for (i in band.indices) for (k in i + 1 until band.size) {
            if (ordered.indexOf(band[k]) < ordered.indexOf(band[i])) {
                if (support.getValue(band[k].id).low <= support.getValue(band[i].id).high) return abstain("uncertain", ids)
            }
        }
        val iterator = ordered.iterator()
        return Result(neutral.map { if (it.id in ids) iterator.next() else it },
            neutral.associate { it.id to (tastes[it.id] ?: 0.0) }, "applied", b.id, ids, support)
    }
}
