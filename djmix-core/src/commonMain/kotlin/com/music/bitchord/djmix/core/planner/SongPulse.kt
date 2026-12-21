package com.music.bitchord.djmix.core.planner

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The beat a song keeps, for blends that hold two songs together for many bars.
 *
 * Most recordings follow one steady line from start to end, and beat detection slips where the drums stop. So the
 * line comes from the whole song when the whole song agrees on one, and from the beats around the moment otherwise.
 */
internal class SongPulse(private val beatsMs: List<Long>, private val bpm: Double) {
    /** @property beatAtMs the beat nearest the requested moment, on the line.
     *  @property evidence how sure the beats around that moment make us.
     *  @property jitterMs the stray that most of those beats stay within, NaN when no line was fitted. */
    data class At(val beatAtMs: Double, val beatMs: Double, val evidence: Evidence, val jitterMs: Double = Double.NaN,
                  val peakJitterMs: Double = Double.NaN) {
        val bpm: Double get() = 60_000 / beatMs
    }

    enum class Evidence { HELD, TOO_FEW_BEATS, UNSTEADY }

    private data class Line(val originMs: Double, val beatMs: Double) {
        fun stray(at: Long): Double = abs(at - nearest(at))
        fun nearest(at: Long): Double = originMs + ((at - originMs) / beatMs).roundToInt() * beatMs
    }

    private val nominal = 60_000 / bpm
    private val song: Line? = wholeSong()

    fun at(atMs: Long, fromMs: Long, toMs: Long): At {
        val near = beatsMs.filter { it in fromMs..toMs }
        if (song != null) {
            // A whole-song fit establishes the grid, but a small steady local tempo difference still accumulates
            // into tens of milliseconds over a long blend. Refine its period and phase from this passage whenever
            // the local beats hold their own line; an unsteady passage keeps the whole-song grid as its fallback.
            val local = around(near, atMs)?.takeIf { abs(it.beatMs / nominal - 1) <= MAX_TEMPO_SHIFT }
            if (near.size >= MIN_BEATS && local != null &&
                near.count { local.stray(it) <= MAX_STRAY_MS } >= HELD_SHARE * near.size) {
                return At(local.nearest(atMs), local.beatMs, Evidence.HELD,
                    jitter(local, near), near.maxOf(local::stray))
            }
            val held = near.count { song.stray(it) <= MAX_STRAY_MS }
            val evidence = when {
                near.size < MIN_BEATS -> Evidence.TOO_FEW_BEATS
                held >= HELD_SHARE * near.size -> Evidence.HELD
                else -> Evidence.UNSTEADY
            }
            return At(song.nearest(atMs), song.beatMs, evidence, jitter(song, near), near.maxOfOrNull(song::stray) ?: Double.NaN)
        }
        if (near.size < MIN_BEATS) return At(atMs.toDouble(), nominal, Evidence.UNSTEADY)
        val line = around(near, atMs)?.takeIf { abs(it.beatMs / nominal - 1) <= MAX_TEMPO_SHIFT }
            ?: return At(atMs.toDouble(), nominal, Evidence.UNSTEADY)
        val held = near.count { line.stray(it) <= MAX_STRAY_MS }
        return At(line.nearest(atMs), line.beatMs, if (held >= HELD_SHARE * near.size) Evidence.HELD else Evidence.UNSTEADY,
            jitter(line, near), near.maxOf(line::stray))
    }

    /** The stray that [HELD_SHARE] of the beats stay within. */
    private fun jitter(line: Line, near: List<Long>): Double {
        val stray = near.map { line.stray(it) }.sorted()
        return stray.getOrNull(((stray.size - 1) * HELD_SHARE).toInt()) ?: Double.NaN
    }

    /** Numbered outward from the moment itself, so that one missed beat far away moves nothing here. */
    private fun around(near: List<Long>, atMs: Long): Line? {
        val centre = near.indices.minBy { abs(near[it] - atMs) }
        val number = IntArray(near.size)
        for (i in centre + 1..near.lastIndex) number[i] = number[i - 1] + ((near[i] - near[i - 1]) / nominal).roundToInt()
        for (i in centre - 1 downTo 0) number[i] = number[i + 1] - ((near[i + 1] - near[i]) / nominal).roundToInt()
        return fit(near, number.asList())
    }

    private fun wholeSong(): Line? {
        if (beatsMs.size < MIN_SONG_BEATS || !nominal.isFinite() || nominal <= 2 * BIN_MS) return null
        var best = 0
        var line: Line? = null
        val bins = IntArray(ceil(nominal * (1 + SEARCH_SPAN) / BIN_MS).toInt() + 1)
        for (step in -SEARCH_STEPS..SEARCH_STEPS) {
            val beat = nominal * (1 + SEARCH_SPAN * step / SEARCH_STEPS)
            val count = ceil(beat / BIN_MS).toInt()
            bins.fill(0)
            for (at in beatsMs) bins[((at - floor(at / beat) * beat) / BIN_MS).toInt().coerceAtMost(count - 1)]++
            for (from in 0 until count) {
                var sum = 0
                for (k in 0 until WINDOW_BINS) sum += bins[(from + k) % count]
                if (sum > best) {
                    best = sum
                    line = Line((from + WINDOW_BINS / 2.0) * BIN_MS, beat)
                }
            }
        }
        val rough = line ?: return null
        val held = beatsMs.filter { rough.stray(it) <= MAX_STRAY_MS }
        if (held.size < SONG_SHARE * beatsMs.size) return null
        return fit(held, held.map { ((it - rough.originMs) / rough.beatMs).roundToInt() })
    }

    private fun fit(at: List<Long>, number: List<Int>): Line? {
        val meanN = number.average()
        val meanT = at.average()
        val spread = number.sumOf { (it - meanN) * (it - meanN) }
        if (spread == 0.0) return null
        val beat = at.indices.sumOf { (number[it] - meanN) * (at[it] - meanT) } / spread
        return Line(meanT - meanN * beat, beat).takeIf { beat > 0 }
    }

    private companion object {
        /** Two attacks further apart than this are heard as two. */
        const val MAX_STRAY_MS = 30.0
        const val HELD_SHARE = .8
        const val SONG_SHARE = .8
        const val MIN_BEATS = 8
        const val MIN_SONG_BEATS = 64
        /** Beyond this a local fit follows detection noise, not the performance. */
        const val MAX_TEMPO_SHIFT = .03
        const val SEARCH_SPAN = .004
        const val SEARCH_STEPS = 100
        const val BIN_MS = 10.0
        const val WINDOW_BINS = 6
    }
}
