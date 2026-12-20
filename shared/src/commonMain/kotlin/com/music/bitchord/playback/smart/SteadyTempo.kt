package com.music.bitchord.playback.smart

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * The tempo of a beat list to a few thousandths of a BPM.
 *
 * The beat model works in 20 ms frames, so most gaps between beats are a whole number of frames and their
 * median is too: a 130 BPM song read as 130.43. Two songs stretched to match by such numbers slide 60 to
 * 140 ms apart over a 16-bar blend, which is heard as doubled kicks. A straight line through many beats
 * averages the frame steps out. Each single beat has the same few milliseconds of error, and a mix lands and
 * loops on single beats, so [steady] puts every beat on the line through its neighbours.
 */
object SteadyTempo {
    /** Gaps further than this from one beat break the line: a missed or extra beat, or a new phase. */
    private const val SAME_RUN = .1
    /** About one run of eleven beats. Shorter evidence is no better than the median. */
    private const val MIN_SPREAD = 100.0
    /** The line refines the median. Anything further off is not the same tempo. */
    private const val MAX_CHANGE = .02

    /**
     * Seconds per beat near [rough], from every steady run in [beats] (seconds, ascending). Runs share one
     * slope but not a phase, so a hole between them costs nothing. Returns [rough] without enough evidence.
     */
    fun interval(beats: List<Double>, rough: Double): Double {
        if (!rough.isFinite() || rough <= 0.0) return rough
        var spread = 0.0
        var product = 0.0
        var start = 0
        for (end in 1..beats.size) {
            if (end < beats.size && abs(beats[end] - beats[end - 1] - rough) <= SAME_RUN * rough) continue
            val n = end - start
            if (n >= 4) {
                val middle = (n - 1) / 2.0
                var mean = 0.0
                for (i in start until end) mean += (beats[i] - beats[start]) / n
                for (i in start until end) {
                    val x = i - start - middle
                    spread += x * x
                    product += x * (beats[i] - beats[start] - mean)
                }
            }
            start = end
        }
        if (spread < MIN_SPREAD) return rough
        val fitted = product / spread
        return if (abs(fitted / rough - 1) <= MAX_CHANGE) fitted else rough
    }

    /** Beats on each side that decide where a beat sits: enough to average out, short enough to follow a drummer. */
    private const val NEIGHBOURS = 16
    private const val MIN_LINE = 8

    /**
     * [beatsMs] with each beat of a steady run moved onto the line through its neighbours, at most a tenth of a
     * beat. Same count, still ascending. Beats outside a steady run stay where they were.
     */
    fun steady(beatsMs: List<Long>, bpm: Double): List<Long> {
        if (!bpm.isFinite() || bpm <= 1.0 || beatsMs.size < MIN_LINE) return beatsMs
        val beat = 60_000.0 / bpm
        val out = beatsMs.toLongArray()
        var start = 0
        for (end in 1..beatsMs.size) {
            if (end < beatsMs.size && abs(beatsMs[end] - beatsMs[end - 1] - beat) <= SAME_RUN * beat) continue
            if (end - start >= MIN_LINE) for (i in start until end) {
                val near = (maxOf(start, i - NEIGHBOURS) until minOf(end, i + NEIGHBOURS + 1)).toList()
                val first = line(beatsMs, near, i)
                // A beat the model put on an off-beat hit pulls the line. Fit again without the far ones.
                val off = near.map { abs(beatsMs[it] - first.at(it)) }
                val limit = maxOf(5.0, 3 * off.sorted()[off.size / 2])
                val kept = near.filterIndexed { k, _ -> off[k] <= limit }
                val at = (if (kept.size in 6 until near.size) line(beatsMs, kept, i) else first).at(i)
                if (abs(at - beatsMs[i]) <= SAME_RUN * beat) out[i] = at.roundToLong().coerceAtLeast(minOf(0L, beatsMs[i]))
            }
            start = end
        }
        for (i in 1 until out.size) if (out[i] <= out[i - 1]) return beatsMs
        return out.asList()
    }

    /** Downbeats stay the same beats they were before [steady] moved them. */
    fun follow(marksMs: List<Long>, beatsMs: List<Long>, steadyMs: List<Long>): List<Long> {
        if (steadyMs === beatsMs || steadyMs.size != beatsMs.size) return marksMs
        val moved = beatsMs.indices.associate { beatsMs[it] to steadyMs[it] }
        return marksMs.map { moved[it] ?: it }
    }

    private class Line(val origin: Long, val middle: Double, val mean: Double, val slope: Double) {
        fun at(index: Int) = origin + mean + slope * (index - middle)
    }

    private fun line(beats: List<Long>, indices: List<Int>, around: Int): Line {
        val origin = beats[around]
        val middle = indices.sumOf { it.toDouble() } / indices.size
        val mean = indices.sumOf { (beats[it] - origin).toDouble() } / indices.size
        val spread = indices.sumOf { (it - middle) * (it - middle) }
        return Line(origin, middle, mean, indices.sumOf { (it - middle) * (beats[it] - origin - mean) } / spread)
    }

    /** [bpm] read again from the beats it came from. Entries stored before this existed carry the median. */
    fun refine(bpm: Double, beats: List<Double>): Double =
        if (bpm.isFinite() && bpm > 1.0) 60.0 / interval(beats, 60.0 / bpm) else bpm
}
