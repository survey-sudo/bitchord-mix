package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.contracts.VocalForegroundSpan
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt

/** Mix-clock geometry of a craft blend: B enters at 0, [strike] is the landing, [release] is A gone. */
internal data class CraftTiming(
    val strike: Double,
    val release: Double,
    val beat: Double,
    val bar: Double,
    val clock: BlendTempoClock? = null,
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
    /** Tier 1 trading notch: -3 dB on the momentarily inactive deck's vocal band. */
    private const val VOCAL_TRADE_DIP_DB = -3.0
    private const val THIN_BAND_GAIN = .4467f // -7 dB
    private const val FOREGROUND_AMOUNT = .6
    private const val EDGE_SEC = .001
    /** Eight-bar carry "bar 2" as a share of the carry; a four-bar phase gets the same share. */
    private const val CARRY_OPEN_FRACTION = .25
    private const val LOOP_EDGE_SEC = .012
    private const val PHRASE_LOOP_CARRY_PEAK = .65
    private const val PHRASE_LOOP_HPF_START = 40.0
    private const val PHRASE_LOOP_HPF_STRIKE = 240.0
    private const val PHRASE_LOOP_HPF_END = 900.0
    private const val HOOK_HPF_START = 40.0
    private const val HOOK_HPF_END = 350.0
    private const val HOOK_LPF_START = 950.0
    private const val HOOK_LPF_END = 1800.0
    private const val HOOK_LPF_OPEN_SEC = .025
    private const val HOOK_CUT_SEC = .015
    private const val HOOK_TAIL_GAIN = .2f
    private const val HOOK_GAIN_START_DB = -8.0
    private const val HOOK_GAIN_END_DB = -2.0
    private const val HOOK_GAIN_RISE_SEC = .020
    private const val HOOK_GAIN_LANDING_SEC = .025
    private const val HOOK_UPPER_MID_DB = 1.5
    private const val HOOK_FLANGER_WET = .55f
    private const val HOOK_FLANGER_FEEDBACK_START = .45f
    private const val HOOK_FLANGER_FEEDBACK_END = .72f

    fun effectiveMove(craft: CraftBlend): CraftMove = craft.move

    private fun ease(u: Double) = u * u * (3 - 2 * u)

    private fun curveTimes(release: Double, vararg anchors: Double, steps: Int = 16): List<Double> {
        val sorted = anchors.map { it.coerceIn(0.0, release) }.sorted()
        val out = ArrayList<Double>()
        for (i in sorted.indices) {
            val a = sorted[i]
            if (out.isEmpty() || a > out.last() + 1e-9) out += a
            if (i + 1 < sorted.size) {
                val b = sorted[i + 1]
                if (b > a + 1e-9) for (k in 1 until steps) {
                    val x = a + (b - a) * k / steps
                    if (x > (out.lastOrNull() ?: -1.0) + 1e-9 && x < b - 1e-9) out += x
                }
            }
        }
        if (out.isEmpty() || out.first() > 1e-9) out.add(0, 0.0) else out[0] = 0.0
        if (out.last() < release - 1e-9) out += release else out[out.lastIndex] = release
        return out
    }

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

        /** 1 inside [deck]'s single-singer foreground span, 0 elsewhere. */
        fun foreground(deck: DeckTarget, time: Double): Double =
            (at(if (deck == DeckTarget.OUT) out else incoming, time) / FOREGROUND_AMOUNT).coerceIn(0.0, 1.0)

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
            0.0, release, strike, swapStart(t, craft), strike * .5, strike * .25,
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
        if (craft.move == CraftMove.HOOK_BUILD_DROP) critical += listOf(
            strike * .5, strike * .9375,
            (strike - minOf(HOOK_CUT_SEC, strike)).coerceIn(0.0, release),
            minOf(strike + HOOK_LPF_OPEN_SEC, release),
        )
        if (craft.mask.vocalClash || craft.mask.vocalTrading) critical += fg.times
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

    // Finish inside the landing beat. Cap the shared interval even at slow tempos.
    private fun swapStart(t: CraftTiming, craft: CraftBlend, exchangeSec: Double = t.strike): Double =
        (exchangeSec - if (craft.move == CraftMove.HOOK_BUILD_DROP) HOOK_CUT_SEC else minOf(t.beat, .18))
            .coerceAtLeast(0.0)

    private fun bassShare(deck: DeckTarget, time: Double, t: CraftTiming, craft: CraftBlend, exchangeSec: Double = t.strike): Double {
        val start = swapStart(t, craft, exchangeSec)
        val incoming = if (time >= exchangeSec) 1.0 else ((time - start) / (exchangeSec - start)).coerceAtLeast(0.0)
        return if (deck == DeckTarget.OUT) 1.0 - incoming else incoming
    }

    fun low(deck: DeckTarget, t: CraftTiming, craft: CraftBlend, exchangeSec: Double = t.strike): List<Pair<Double, Float>> {
        val exchange = exchangeSec.takeIf { it.isFinite() && it > 0.0 && it <= t.release } ?: t.strike
        return clean(listOf(0.0, swapStart(t, craft, exchange), exchange, t.release).distinct().map {
            it to bassShare(deck, it, t, craft, exchange).toFloat()
        }, t.release)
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
        if (trading(craft) && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN) {
            val weight = fg.foreground(DeckTarget.IN, time)
            if (weight > 0.0) value *= 10.0.pow(VOCAL_TRADE_DIP_DB * weight / 20.0)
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
            else if (time <= t.strike) .55 + (.98 - .55) * ease((time / t.strike.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
            else if (time < carryOpenEnd) .98 + .02 * ease(((time - t.strike) /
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
        if (trading(craft) && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN) {
            val weight = fg.foreground(DeckTarget.OUT, time)
            if (weight > 0.0) value *= 10.0.pow(VOCAL_TRADE_DIP_DB * weight / 20.0)
        }
        return value.coerceIn(0.0, 4.0)
    }

    private fun aBandValuePhraseLoopCarry(
        kind: Vc109LaneKind, time: Double, t: CraftTiming, craft: CraftBlend, fg: Foreground,
    ): Double {
        var value = 1.0
        if (craft.mask.vocalClash && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN && time >= t.strike) {
            val weight = ease(((time - t.strike) / t.beat.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)) * fg.both(time)
            if (weight > 0.0) value *= 10.0.pow(VOCAL_DIP_DB * weight / 20.0)
        }
        if (trading(craft) && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN) {
            val weight = fg.foreground(DeckTarget.IN, time)
            if (weight > 0.0) value *= 10.0.pow(VOCAL_TRADE_DIP_DB * weight / 20.0)
        }
        return value.coerceIn(0.0, 4.0)
    }

    private fun bBandValuePhraseLoopCarry(
        kind: Vc109LaneKind, time: Double, t: CraftTiming, craft: CraftBlend, fg: Foreground,
    ): Double {
        val carry = (t.release - t.strike).coerceAtLeast(1e-9)
        val carryOpenEnd = t.strike + carry * CARRY_OPEN_FRACTION
        val base = if (time <= t.strike) .58 + (.89 - .58) * ease((time / t.strike.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
            else if (time < carryOpenEnd) .89 + .11 * ease(((time - t.strike) /
                (carryOpenEnd - t.strike).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
            else 1.0
        var value = base
        if (craft.mask.vocalClash && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN) {
            val weight = (if (time <= t.strike) 1.0
                else 1.0 - ease(((time - t.strike) / t.beat.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))) * fg.both(time)
            if (weight > 0.0) value *= 10.0.pow(VOCAL_DIP_DB * weight / 20.0)
        }
        if (trading(craft) && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN) {
            val weight = fg.foreground(DeckTarget.OUT, time)
            if (weight > 0.0) value *= 10.0.pow(VOCAL_TRADE_DIP_DB * weight / 20.0)
        }
        return value.coerceIn(0.0, 4.0)
    }

    private fun aBandValueHookBuildDrop(
        kind: Vc109LaneKind, time: Double, t: CraftTiming, craft: CraftBlend, fg: Foreground,
    ): Double {
        var value = 1.0
        if (kind == Vc109LaneKind.LR4_HIGH_MID_GAIN) {
            val start = t.strike * .5
            val boost = 10.0.pow(HOOK_UPPER_MID_DB / 20.0)
            val u = if (t.strike <= start + 1e-9) 1.0
                else ((time - start) / (t.strike - start)).coerceIn(0.0, 1.0)
            value = 1.0 + (boost - 1.0) * ease(u)
            if (craft.mask.vocalClash && time >= t.strike) {
                val span = minOf(t.beat, (t.release - t.strike).coerceAtLeast(1e-9))
                val weight = ease(((time - t.strike) / span).coerceIn(0.0, 1.0)) * fg.both(time)
                if (weight > 0.0) value *= 10.0.pow(VOCAL_DIP_DB * weight / 20.0)
            }
            if (trading(craft)) {
                val weight = fg.foreground(DeckTarget.IN, time)
                if (weight > 0.0) value *= 10.0.pow(VOCAL_TRADE_DIP_DB * weight / 20.0)
            }
        }
        return value.coerceIn(0.0, 4.0)
    }

    private fun bBandValueHookBuildDrop(
        kind: Vc109LaneKind, time: Double, t: CraftTiming, craft: CraftBlend, fg: Foreground,
    ): Double {
        var value = 1.0
        if (craft.mask.vocalClash && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN) {
            val weight = if (time <= t.strike) {
                val tailOut = if (t.release <= t.strike + 1e-9) {
                    val edge = minOf(LOOP_EDGE_SEC, t.strike * .25)
                    1.0 - ease(((time - (t.strike - edge)) / edge.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
                } else 1.0
                tailOut * fg.both(time)
            } else {
                val span = minOf(HOOK_LPF_OPEN_SEC, t.beat, (t.release - t.strike).coerceAtLeast(1e-9))
                (1.0 - ease(((time - t.strike) / span).coerceIn(0.0, 1.0))) * fg.both(time)
            }
            if (weight > 0.0) value *= 10.0.pow(VOCAL_DIP_DB * weight / 20.0)
        }
        if (trading(craft) && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN) {
            val weight = fg.foreground(DeckTarget.OUT, time)
            if (weight > 0.0) value *= 10.0.pow(VOCAL_TRADE_DIP_DB * weight / 20.0)
        }
        return value.coerceIn(0.0, 4.0)
    }

    /** Tier 1 applies only beside Tier 2's absence: a submerged mask keeps its full dip alone. */
    private fun trading(craft: CraftBlend): Boolean = craft.mask.vocalTrading && !craft.mask.vocalClash

    fun bandCurves(
        deck: DeckTarget,
        t: CraftTiming,
        craft: CraftBlend,
        spans: List<VocalForegroundSpan>,
        drumLead: Boolean,
        exchangeSec: Double = t.strike,
    ): Map<Vc109LaneKind, List<Pair<Double, Float>>> {
        val fg = Foreground(spans, t.release)
        val times = sampleTimes(t, craft, fg)
        val kinds = listOf(Vc109LaneKind.LR4_LOW_GAIN, Vc109LaneKind.LR4_LOW_MID_GAIN,
            Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_AIR_GAIN)
        return kinds.associateWith { kind ->
            if (kind == Vc109LaneKind.LR4_LOW_GAIN) low(deck, t, craft, exchangeSec)
            else clean(times.map { time ->
                val value = when (craft.move) {
                    CraftMove.PHRASE_LOOP_CARRY -> if (deck == DeckTarget.OUT)
                        aBandValuePhraseLoopCarry(kind, time, t, craft, fg)
                    else bBandValuePhraseLoopCarry(kind, time, t, craft, fg)
                    CraftMove.HOOK_BUILD_DROP -> if (deck == DeckTarget.OUT)
                        aBandValueHookBuildDrop(kind, time, t, craft, fg)
                    else bBandValueHookBuildDrop(kind, time, t, craft, fg)
                    else -> if (deck == DeckTarget.OUT) aBandValue(kind, time, t, craft, fg)
                    else bBandValue(kind, time, t, craft, fg, drumLead)
                }
                // Deck A's carry low-pass concentrates energy near 150-400 Hz, so retire its low-mid
                // with its bass at landing. Deck B keeps its low-mid body during tease; LR4Isolator's
                // low-cut sub-kill removes the <150 Hz crossover skirt without hollowing 350-650 Hz.
                val share = if (deck == DeckTarget.OUT && kind == Vc109LaneKind.LR4_LOW_MID_GAIN)
                    bassShare(deck, time, t, craft) else 1.0
                time to (value * share).toFloat()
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

    private fun phraseLoopCarryFilter(
        deck: DeckTarget, t: CraftTiming, craft: CraftBlend, fg: Foreground,
    ): FilterCurve? {
        val release = t.release
        val strike = t.strike.coerceIn(0.0, release)
        val edge = minOf(LOOP_EDGE_SEC, strike * .25)
        if (deck == DeckTarget.OUT) {
            val points = curveTimes(release, 0.0, edge, swapStart(t, craft), strike, release).map { time ->
                val hz = when {
                    time <= 0.0 -> CLOSED_HZ
                    time <= edge -> CLOSED_HZ * (PHRASE_LOOP_HPF_START / CLOSED_HZ).pow(time / edge.coerceAtLeast(1e-9))
                    time <= strike -> PHRASE_LOOP_HPF_START * (PHRASE_LOOP_HPF_STRIKE / PHRASE_LOOP_HPF_START)
                        .pow(bassShare(DeckTarget.IN, time, t, craft))
                    else -> PHRASE_LOOP_HPF_STRIKE * (PHRASE_LOOP_HPF_END / PHRASE_LOOP_HPF_STRIKE)
                        .pow(((time - strike) / (release - strike).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
                }
                time to hz.coerceIn(CLOSED_HZ, OPEN_HZ).toFloat()
            }
            return FilterCurve(EnvelopeKind.HIGH_PASS_HZ, clean(points, release))
        }
        if (!craft.mask.vocalClash) return null
        val points = clean(sampleTimes(t, craft, fg).map { time ->
            var hz = OPEN_HZ
            val weight = (if (time <= strike) 1.0
                else 1.0 - ease(((time - strike) / t.beat.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))) * fg.both(time)
            if (weight > 0.0) {
                val target = minOf(hz, VOCAL_DIP_HZ)
                hz *= (target / hz).pow(weight)
            }
            time to hz.coerceIn(CLOSED_HZ, OPEN_HZ).toFloat()
        }, release)
        return FilterCurve(EnvelopeKind.LOW_PASS_HZ, points)
    }

    private fun hookInLpfHz(time: Double, t: CraftTiming): Double {
        val release = t.release
        val strike = t.strike.coerceIn(0.0, release)
        if (strike <= 1e-9) return OPEN_HZ
        if (release > strike + 1e-9) {
            val openEnd = minOf(strike + HOOK_LPF_OPEN_SEC, release)
            return when {
                time <= strike -> HOOK_LPF_START * (HOOK_LPF_END / HOOK_LPF_START)
                    .pow((time / strike).coerceIn(0.0, 1.0))
                time < openEnd -> HOOK_LPF_END * (OPEN_HZ / HOOK_LPF_END)
                    .pow(((time - strike) / (openEnd - strike).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
                else -> OPEN_HZ
            }
        }
        val openStart = maxOf(0.0, strike - HOOK_LPF_OPEN_SEC)
        return when {
            time <= openStart -> if (openStart <= 1e-9) HOOK_LPF_END else
                HOOK_LPF_START * (HOOK_LPF_END / HOOK_LPF_START).pow((time / openStart).coerceIn(0.0, 1.0))
            time <= strike -> HOOK_LPF_END * (OPEN_HZ / HOOK_LPF_END)
                .pow(((time - openStart) / (strike - openStart).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
            else -> OPEN_HZ
        }
    }

    private fun hookBuildDropFilter(
        deck: DeckTarget, t: CraftTiming, craft: CraftBlend, fg: Foreground,
    ): FilterCurve? {
        val release = t.release
        val strike = t.strike.coerceIn(0.0, release)
        if (deck == DeckTarget.OUT) {
            val edge = minOf(LOOP_EDGE_SEC, strike * .25)
            val sweepStart = strike * .5
            val sweepEnd = strike * .9375
            val points = curveTimes(release, 0.0, edge, sweepStart, sweepEnd, strike, release).map { time ->
                val hz = when {
                    time <= 0.0 -> CLOSED_HZ
                    time <= edge -> CLOSED_HZ * (HOOK_HPF_START / CLOSED_HZ).pow(time / edge.coerceAtLeast(1e-9))
                    time <= sweepStart -> HOOK_HPF_START
                    time <= sweepEnd -> if (sweepEnd <= sweepStart + 1e-9) HOOK_HPF_END else
                        HOOK_HPF_START * (HOOK_HPF_END / HOOK_HPF_START)
                            .pow(((time - sweepStart) / (sweepEnd - sweepStart)).coerceIn(0.0, 1.0))
                    else -> HOOK_HPF_END
                }
                time to hz.coerceIn(CLOSED_HZ, OPEN_HZ).toFloat()
            }
            return FilterCurve(EnvelopeKind.HIGH_PASS_HZ, clean(points, release))
        }
        val times = curveTimes(release, 0.0, maxOf(0.0, strike - HOOK_LPF_OPEN_SEC), strike,
            minOf(strike + HOOK_LPF_OPEN_SEC, release), release)
        val points = clean(times.map { time ->
            var hz = hookInLpfHz(time, t)
            if (craft.mask.vocalClash) {
                val weight = if (time <= strike) {
                    val tailOut = if (release <= strike + 1e-9) {
                        val edge = minOf(LOOP_EDGE_SEC, strike * .25)
                        1.0 - ease(((time - (strike - edge)) / edge.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))
                    } else 1.0
                    tailOut * fg.both(time)
                } else {
                    val span = minOf(HOOK_LPF_OPEN_SEC, t.beat, (release - strike).coerceAtLeast(1e-9))
                    (1.0 - ease(((time - strike) / span).coerceIn(0.0, 1.0))) * fg.both(time)
                }
                if (weight > 0.0) {
                    val target = minOf(hz, VOCAL_DIP_HZ)
                    hz *= (target / hz).pow(weight)
                }
            }
            time to hz.coerceIn(CLOSED_HZ, OPEN_HZ).toFloat()
        }, release)
        return FilterCurve(EnvelopeKind.LOW_PASS_HZ, points)
    }

    fun filter(
        deck: DeckTarget, t: CraftTiming, craft: CraftBlend, spans: List<VocalForegroundSpan>,
    ): FilterCurve? {
        val fg = Foreground(spans, t.release)
        if (craft.move == CraftMove.PHRASE_LOOP_CARRY) return phraseLoopCarryFilter(deck, t, craft, fg)
        if (craft.move == CraftMove.HOOK_BUILD_DROP) return hookBuildDropFilter(deck, t, craft, fg)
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

    /** The beat pulse on A's looping hook: one soft pulse per beat, peaks decaying from .65 to zero. */
    private fun phraseLoopCarryFader(out: Boolean, t: CraftTiming): List<Pair<Double, Float>> {
        val release = t.release
        val strike = t.strike.coerceIn(0.0, release)
        val points = mutableListOf<Pair<Double, Float>>()
        if (!out) {
            val rise = minOf(t.beat, release)
            for (step in 0..16) {
                val u = step / 16.0
                points += (rise * u) to ease(u).toFloat()
            }
            points += release to 1f
            return clean(points, release)
        }
        points += 0.0 to 1f
        val settleStart = (strike - minOf(LOOP_EDGE_SEC, strike * .25)).coerceAtLeast(0.0)
        if (settleStart > 0.0) points += settleStart to 1f
        points += strike to PHRASE_LOOP_CARRY_PEAK.toFloat()
        val carry = (release - strike).coerceAtLeast(0.0)
        // Pulse on the same advancing beat as the loop, including through a speed ramp.
        val clock = t.clock
        val beats = if (clock != null) 16.0 else carry / t.beat.coerceAtLeast(1e-9)
        val sourceStart = clock?.advance(DeckTarget.OUT, strike) ?: 0.0
        val sourceSpan = (clock?.advance(DeckTarget.OUT, release) ?: 0.0) - sourceStart
        if (beats > 0.0) {
            val perBeat = 16
            val total = ceil(beats * perBeat).toInt().coerceAtLeast(1)
            for (i in 1..total) {
                val beatPos = i.toDouble() / perBeat
                val time = if (i == total) release else clock?.mixTimeAtAdvance(DeckTarget.OUT,
                    sourceStart + sourceSpan * beatPos / beats) ?: (strike + beatPos * t.beat).coerceAtMost(release)
                val beat = kotlin.math.floor(beatPos + .5).toInt().coerceIn(0, beats.roundToInt())
                val level = PHRASE_LOOP_CARRY_PEAK * (1.0 - (beat / beats).coerceIn(0.0, 1.0))
                val shape = .5 + .5 * cos(2 * PI * (beatPos - beat))
                if (time > points.last().first + 1e-9) points += time to (level * shape).toFloat()
                if (time >= release - 1e-9) break
            }
        }
        points += release to 0f
        return clean(points, release)
    }

    private fun hookBuildDropFader(out: Boolean, t: CraftTiming): List<Pair<Double, Float>> {
        val release = t.release
        val strike = t.strike.coerceIn(0.0, release)
        val points = mutableListOf<Pair<Double, Float>>()
        if (out) {
            val cutStart = (strike - minOf(HOOK_CUT_SEC, strike)).coerceAtLeast(0.0)
            points += 0.0 to 1f
            if (cutStart > 0.0) points += cutStart to 1f
            val hasTail = release > strike + 1e-9
            points += strike to if (hasTail) HOOK_TAIL_GAIN else 0f
            if (hasTail) {
                for (step in 1..16) {
                    val u = step / 16.0
                    val time = strike + (release - strike) * u
                    val value = if (step == 16) 0f else (HOOK_TAIL_GAIN * (1.0 - ease(u))).toFloat()
                    points += time to value
                }
            }
            return clean(points, release)
        }
        val g8 = 10.0.pow(HOOK_GAIN_START_DB / 20.0)
        val g2 = 10.0.pow(HOOK_GAIN_END_DB / 20.0)
        val rise = minOf(HOOK_GAIN_RISE_SEC, strike * .5).coerceAtLeast(0.0)
        val landing = minOf(HOOK_GAIN_LANDING_SEC, (strike - rise).coerceAtLeast(0.0))
        val preStrike = (strike - landing).coerceAtLeast(rise)
        points += 0.0 to 0f
        if (rise > 1e-9) points += rise to g8.toFloat()
        if (preStrike > rise + 1e-9) {
            for (step in 1 until 16) {
                val u = step / 16.0
                val time = rise + (preStrike - rise) * u
                val gain = g8 * (g2 / g8).pow(u)
                points += time to gain.toFloat()
            }
            points += preStrike to g2.toFloat()
        }
        points += strike to 1f
        if (release > strike + 1e-9) points += release to 1f
        return clean(points, release)
    }

    /** Hook-build flanger automation: wet swells and retires by the strike; feedback and LFO tighten. */
    fun flangerLanes(t: CraftTiming, craft: CraftBlend): List<Pair<Vc109LaneKind, List<Pair<Double, Float>>>> {
        if (craft.move != CraftMove.HOOK_BUILD_DROP) return emptyList()
        val release = t.release
        val strike = t.strike.coerceIn(0.0, release)
        val half = strike * .5
        val riseEnd = minOf(half, strike)
        val fallStart = strike * .9375
        val wet = curveTimes(release, 0.0, riseEnd, fallStart, strike, release).map { time ->
            val value = when {
                time <= 0.0 -> 0f
                time <= riseEnd -> HOOK_FLANGER_WET * ease((time / riseEnd.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)).toFloat()
                time <= fallStart -> HOOK_FLANGER_WET
                time <= strike -> HOOK_FLANGER_WET *
                    (1.0 - ease(((time - fallStart) / (strike - fallStart).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))).toFloat()
                else -> 0f
            }
            time to value.coerceIn(0f, Vc109LaneKind.FLANGER_MAX_WET)
        }
        val feedback = curveTimes(release, 0.0, strike, release).map { time ->
            val u = if (strike <= 1e-9) 1.0 else (time / strike).coerceIn(0.0, 1.0)
            val value = HOOK_FLANGER_FEEDBACK_START +
                (HOOK_FLANGER_FEEDBACK_END - HOOK_FLANGER_FEEDBACK_START) * ease(u)
            time to value.toFloat().coerceIn(0f, Vc109LaneKind.FLANGER_MAX_FEEDBACK)
        }
        val fourBars = (4.0 * t.bar).toFloat()
            .coerceIn(Vc109LaneKind.FLANGER_MIN_PERIOD_SEC, Vc109LaneKind.FLANGER_MAX_PERIOD_SEC)
        val twoBars = (2.0 * t.bar).toFloat()
            .coerceIn(Vc109LaneKind.FLANGER_MIN_PERIOD_SEC, Vc109LaneKind.FLANGER_MAX_PERIOD_SEC)
        val periodPoints = mutableListOf<Pair<Double, Float>>()
        periodPoints += 0.0 to fourBars
        val eps = minOf(.001, half * .1)
        if (half > eps) periodPoints += (half - eps) to fourBars
        if (half > 0.0) periodPoints += half to twoBars
        periodPoints += release to twoBars
        val period = clean(periodPoints, release)
        return listOf(
            Vc109LaneKind.FLANGER_LANE_WET to clean(wet, release),
            Vc109LaneKind.FLANGER_LANE_FEEDBACK to clean(feedback, release),
            Vc109LaneKind.FLANGER_LANE_PERIOD to period,
        )
    }

    /** B enters click-free over one beat and stays full; A closes only over its last carry bar. */
    fun fader(deck: DeckTarget, t: CraftTiming, craft: CraftBlend): List<Pair<Double, Float>> {
        val out = deck == DeckTarget.OUT
        if (craft.move == CraftMove.PHRASE_LOOP_CARRY) return phraseLoopCarryFader(out, t)
        if (craft.move == CraftMove.HOOK_BUILD_DROP) return hookBuildDropFader(out, t)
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
