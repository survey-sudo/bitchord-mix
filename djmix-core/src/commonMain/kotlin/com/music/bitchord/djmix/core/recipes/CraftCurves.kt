package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.contracts.VocalForegroundSpan
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow

/** Mix-clock geometry of a craft blend: B enters at 0, [strike] is the landing, [release] is A gone. */
internal data class CraftTiming(
    val strike: Double,
    val release: Double,
    val beat: Double,
    val bar: Double,
)

/**
 * The three-phase craft blend curves. Pure functions of mix-clock geometry and the [CraftBlend] mask:
 * tease (0..strike), landing on [CraftTiming.strike], carry (strike..release). Bars scale with their
 * phase, so an eight-bar phase's fractions stay proportional in a four-bar phase.
 */
internal object CraftCurves {
    data class FilterCurve(val kind: EnvelopeKind, val points: List<Pair<Double, Float>>)

    private const val OPEN_HZ = 20_000.0
    private const val CLOSED_HZ = 20.0
    private const val CARRY_LPF_END_HZ = 400.0
    private const val CROSSING_FLOOR_HZ = 320.0
    private const val CROSSING_STEPS = 64
    private const val VOCAL_DIP_DB = -9.0
    private const val VOCAL_DIP_HZ = 1_200.0
    private const val THIN_BAND_GAIN = .4467f // -7 dB
    private const val FOREGROUND_AMOUNT = .6
    private const val EDGE_SEC = .001
    /** Eight-bar carry "bar 2" as a share of the carry; a four-bar phase gets the same share. */
    private const val CARRY_OPEN_FRACTION = .25

    /** Loop moves are added later; until then they use the married curves. */
    fun effectiveMove(craft: CraftBlend): CraftMove = when (craft.move) {
        CraftMove.MARRIED, CraftMove.CROSSING_FILTERS -> craft.move
        else -> CraftMove.MARRIED
    }

    private fun ease(u: Double) = u * u * (3 - 2 * u)

    private fun clean(points: List<Pair<Double, Float>>, end: Double): List<Pair<Double, Float>> {
        val result = ArrayList<Pair<Double, Float>>(points.size)
        for ((raw, value) in points.sortedBy { it.first }) {
            val time = raw.coerceIn(0.0, end)
            if (result.isNotEmpty() && time <= result.last().first + 1e-7) {
                val keptTime = if (time >= end - 1e-9) end else result.last().first
                result[result.lastIndex] = keptTime to value
            } else {
                result += time to value
            }
        }
        return if (result.isEmpty()) listOf(0.0 to 0f) else result
    }

    private class Foreground(spans: List<VocalForegroundSpan>, release: Double) {
        private val out = vocalForegroundLane(spans, DeckTarget.OUT, release)
        private val incoming = vocalForegroundLane(spans, DeckTarget.IN, release)
        val times: List<Double> = (out?.timesSec.orEmpty() + incoming?.timesSec.orEmpty())
            .map { it.coerceIn(0.0, release) }

        /** 1 while both songs can be singing, falling to 0 inside a single-singer foreground span. */
        fun both(time: Double): Double {
            val fg = at(out, time) + at(incoming, time)
            return (1.0 - fg / FOREGROUND_AMOUNT).coerceIn(0.0, 1.0)
        }

        private fun at(lane: Vc109AutomationLane?, time: Double): Double {
            if (lane == null || lane.timesSec.isEmpty()) return 0.0
            val ts = lane.timesSec
            val vs = lane.values
            if (time <= ts.first()) return vs.first().toDouble()
            if (time >= ts.last()) return vs.last().toDouble()
            var lo = 0
            var hi = ts.lastIndex
            while (hi - lo > 1) {
                val mid = (lo + hi) ushr 1
                if (ts[mid] <= time) lo = mid else hi = mid
            }
            val dt = ts[hi] - ts[lo]
            if (dt <= 1e-12) return vs[hi].toDouble()
            val u = ((time - ts[lo]) / dt).coerceIn(0.0, 1.0)
            return vs[lo] + (vs[hi] - vs[lo]) * u
        }
    }

    private fun sampleTimes(t: CraftTiming, craft: CraftBlend, fg: Foreground): List<Double> {
        val release = t.release
        val strike = t.strike.coerceIn(0.0, release)
        val carry = (release - strike).coerceAtLeast(1e-6)
        val carryBar = carry / craft.carryBars.coerceAtLeast(1)
        val critical = mutableListOf(
            0.0, release, strike, strike * .5, strike * .25,
            (strike - t.bar * .5).coerceIn(0.0, release),
            (strike + t.bar * .5).coerceIn(0.0, release),
            (strike + carry * CARRY_OPEN_FRACTION).coerceIn(0.0, release),
            (release - carryBar).coerceIn(0.0, release),
            (strike - t.beat).coerceIn(0.0, release),
            (strike + t.beat).coerceIn(0.0, release),
            (strike - t.beat * .5).coerceIn(0.0, release),
            (strike + t.beat * .5).coerceIn(0.0, release),
            minOf(EDGE_SEC, strike * .25),
        )
        if (craft.mask.vocalClash) critical += fg.times
        val sorted = critical.map { it.coerceIn(0.0, release) }.sorted()
        val out = ArrayList<Double>()
        for (i in sorted.indices) {
            val a = sorted[i]
            if (out.isEmpty() || a > out.last() + 1e-7) out += a
            if (i + 1 < sorted.size) {
                val b = sorted[i + 1]
                if (b > a + 1e-7) for (k in 1 until 16) {
                    val x = a + (b - a) * k / 16.0
                    if (x > (out.lastOrNull() ?: -1.0) + 1e-7) out += x
                }
            }
        }
        if (out.isEmpty() || out.first() > 1e-9) out.add(0, 0.0) else out[0] = 0.0
        if (out.last() < release - 1e-9) out += release else out[out.lastIndex] = release
        return out
    }

    /** B's bass is full exactly on the landing downbeat; the two lows always sum to one. */
    fun low(deck: DeckTarget, t: CraftTiming, craft: CraftBlend): List<Pair<Double, Float>> {
        val out = deck == DeckTarget.OUT
        val swapStart = (t.strike - t.beat).coerceIn(0.0, t.strike)
        val points = mutableListOf<Pair<Double, Float>>()
        points += 0.0 to if (out) 1f else 0f
        if (swapStart > 0.0) points += swapStart to if (out) 1f else 0f
        for (step in 1..16) {
            val u = step / 16.0
            points += (swapStart + (t.strike - swapStart) * u) to (if (out) 1.0 - u else u).toFloat()
        }
        points += t.release to if (out) 0f else 1f
        return clean(points, t.release)
    }

    private fun aBandValue(
        kind: Vc109LaneKind, time: Double, t: CraftTiming, craft: CraftBlend, fg: Foreground,
    ): Double {
        val carry = (t.release - t.strike).coerceAtLeast(1e-9)
        val base = if (time <= t.strike) 1.0 - .15 * ease((time / t.strike.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
            else .85 * cos(PI / 2 * ((time - t.strike) / carry).coerceIn(0.0, 1.0))
        var value = base
        if (craft.mask.keyClash && (kind == Vc109LaneKind.LR4_LOW_MID_GAIN || kind == Vc109LaneKind.LR4_HIGH_MID_GAIN)) {
            value = if (time <= t.strike) value
                else .85 * (1.0 - ease(((time - t.strike) / (carry * CARRY_OPEN_FRACTION)).coerceIn(0.0, 1.0)))
        }
        if (craft.mask.vocalClash && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN && time >= t.strike) {
            val weight = ease(((time - t.strike) / t.beat.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)) * fg.both(time)
            if (weight > 0.0) value *= 10.0.pow(VOCAL_DIP_DB * weight / 20.0)
        }
        return value.coerceIn(0.0, 4.0)
    }

    private fun bBandValue(
        kind: Vc109LaneKind, time: Double, t: CraftTiming, craft: CraftBlend, fg: Foreground, drumLead: Boolean,
    ): Double {
        val carry = (t.release - t.strike).coerceAtLeast(1e-9)
        val carryOpenEnd = t.strike + carry * CARRY_OPEN_FRACTION
        val openStart = (t.strike - t.bar * .5).coerceIn(0.0, t.release)
        val openEnd = (t.strike + t.bar * .5).coerceIn(openStart, t.release)
        val key = craft.mask.keyClash && !drumLead
        val groove = craft.mask.grooveClash
        val base = if (effectiveMove(craft) == CraftMove.CROSSING_FILTERS) 1.0
            else if (time <= t.strike) .35 + (.78 - .35) * ease((time / t.strike.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
            else if (time < carryOpenEnd) .78 + .22 * ease(((time - t.strike) /
                (carryOpenEnd - t.strike).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
            else 1.0
        var value = base
        if (key) {
            val masked = when {
                craft.mask.grooveClash && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN -> THIN_BAND_GAIN.toDouble()
                craft.mask.grooveClash && kind == Vc109LaneKind.LR4_LOW_MID_GAIN -> 0.0
                craft.mask.grooveClash && kind == Vc109LaneKind.LR4_AIR_GAIN -> 0.0
                kind == Vc109LaneKind.LR4_LOW_MID_GAIN -> 0.0
                kind == Vc109LaneKind.LR4_HIGH_MID_GAIN -> .12
                kind == Vc109LaneKind.LR4_AIR_GAIN -> .85
                else -> null
            }
            if (masked != null) {
                value = when {
                    time <= openStart -> masked
                    time >= openEnd -> 1.0
                    else -> masked + (1.0 - masked) *
                        ease(((time - openStart) / (openEnd - openStart).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
                }
            }
        }
        if (groove && kind == Vc109LaneKind.LR4_AIR_GAIN && !key) {
            value = if (time <= t.strike) 0.0
                else ease(((time - t.strike) / t.beat.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
        }
        if (craft.mask.vocalClash && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN) {
            val weight = (if (time <= t.strike) 1.0
                else 1.0 - ease(((time - t.strike) / t.beat.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))) * fg.both(time)
            if (weight > 0.0) value *= 10.0.pow(VOCAL_DIP_DB * weight / 20.0)
        }
        return value.coerceIn(0.0, 4.0)
    }

    fun bandCurves(
        deck: DeckTarget,
        t: CraftTiming,
        craft: CraftBlend,
        spans: List<VocalForegroundSpan>,
        drumLead: Boolean,
    ): Map<Vc109LaneKind, List<Pair<Double, Float>>> {
        val fg = Foreground(spans, t.release)
        val times = sampleTimes(t, craft, fg)
        val kinds = listOf(Vc109LaneKind.LR4_LOW_GAIN, Vc109LaneKind.LR4_LOW_MID_GAIN,
            Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_AIR_GAIN)
        return kinds.associateWith { kind ->
            if (kind == Vc109LaneKind.LR4_LOW_GAIN) low(deck, t, craft)
            else clean(times.map { time ->
                val value = if (deck == DeckTarget.OUT) aBandValue(kind, time, t, craft, fg)
                else bBandValue(kind, time, t, craft, fg, drumLead)
                time to value.toFloat()
            }, t.release)
        }
    }

    private fun aLowPassBase(time: Double, t: CraftTiming, craft: CraftBlend): Double {
        val strike = t.strike
        val release = t.release
        val edge = minOf(EDGE_SEC, strike * .25)
        if (time <= 0.0) return OPEN_HZ
        if (time <= edge) return OPEN_HZ * (18_000.0 / OPEN_HZ).pow(time / edge)
        if (time < strike) {
            if (craft.mask.grooveClash) {
                val mid = strike * .5
                if (time <= mid) return 18_000.0
                val u = ((time - mid) / (strike - mid).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
                return 18_000.0 * (2_800.0 / 18_000.0).pow(u)
            }
            return 18_000.0
        }
        val startHz = if (craft.mask.grooveClash) 2_800.0 else 18_000.0
        val u = ((time - strike) / (release - strike).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
        return startHz * (CARRY_LPF_END_HZ / startHz).pow(u)
    }

    fun filter(
        deck: DeckTarget, t: CraftTiming, craft: CraftBlend, spans: List<VocalForegroundSpan>,
    ): FilterCurve? {
        val fg = Foreground(spans, t.release)
        val times = sampleTimes(t, craft, fg)
        val crossing = effectiveMove(craft) == CraftMove.CROSSING_FILTERS
        if (deck == DeckTarget.OUT) {
            val points = if (crossing) {
                val swapStart = (t.strike - t.beat * .5).coerceIn(0.0, t.release)
                val pts = mutableListOf(0.0 to OPEN_HZ.toFloat())
                if (swapStart > 1e-6) {
                    for (step in 1..CROSSING_STEPS) {
                        val u = step / CROSSING_STEPS.toDouble()
                        val hz = OPEN_HZ + (CROSSING_FLOOR_HZ - OPEN_HZ) * (1 - (1 - u) * (1 - u))
                        pts += (swapStart * u) to hz.toFloat()
                    }
                } else pts += 0.0 to CROSSING_FLOOR_HZ.toFloat()
                pts += t.release to CROSSING_FLOOR_HZ.toFloat()
                clean(pts, t.release)
            } else clean(times.map { time ->
                var hz = aLowPassBase(time, t, craft)
                if (craft.mask.vocalClash && time >= t.strike) {
                    val weight = ease(((time - t.strike) / t.beat.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)) *
                        fg.both(time)
                    if (weight > 0.0) {
                        val target = minOf(hz, VOCAL_DIP_HZ)
                        hz *= (target / hz).pow(weight)
                    }
                }
                time to hz.coerceIn(CLOSED_HZ, OPEN_HZ).toFloat()
            }, t.release)
            return FilterCurve(EnvelopeKind.LOW_PASS_HZ, points)
        }
        if (crossing) {
            val swapStart = (t.strike - t.beat * .5).coerceIn(0.0, t.release)
            val openEnd = (t.strike + t.beat * .5).coerceIn(swapStart, t.release)
            val pts = mutableListOf(0.0 to OPEN_HZ.toFloat())
            if (swapStart > 1e-6) {
                for (step in 1..CROSSING_STEPS) {
                    val u = step / CROSSING_STEPS.toDouble()
                    val hz = OPEN_HZ + (CROSSING_FLOOR_HZ - OPEN_HZ) * (1 - (1 - u) * (1 - u))
                    pts += (swapStart * u) to hz.toFloat()
                }
            } else pts += 0.0 to CROSSING_FLOOR_HZ.toFloat()
            if (openEnd > swapStart + 1e-6) {
                for (step in 1..16) {
                    val u = step / 16.0
                    val hz = CROSSING_FLOOR_HZ * (CLOSED_HZ / CROSSING_FLOOR_HZ).pow(u)
                    pts += (swapStart + (openEnd - swapStart) * u) to hz.toFloat()
                }
            }
            pts += t.release to CLOSED_HZ.toFloat()
            return FilterCurve(EnvelopeKind.HIGH_PASS_HZ, clean(pts, t.release))
        }
        if (!craft.mask.grooveClash && !craft.mask.vocalClash) return null
        val points = clean(times.map { time ->
            var hz = when {
                !craft.mask.grooveClash -> OPEN_HZ
                time <= t.strike -> 2_200.0
                time < t.strike + t.beat -> 2_200.0 * (OPEN_HZ / 2_200.0).pow(
                    ((time - t.strike) / t.beat.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
                else -> OPEN_HZ
            }
            if (craft.mask.vocalClash) {
                val weight = (if (time <= t.strike) 1.0
                    else 1.0 - ease(((time - t.strike) / t.beat.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))) *
                    fg.both(time)
                if (weight > 0.0) {
                    val target = minOf(hz, VOCAL_DIP_HZ)
                    hz *= (target / hz).pow(weight)
                }
            }
            time to hz.coerceIn(CLOSED_HZ, OPEN_HZ).toFloat()
        }, t.release)
        return FilterCurve(EnvelopeKind.LOW_PASS_HZ, points)
    }

    /** B enters click-free over one beat and stays full; A closes only over its last carry bar. */
    fun fader(deck: DeckTarget, t: CraftTiming, craft: CraftBlend): List<Pair<Double, Float>> {
        val out = deck == DeckTarget.OUT
        val points = mutableListOf<Pair<Double, Float>>()
        if (out) {
            val carry = (t.release - t.strike).coerceAtLeast(1e-9)
            val lastBarStart = (t.release - carry / craft.carryBars.coerceAtLeast(1))
                .coerceIn(t.strike, t.release)
            points += 0.0 to 1f
            if (lastBarStart > 0.0) points += lastBarStart to 1f
            for (step in 1..16) {
                val u = step / 16.0
                points += (lastBarStart + (t.release - lastBarStart) * u) to cos(u * PI / 2).toFloat()
            }
            points += t.release to 0f
        } else {
            val rise = minOf(t.beat, t.release)
            for (step in 0..16) {
                val u = step / 16.0
                points += (rise * u) to ease(u).toFloat()
            }
            points += t.release to 1f
        }
        return clean(points, t.release)
    }
}
