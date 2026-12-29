package com.music.bitchord.djmix.core.planner

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The beat a song keeps, for blends that hold two songs together for many bars.
 *
 * Most recordings follow one steady line from start to end, and beat detection slips where the drums stop. So the
 * line comes from the whole song when the whole song agrees on one, and from the beats around the moment otherwise.
 */
internal class SongPulse(private val beatsMs: List<Long>, private val bpm: Double) {
    /** @property beatAtMs the beat nearest the requested moment, on the line.
     *  @property evidence how sure the beats around that moment make us.
     *  @property jitterMs the stray that most of those beats stay within, NaN when no line was fitted.
     *  @property strayRunBeyondMs the longest run of consecutive beats straying past [MAX_STRAY_MS]:
     *  isolated stray detections read 1, a bar or more of beats off the line reads 4+.
     *  @property endDriftMs signed stray growth toward the window's end (last-quarter mean minus
     *  first-quarter mean): near zero on one steady line, large when the grid drifts. */
    data class At(val beatAtMs: Double, val beatMs: Double, val evidence: Evidence, val jitterMs: Double = Double.NaN,
                  val peakJitterMs: Double = Double.NaN, val strayRunBeyondMs: Int = 0,
                  val endDriftMs: Double = 0.0) {
        val bpm: Double get() = 60_000 / beatMs
    }

    enum class Evidence { HELD, TOO_FEW_BEATS, UNSTEADY }

    private data class Line(val originMs: Double, val beatMs: Double) {
        fun stray(at: Long): Double = abs(at - nearest(at))
        fun nearest(at: Long): Double = originMs + ((at - originMs) / beatMs).roundToInt() * beatMs
    }

    private val nominal = 60_000 / bpm
    private val song: Line? = wholeSong()

    /**
     * Beats without the doubled ones: a detection between two beats of the line, where both of those were found too.
     * In a break the detector often hears the off-beats as well. The song keeps its beat all the same, and nothing
     * plays by the extra ones.
     */
    private val single: List<Long> = song?.let { line ->
        fun number(at: Long) = ((at - line.originMs) / line.beatMs).roundToInt()
        val found = beatsMs.filter { line.stray(it) <= MAX_FOUND_STRAY * line.beatMs }.mapTo(HashSet(), ::number)
        beatsMs.filter { at ->
            line.stray(at) <= MAX_FOUND_STRAY * line.beatMs || floor((at - line.originMs) / line.beatMs).toInt()
                .let { it !in found || it + 1 !in found }
        }
    } ?: beatsMs

    /**
     * The beats with a break played through: where the drums stop, detection wanders or fills in guesses that slide off
     * the beat, and then lands back on the very line it left. A song that does that never changed its speed, so between
     * two long stretches on the line the line itself is the beat. A song that comes back anywhere else is left as found.
     */
    fun throughBreaks(): List<Long> {
        val line = song ?: return beatsMs
        val stretches = mutableListOf<IntRange>()
        var from = 0
        for (i in 0..single.size) {
            if (i < single.size && line.stray(single[i]) <= ON_LINE_MS) continue
            if (i - from >= STRETCH_BEATS) stretches += from until i
            from = i + 1
        }
        if (stretches.isEmpty()) return beatsMs
        val beats = single.subList(0, stretches.first().last + 1).toMutableList()
        for ((before, after) in stretches.zipWithNext()) {
            val leaves = line.nearest(single[before.last])
            val missing = ((line.nearest(single[after.first]) - leaves) / line.beatMs).roundToInt() - 1
            if (missing in 1..MAX_BREAK_BEATS) for (n in 1..missing) beats += (leaves + n * line.beatMs).roundToLong()
            else beats += single.subList(before.last + 1, after.first)
            beats += single.subList(after.first, after.last + 1)
        }
        beats += single.subList(stretches.last().last + 1, single.size)
        return beats
    }

    fun at(atMs: Long, fromMs: Long, toMs: Long): At {
        val near = single.filter { it in fromMs..toMs }
        if (song != null) {
            val held = near.count { song.stray(it) <= MAX_STRAY_MS }
            val evidence = when {
                near.size < MIN_BEATS -> Evidence.TOO_FEW_BEATS
                held >= HELD_SHARE * near.size -> Evidence.HELD
                else -> Evidence.UNSTEADY
            }
            return At(song.nearest(atMs), song.beatMs, evidence, jitter(song, near),
                near.maxOfOrNull(song::stray) ?: Double.NaN, strayRun(song, near), endDrift(song, near))
        }
        if (near.size < MIN_BEATS) return At(atMs.toDouble(), nominal, Evidence.UNSTEADY)
        val line = around(near, atMs)?.takeIf { abs(it.beatMs / nominal - 1) <= MAX_TEMPO_SHIFT }
            ?: return At(atMs.toDouble(), nominal, Evidence.UNSTEADY)
        val held = near.count { line.stray(it) <= MAX_STRAY_MS }
        return At(line.nearest(atMs), line.beatMs, if (held >= HELD_SHARE * near.size) Evidence.HELD else Evidence.UNSTEADY,
            jitter(line, near), near.maxOf(line::stray), strayRun(line, near), endDrift(line, near))
    }

    /** The stray that [HELD_SHARE] of the beats stay within. */
    private fun jitter(line: Line, near: List<Long>): Double {
        val stray = near.map { line.stray(it) }.sorted()
        return stray.getOrNull(((stray.size - 1) * HELD_SHARE).toInt()) ?: Double.NaN
    }

    /** Longest run of consecutive beats straying past [MAX_STRAY_MS] off the line. */
    private fun strayRun(line: Line, near: List<Long>): Int {
        var run = 0
        var longest = 0
        for (at in near) {
            if (line.stray(at) > MAX_STRAY_MS) {
                run++
                if (run > longest) longest = run
            } else run = 0
        }
        return longest
    }

    /** Signed stray growth from the window's first quarter to its last: steady drift, not spikes. */
    private fun endDrift(line: Line, near: List<Long>): Double {
        if (near.size < 4) return 0.0
        val quarter = maxOf(1, near.size / 4)
        fun signed(at: Long): Double = at - line.nearest(at)
        val first = near.subList(0, quarter).map { signed(it) }.average()
        val last = near.subList(near.size - quarter, near.size).map { signed(it) }.average()
        return last - first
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
        /** Share of a beat within which a detection is still that beat, early or late. */
        const val MAX_FOUND_STRAY = .15
        /** On the line for [throughBreaks], for at least [STRETCH_BEATS] in a row on both sides of the break. */
        const val ON_LINE_MS = 10.0
        const val STRETCH_BEATS = 8
        const val MAX_BREAK_BEATS = 32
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
