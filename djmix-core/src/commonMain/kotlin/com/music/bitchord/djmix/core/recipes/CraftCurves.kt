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

/** Mix-clock geometry of a craft blend: B enters at 0, [strike] is the landing, [release] is A gone.
 *  [loopStart] marks where A's loop starts repeating inside the overlap (0 unless the planner
 *  stamped a pre-roll before the loop, as hook-and-drop does). */
internal data class CraftTiming(
    val strike: Double,
    val release: Double,
    val beat: Double,
    val bar: Double,
    val clock: BlendTempoClock? = null,
    val loopStart: Double = 0.0,
    /** The prepared vocal stems already keep the two voices apart: B's waits for A's to finish. */
    val voicesApart: Boolean = false,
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
    private const val HOOK_HPF_END = 420.0
    // Hook opening, in bars from the loop start: B enters muffled well before the loop
    // (300 Hz at entry, 650 Hz as the loop starts), keeps its bass out until the loop, then
    // opens smoothly to full over the first five loop bars -- no step at the landing.
    private const val HOOK_IN_LPF_ENTRY_HZ = 300.0
    private const val HOOK_IN_LPF_LOOP_HZ = 650.0
    private const val HOOK_IN_LPF_MID_HZ = 1800.0
    private const val HOOK_IN_LPF_LATE_HZ = 7000.0
    private const val HOOK_HPF_OPEN_HZ = 20.0
    private const val HOOK_BASS_SWAP_BARS = 1.5
    private const val HOOK_OUT_HPF_MID_HZ = 150.0
    private const val HOOK_OUT_HPF_LATE_HZ = 260.0
    private const val HOOK_CUT_SEC = .015
    private const val HOOK_TAIL_GAIN = .2f
    private const val HOOK_IN_GAIN_ENTRY_DB = -24.0
    private const val HOOK_IN_GAIN_P_REROLL_DB = -7.0
    private const val HOOK_IN_GAIN_LOOP_DB = -5.0
    private const val HOOK_OUT_GAIN_BOOST_DB = 2.0
    private const val HOOK_OUT_GAIN_MID_DB = 1.0
    private const val HOOK_OUT_GAIN_END_DB = -3.0
    private const val HOOK_OUT_CUT_FADE_SEC = .020
    private const val HOOK_UPPER_MID_DB = 1.5
    private const val HOOK_FLANGER_WET = .55f
    // Reference tunnel is a single delayed tap with no feedback regeneration.
    private const val HOOK_FLANGER_FEEDBACK_START = 0f
    private const val HOOK_FLANGER_FEEDBACK_END = 0f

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
            minOf(strike + t.beat, release),
            t.loopStart, t.loopStart + HOOK_BASS_SWAP_BARS * t.bar,
            t.loopStart + 4 * t.bar, t.loopStart + 5.5 * t.bar,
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
        // Hook-and-drop hands the bass over early and smoothly: B's bass stays out through the
        // muffled pre-roll, then swaps in over the first loop bars while A thins out -- never
        // both decks' lows at once, and no step at the landing.
        if (craft.move == CraftMove.HOOK_BUILD_DROP) {
            val span = (HOOK_BASS_SWAP_BARS * t.bar).coerceAtLeast(1e-9)
            val u = ease(((time - t.loopStart) / span).coerceIn(0.0, 1.0))
            return if (deck == DeckTarget.OUT) 1.0 - u else u
        }
        val start = swapStart(t, craft, exchangeSec)
        val incoming = if (time >= exchangeSec) 1.0 else ((time - start) / (exchangeSec - start)).coerceAtLeast(0.0)
        return if (deck == DeckTarget.OUT) 1.0 - incoming else incoming
    }

    fun low(deck: DeckTarget, t: CraftTiming, craft: CraftBlend, exchangeSec: Double = t.strike): List<Pair<Double, Float>> {
        val exchange = exchangeSec.takeIf { it.isFinite() && it > 0.0 && it <= t.release } ?: t.strike
        // The hook swap happens over bars, not at the strike: sample it on the curve grid.
        if (craft.move == CraftMove.HOOK_BUILD_DROP) {
            val l = t.loopStart
            val swapEnd = l + HOOK_BASS_SWAP_BARS * t.bar
            return clean(curveTimes(t.release, 0.0, l, swapEnd, exchange, t.release).map { time ->
                time to bassShare(deck, time, t, craft, exchange).toFloat()
            }, t.release)
        }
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
        // With the voices apart, thinning A here would only silence the song that is meant to carry on under B.
        if (craft.mask.vocalClash && !t.voicesApart && kind == Vc109LaneKind.LR4_HIGH_MID_GAIN && time >= t.strike) {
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
            val start = t.loopStart + (t.strike - t.loopStart) * .5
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
                val span = minOf(t.beat, (t.release - t.strike).coerceAtLeast(1e-9))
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
                // With the voices apart A keeps it: it is the body of the voice that finishes over B.
                val share = if (deck == DeckTarget.OUT && kind == Vc109LaneKind.LR4_LOW_MID_GAIN && !t.voicesApart)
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

    /** Piecewise log-domain interpolation through (time, hz) anchors; clamped at both ends. */
    private fun piecewiseLogHz(time: Double, anchors: List<Pair<Double, Double>>): Double {
        if (time <= anchors.first().first) return anchors.first().second
        for (i in 1 until anchors.size) {
            val (t1, hz1) = anchors[i - 1]
            val (t2, hz2) = anchors[i]
            if (t2 <= t1 + 1e-9) continue
            if (time <= t2) {
                val u = ((time - t1) / (t2 - t1)).coerceIn(0.0, 1.0)
                // A zero start (muted splice) rises linearly into the first log segment.
                return if (hz1 <= 0.0) hz1 + (hz2 - hz1) * u else hz1 * (hz2 / hz1).pow(u)
            }
        }
        return anchors.last().second
    }

    /** B's hook low-pass: muffled at entry, brighter as the loop starts, fully open five loop
     *  bars in -- long before the landing, so the drop itself carries no cutoff step. */
    private fun hookInLpfAnchors(t: CraftTiming): List<Pair<Double, Double>> {
        val l = t.loopStart
        return listOf(
            0.0 to HOOK_IN_LPF_ENTRY_HZ,
            l to HOOK_IN_LPF_LOOP_HZ,
            l + 2 * t.bar to HOOK_IN_LPF_MID_HZ,
            l + 4 * t.bar to HOOK_IN_LPF_LATE_HZ,
            l + 5 * t.bar to OPEN_HZ,
        )
    }

    private fun hookInLpfHz(time: Double, t: CraftTiming): Double = piecewiseLogHz(time, hookInLpfAnchors(t))

    private fun hookBuildDropFilter(
        deck: DeckTarget, t: CraftTiming, craft: CraftBlend, fg: Foreground,
    ): FilterCurve? {
        val release = t.release
        val strike = t.strike.coerceIn(0.0, release)
        if (deck == DeckTarget.OUT) {
            // A's bass thins over the first loop bars as B's bass opens (the shared bass swap),
            // then keeps rising to the landing; the loop's voice stays above it throughout.
            val l = t.loopStart
            val anchors = listOf(
                0.0 to HOOK_HPF_OPEN_HZ,
                l to HOOK_HPF_OPEN_HZ,
                l + HOOK_BASS_SWAP_BARS * t.bar to HOOK_OUT_HPF_MID_HZ,
                l + 4 * t.bar to HOOK_OUT_HPF_LATE_HZ,
                strike to HOOK_HPF_END,
                release to HOOK_HPF_END,
            )
            val points = curveTimes(release, *anchors.map { it.first }.toDoubleArray()).map { time ->
                time to piecewiseLogHz(time, anchors).coerceIn(CLOSED_HZ, OPEN_HZ).toFloat()
            }
            return FilterCurve(EnvelopeKind.HIGH_PASS_HZ, clean(points, release))
        }
        val l = t.loopStart
        val times = curveTimes(release, 0.0, l, l + 2 * t.bar, l + 4 * t.bar, l + 5 * t.bar, strike, release)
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
                    val span = minOf(t.beat, (release - strike).coerceAtLeast(1e-9))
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
                if (craft.mask.vocalClash && !t.voicesApart && time >= t.strike) {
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
            val hasTail = release > strike + 1e-9
            if (hasTail) {
                points += 0.0 to 1f
                if (cutStart > 0.0) points += cutStart to 1f
                points += strike to HOOK_TAIL_GAIN
                for (step in 1..16) {
                    val u = step / 16.0
                    val time = strike + (release - strike) * u
                    val value = if (step == 16) 0f else (HOOK_TAIL_GAIN * (1.0 - ease(u))).toFloat()
                    points += time to value
                }
            } else {
                // A rides at unity through the pre-roll, lifts a little under the loop's first
                // bars, eases down toward the landing and cuts in the last 20 ms, so the ad-lib
                // reaches the drop and B (already full) carries the level across it.
                val l = t.loopStart
                val endGain = 10.0.pow(HOOK_OUT_GAIN_END_DB / 20.0)
                val cutIn = minOf(strike, maxOf(l + 5.5 * t.bar, strike - HOOK_OUT_CUT_FADE_SEC))
                points += 0.0 to 1f
                points += l to 1f
                points += (l + 3 * t.bar) to 10.0.pow(HOOK_OUT_GAIN_BOOST_DB / 20.0).toFloat()
                points += (l + 5.5 * t.bar) to 10.0.pow(HOOK_OUT_GAIN_MID_DB / 20.0).toFloat()
                points += cutIn to endGain.toFloat()
                points += strike to 0f
                points += release to 0f
            }
            return clean(points, release)
        }
        // B swells in under A during the pre-roll, sits just under the loop, and reaches full
        // level four loop bars in -- no gain step at the landing. B starts muted at the splice
        // and reaches its entry swell within 20 ms (the splice guard requires silence at t=0).
        val l = t.loopStart
        val anchors = listOf(
            0.0 to 0.0,
            0.020 to 10.0.pow(HOOK_IN_GAIN_ENTRY_DB / 20.0),
            (l - 3 * t.bar).coerceAtLeast(0.0) to 10.0.pow(HOOK_IN_GAIN_P_REROLL_DB / 20.0),
            l to 10.0.pow(HOOK_IN_GAIN_LOOP_DB / 20.0),
            minOf(strike, l + 4 * t.bar) to 1.0,
            release to 1.0,
        )
        val kept = ArrayList<Pair<Double, Double>>()
        for (anchor in anchors) {
            // First anchor wins a duplicated time (a zero-length pre-roll keeps the quiet entry).
            if (kept.isEmpty() || anchor.first > kept.last().first + 1e-9) kept += anchor
        }
        for (time in curveTimes(release, *kept.map { it.first }.toDoubleArray())) {
            points += time to piecewiseLogHz(time, kept).toFloat()
        }
        return clean(points, release)
    }

    /** Hook-build flanger automation: wet swells and retires by the strike; feedback and LFO tighten. */
    fun flangerLanes(t: CraftTiming, craft: CraftBlend): List<Pair<Vc109LaneKind, List<Pair<Double, Float>>>> {
        if (craft.move != CraftMove.HOOK_BUILD_DROP) return emptyList()
        val release = t.release
        val strike = t.strike.coerceIn(0.0, release)
        // The tunnel lives on the loop: it grows over the first four loop bars, holds, and
        // retires in the last three quarters of a bar before the landing.
        val l = t.loopStart
        val riseEnd = minOf(l + 4 * t.bar, strike)
        val fallStart = maxOf(riseEnd, strike - .75 * t.bar)
        val wet = curveTimes(release, 0.0, l, riseEnd, fallStart, strike, release).map { time ->
            val value = when {
                time <= l -> 0f
                time <= riseEnd -> HOOK_FLANGER_WET *
                    ease(((time - l) / (riseEnd - l).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)).toFloat()
                time <= fallStart -> HOOK_FLANGER_WET
                time <= strike -> HOOK_FLANGER_WET *
                    (1.0 - ease(((time - fallStart) / (strike - fallStart).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0))).toFloat()
                else -> 0f
            }
            time to value.coerceIn(0f, Vc109LaneKind.FLANGER_MAX_WET)
        }
        val feedback = curveTimes(release, 0.0, strike, release).map { time ->
            val u = if (strike <= l + 1e-9) 1.0 else ((time - l) / (strike - l)).coerceIn(0.0, 1.0)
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
        val eps = minOf(.001, riseEnd * .1)
        if (riseEnd > eps) periodPoints += (riseEnd - eps) to fourBars
        if (riseEnd > 0.0) periodPoints += riseEnd to twoBars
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
