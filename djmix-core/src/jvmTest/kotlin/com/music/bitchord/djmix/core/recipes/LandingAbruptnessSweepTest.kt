package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.test.Test

/**
 * Sweeps every DJ technique's authored curves for sudden steps — the "ZAP" the owner hears.
 * A lane is abrupt when it moves more than [MAX_DB_PER_10MS] within 10 ms anywhere except the
 * incoming deck's own drop attack. Prints a report; fails only when [ENFORCE] is set.
 */
class LandingAbruptnessSweepTest {
    private val barMs = 2_000L // 120 BPM

    private fun plan(technique: DjTechnique, level: DjLevel) = TransitionPlanV1(
        planId = "sweep", generation = 1, outTrackId = "a", inTrackId = "b", djLevel = level,
        geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 120_000, frozenEntryMs = 0,
        swapDownbeatMs = 120_000 + 12 * barMs, overlapDurationMs = 16 * barMs, barDurationMs = barMs,
        recipeId = "sweep", recipeName = "sweep", recipeParams = mapOf("clubEngine" to 1.0),
        choreography = Vc108Choreography(technique, beatMatched = true),
    )

    private data class Lane(val name: String, val times: List<Double>, val values: List<Float>, val log: Boolean)

    private fun lanes(curves: ClubEngineCurves): List<Lane> = DeckTarget.entries.flatMap { deck ->
        val d = deck.name
        buildList {
            curves.fader(deck).let { add(Lane("$d.GAIN", it.timesSec, it.values, false)) }
            curves.rackLanes(deck).forEach { add(Lane("$d.${it.kind}", it.timesSec, it.values, false)) }
            curves.filterLane(deck)?.let { add(Lane("$d.${it.kind}", it.timesSec, it.values, true)) }
            if (deck == DeckTarget.IN) curves.incomingLandingSend(curves.tailEnd)?.let {
                add(Lane("$d.${it.kind}", it.timesSec, it.values, false))
            }
            curves.stemShuffle(deck).forEach { add(Lane("$d.${it.kind}", it.timesSec, it.values, false)) }
            curves.drumTrade(deck)?.let { add(Lane("$d.DRUM_TRADE", it.timesSec, it.values, false)) }
            curves.creativeFxLanes().filter { it.deck == deck }.forEach {
                add(Lane("$d.${it.kind}", it.timesSec, it.values, false))
            }
        }
    }

    private fun valueAt(l: Lane, t: Double): Double {
        val ts = l.times
        if (t <= ts.first()) return l.values.first().toDouble()
        if (t >= ts.last()) return l.values.last().toDouble()
        val i = ts.indexOfLast { it <= t }.coerceAtMost(ts.lastIndex - 1)
        val span = (ts[i + 1] - ts[i]).takeIf { it > 0 } ?: return l.values[i + 1].toDouble()
        val u = (t - ts[i]) / span
        val a = l.values[i].toDouble(); val b = l.values[i + 1].toDouble()
        return if (l.log && a > 0 && b > 0) a * Math.pow(b / a, u) else a + (b - a) * u
    }

    /** Largest change within any 10 ms step: audible lane gain (floor -18 dB), octaves x6 for filters. */
    private fun worstStep(l: Lane, floor: Double = .126, attack: ClosedFloatingPointRange<Double>? = null): Pair<Double, Double> {
        var worst = 0.0; var at = 0.0
        var t = l.times.first() - 0.01
        val end = l.times.last() + 0.01
        fun db(v: Double) = 20 * log10(max(v, floor))
        while (t < end) {
            if (attack != null && t < attack.endInclusive && t + .01 > attack.start) {
                t += .002
                continue
            }
            val a = valueAt(l, t); val b = valueAt(l, t + 0.01)
            val step = if (l.log) abs(log10(max(b, 1.0) / max(a, 1.0)) / log10(2.0)) * 6.0 else abs(db(b) - db(a))
            if (step > worst) { worst = step; at = t }
            t += 0.002
        }
        return worst to at
    }

    @Test
    fun sweepAllTechniques() {
        val report = StringBuilder()
        var offenders = 0
        for (level in DjLevel.entries) for (technique in DjTechnique.entries) {
            val p = plan(technique, level)
            val curves = ClubEngineCurves(p, p.choreography!!)
            val strike = (p.swapDownbeatMs - p.frozenExitMs) / 1000.0
            val bad = lanes(curves).mapNotNull { lane ->
                val isArrival = curves.dropArrival || technique.signatureMove == DjTechnique.HOOK_INTERPOLATION_TEASE
                val attack = (curves.arrivalStart..strike).takeIf { isArrival &&
                    (lane.name.endsWith(".GAIN") || lane.name.endsWith(".LR4_LOW_GAIN")) }
                val (step, at) = worstStep(lane, attack = attack)
                val foregroundStep = if (lane.log) 0.0 else worstStep(lane, floor = .40, attack = attack).first
                when {
                    step > MAX_DB_PER_10MS -> "${lane.name} ${"%.1f".format(step)}dB/10ms @${"%.2f".format(at)}s"
                    foregroundStep > 3.0 -> "${lane.name} ${"%.1f".format(foregroundStep)}dB/10ms above −8dB"
                    else -> null
                }
            }
            if (bad.isNotEmpty()) {
                offenders++
                report.appendLine("$level $technique (strike ${"%.2f".format(strike)}s): ${bad.joinToString("; ")}")
            }
        }
        println("=== Landing abruptness sweep: $offenders technique/level combos with steps > $MAX_DB_PER_10MS dB/10ms ===")
        println(report)
        if (ENFORCE) check(offenders == 0) { report.toString() }
    }

    private companion object {
        const val MAX_DB_PER_10MS = 6.0
        const val ENFORCE = true
    }
}
