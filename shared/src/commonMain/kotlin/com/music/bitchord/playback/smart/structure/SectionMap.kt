package com.music.bitchord.playback.smart.structure

import com.music.bitchord.playback.smart.SectionKind
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max

/** One part of a song as the section model hears it. Times are on the song's own beats. */
data class SectionSpan(
    val startMs: Long,
    val endMs: Long,
    val kind: SectionKind,
    /** 0..1: how sure the model is of [kind]. On real recordings about 0.9 was right two times in three. */
    val confidence: Float,
    /** 0..1: how sure it is that a part starts here. It reads as a chance: 0.8 was right about 8 times in 10 within a bar. */
    val startConfidence: Float,
)

/**
 * The one answer to "where are this song's parts". Every later step reads its cuts from here, so the song map
 * and the phrase spans cannot disagree about where a chorus starts.
 */
class SectionMap(val spans: List<SectionSpan>) {
    /**
     * The first bar of every part on a grid whose bars start at [barStartMs]. A part that has no bar of its own
     * on that grid is left out. The first part always starts at bar 0.
     */
    fun onBars(barStartMs: LongArray): List<Placed> {
        if (barStartMs.isEmpty() || spans.isEmpty()) return emptyList()
        val out = ArrayList<Placed>(spans.size)
        for ((index, span) in spans.withIndex()) {
            val bar = if (index == 0) 0 else nearest(barStartMs, span.startMs)
            if (out.isNotEmpty() && bar <= out.last().startBar) {
                // Two parts inside one bar: the longer one keeps it.
                val held = out.last().span
                if (span.endMs - span.startMs > held.endMs - held.startMs) {
                    out[out.lastIndex] = Placed(out.last().startBar, span)
                }
                continue
            }
            out += Placed(bar, span)
        }
        return out
    }

    class Placed(val startBar: Int, val span: SectionSpan)

    private fun nearest(times: LongArray, at: Long): Int {
        var low = 0
        var high = times.lastIndex
        while (low < high) {
            val mid = (low + high) ushr 1
            if (times[mid] < at) low = mid + 1 else high = mid
        }
        return if (low > 0 && at - times[low - 1] <= times[low] - at) low - 1 else low
    }
}

/**
 * Cuts a song into parts from the model's per-beat odds.
 *
 * The whole song is cut at once: the winner is the set of cuts whose starts are likely, whose parts each sound
 * like one thing, and whose lengths are whole eight, four or two bars where the odds allow it. Parts start on a
 * bar, because everything that uses them counts in bars.
 */
object SectionCutter {
    /** The model's label order. Training froze it. */
    val KINDS = arrayOf(
        SectionKind.INTRO, SectionKind.VERSE, SectionKind.PRE_CHORUS, SectionKind.CHORUS, SectionKind.HOOK,
        SectionKind.BRIDGE, SectionKind.INST, SectionKind.BREAKDOWN, SectionKind.OUTRO,
    )
    const val MIN_BEATS = 48
    private const val MIN_BARS = 2
    private const val MAX_BARS = 48
    private const val LABEL_WEIGHT = 0.35
    private const val FLOOR = 1e-4

    /**
     * Where each beat sits in its bar: 1 is the one. Beats before the first downbeat count back from it.
     * 5 stands for "not known", also for anything past the fourth beat.
     */
    fun barPositions(beatsMs: List<Long>, downbeatsMs: List<Long>, beatsPerBar: Int): IntArray {
        val out = IntArray(beatsMs.size) { UNKNOWN }
        var next = 0
        val one = BooleanArray(beatsMs.size) { i ->
            while (next < downbeatsMs.size && downbeatsMs[next] < beatsMs[i] - SAME_BEAT_MS) next++
            next < downbeatsMs.size && abs(downbeatsMs[next] - beatsMs[i]) < SAME_BEAT_MS
        }
        val first = one.indexOf(true)
        if (first < 0) return out
        val meter = beatsPerBar.coerceAtLeast(1)
        for (i in 0 until first) out[i] = minOf((i - first).mod(meter) + 1, UNKNOWN)
        var at = 0
        for (i in first until out.size) {
            at = if (one[i]) 1 else at + 1
            out[i] = minOf(at, UNKNOWN)
        }
        return out
    }

    /**
     * [boundary] holds one value per beat, [label] nine per beat, [position] comes from [barPositions].
     * Returns null when the song is too short or its bars are unknown.
     */
    fun cut(
        beatsMs: List<Long>, endMs: Long, boundary: FloatArray, label: FloatArray, position: IntArray, beatsPerBar: Int,
    ): SectionMap? {
        val n = beatsMs.size
        val width = KINDS.size
        if (n < MIN_BEATS || boundary.size != n || label.size != n * width || position.size != n) return null
        if (boundary.any { !it.isFinite() } || label.any { !it.isFinite() }) return null
        val meter = beatsPerBar.coerceAtLeast(1)
        // Candidate cuts: the song's first beat, every bar start, and its end.
        val cuts = (listOf(0) + (1 until n).filter { position[it] == 1 } + n).toIntArray()
        if (cuts.size < 3) return null
        val fit = Array(n + 1) { DoubleArray(width) }
        for (i in 0 until n) for (k in 0 until width) {
            fit[i + 1][k] = fit[i][k] + ln(label[i * width + k].toDouble().coerceIn(FLOOR, 1.0))
        }
        val best = DoubleArray(cuts.size) { Double.NEGATIVE_INFINITY }
        val from = IntArray(cuts.size) { -1 }
        val kind = IntArray(cuts.size)
        best[0] = 0.0
        for (e in 1 until cuts.size) {
            for (s in e - 1 downTo 0) {
                val length = cuts[e] - cuts[s]
                if (length > MAX_BARS * meter) break
                if (length < MIN_BARS * meter || best[s] == Double.NEGATIVE_INFINITY) continue
                var value = Double.NEGATIVE_INFINITY
                var chosen = 0
                for (k in 0 until width) {
                    val v = fit[cuts[e]][k] - fit[cuts[s]][k]
                    if (v > value) { value = v; chosen = k }
                }
                value = best[s] + LABEL_WEIGHT * value
                if (s > 0) {
                    val odds = boundary[cuts[s]].toDouble().coerceIn(FLOOR, 1.0)
                    value += ln(odds) - ln((1.0 - odds).coerceAtLeast(FLOOR))
                    if (cuts[e] < n) value -= lengthCost(length, meter)
                }
                // Ties go to the longer part, as in training.
                if (value >= best[e]) { best[e] = value; from[e] = s; kind[e] = chosen }
            }
        }
        if (from.last() < 0) return null
        val spans = ArrayList<SectionSpan>()
        var e = cuts.lastIndex
        while (e > 0) {
            val s = from[e]
            val k = kind[e]
            var sum = 0.0
            for (i in cuts[s] until cuts[e]) sum += label[i * width + k]
            spans += SectionSpan(
                startMs = beatsMs[cuts[s]],
                endMs = if (cuts[e] < n) beatsMs[cuts[e]] else max(endMs, beatsMs.last()),
                kind = KINDS[k],
                confidence = (sum / (cuts[e] - cuts[s])).toFloat().coerceIn(0f, 1f),
                startConfidence = if (s == 0) 1f else boundary[cuts[s]].coerceIn(0f, 1f),
            )
            e = s
        }
        return SectionMap(spans.asReversed().toList())
    }

    private fun lengthCost(beats: Int, meter: Int): Double = when {
        beats % (8 * meter) == 0 -> 0.0
        beats % (4 * meter) == 0 -> 0.8
        beats % (2 * meter) == 0 -> 1.6
        else -> 2.4
    }

    private const val UNKNOWN = 5
    private const val SAME_BEAT_MS = 20L
}
