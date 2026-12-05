package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.AudioRegionRef
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.StemRegionRef
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.test.Test

/**
 * Companion to [LandingAbruptnessSweepTest] for the JSON recipe catalog (S/C/F recipes compiled by
 * [RecipeInterpreter]): reports any envelope lane that moves more than 6 dB (or half an octave for
 * filters) within 10 ms, with and without stems. Fails on any offender.
 */
class RecipeCatalogAbruptnessSweepTest {
    private fun plan(level: DjLevel, recipeId: String) = TransitionPlanV1(
        planId = "sweep-$recipeId", generation = 1L, outTrackId = "a", inTrackId = "b", djLevel = level,
        geometry = TransitionGeometry.BRIDGE, frozenExitMs = 180_000L, frozenEntryMs = 164_000L,
        swapDownbeatMs = 180_000L + 8_000L, overlapDurationMs = 16_000L, barDurationMs = 2_000L,
        recipeId = recipeId, recipeName = recipeId, hasNoStemVariant = true,
    )

    private fun valueAt(l: EnvelopeLane, t: Double): Double {
        val ts = l.timesSec
        if (t <= ts.first()) return l.values.first().toDouble()
        if (t >= ts.last()) return l.values.last().toDouble()
        val i = ts.indexOfLast { it <= t }.coerceAtMost(ts.lastIndex - 1)
        val span = (ts[i + 1] - ts[i]).takeIf { it > 0 } ?: return l.values[i + 1].toDouble()
        val u = (t - ts[i]) / span
        val a = l.values[i].toDouble(); val b = l.values[i + 1].toDouble()
        return if (l.exponential && a > 0 && b > 0) a * Math.pow(b / a, u) else a + (b - a) * u
    }

    private fun isFilter(l: EnvelopeLane) = l.kind.name.endsWith("_HZ")
    private fun isDb(l: EnvelopeLane) = l.kind.name.endsWith("_DB")

    private fun worstStep(l: EnvelopeLane): Pair<Double, Double> {
        if (l.timesSec.size < 2) return 0.0 to 0.0
        var worst = 0.0; var at = 0.0
        // Start at the lane's first point: values before it are renderer pre-roll, not audible.
        var t = max(l.timesSec.first(), 0.0)
        while (t < l.timesSec.last() + 0.01) {
            val a = valueAt(l, t); val b = valueAt(l, t + 0.01)
            // Filters: octaves x6; dB lanes: dB; level lanes: linear amplitude x24 (so 0.25 of full
            // scale in 10 ms scores 6) -- a dB measure would flag every fade-in from silence.
            val step = when {
                isFilter(l) -> abs(log10(max(b, 1.0) / max(a, 1.0)) / log10(2.0)) * 6.0
                isDb(l) -> abs(b.coerceAtLeast(-40.0) - a.coerceAtLeast(-40.0))
                else -> abs(b - a) * 24.0
            }
            if (step > worst) { worst = step; at = t }
            t += 0.002
        }
        return worst to at
    }

    @Test
    fun sweepCatalog() {
        val report = StringBuilder()
        var offenders = 0
        for (recipe in RecipeRegistry.all()) for (noStem in listOf(false, true)) {
            val level = if (recipe.id.startsWith("F")) DjLevel.FESTIVAL else if (recipe.id.startsWith("C")) DjLevel.CLUB else DjLevel.SUBTLE
            val p = plan(level, recipe.id)
            val stems = recipe.requirements.requiredStems.map {
                StemRegionRef(it.deck, it.stem, if (it.deck == DeckTarget.OUT) "a" else "b", 0L, 400_000L)
            }
            val outcome = runCatching {
                RecipeInterpreter.interpret(recipe.copy(enabled = true), p,
                    AudioRegionRef(DeckTarget.OUT, "a", 0L, 400_000L), AudioRegionRef(DeckTarget.IN, "b", 0L, 400_000L),
                    stems = if (noStem) emptyList() else stems, useNoStemVariant = noStem)
            }.getOrNull()
            val script = (outcome as? MixOutcome.Ok)?.value ?: continue
            val strike = (p.swapDownbeatMs - p.frozenExitMs) / 1000.0
            val bad = script.envelopes.mapNotNull { lane ->
                val (step, at) = worstStep(lane)
                // B's own drop attack at the strike may be fast; closing a pre-fader send is
                // inaudible as a step because the wet tail keeps ringing.
                val dropAttack = lane.deck == DeckTarget.IN && lane.kind.name == "GAIN" && abs(at - strike) < 0.04
                val sendClose = lane.kind.name.endsWith("_SEND") && valueAt(lane, at + 0.01) < valueAt(lane, at)
                if (step > 6.0 && !dropAttack && !sendClose) "${lane.deck}.${lane.kind} ${"%.1f".format(step)}/10ms @${"%.2f".format(at)}s" else null
            }
            if (bad.isNotEmpty()) {
                offenders++
                report.appendLine("${recipe.id}${if (noStem) " (no-stem)" else ""} ${recipe.name}: ${bad.joinToString("; ")}")
            }
        }
        println("=== Recipe catalog abruptness sweep: $offenders recipe variants with steps > 6 dB/10ms ===")
        println(report)
        check(offenders == 0) { report.toString() }
    }
}
